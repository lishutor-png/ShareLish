package com.example.core.queue

import com.example.core.diagnostics.DiagnosticCategory
import com.example.core.diagnostics.DiagnosticLevel
import com.example.core.diagnostics.ShareLishDiagnostics
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Extensible scheduling policy for queue execution.
 * Stage 5B defaults strictly to [SingleActiveJobPolicy] to avoid parallel TLS sockets
 * and preserve Wi-Fi bandwidth stability without unbenchmarked concurrency.
 */
interface QueueSchedulingPolicy {
    fun maxConcurrentJobs(): Int
    fun selectNextRunnable(items: List<TransferQueueItem>): TransferQueueItem?
}

class SingleActiveJobPolicy : QueueSchedulingPolicy {
    override fun maxConcurrentJobs(): Int = 1

    override fun selectNextRunnable(items: List<TransferQueueItem>): TransferQueueItem? {
        val activeCount = items.count { it.status.isActive }
        if (activeCount >= maxConcurrentJobs()) return null
        return items
            .filter { it.status == TransferQueueStatus.QUEUED }
            .minByOrNull { it.createdAtMillis }
    }
}

/**
 * Persistent, Mutex-serialized transfer queue coordinator.
 *
 * Guarantees:
 * - Strictly single active job under [SingleActiveJobPolicy].
 * - Every status transition validated via [TransferQueueStateMachine].
 * - Honest crash/startup recovery: interrupted active jobs become [TransferQueueStatus.RESUMABLE]
 *   (when resumable) or [TransferQueueStatus.FAILED], NEVER [TransferQueueStatus.COMPLETED].
 * - Revoking trust for a peer stops active jobs targeting that peer immediately without
 *   deleting already-verified files.
 * - Safe concurrent enqueueing with zero race conditions.
 */
class TransferQueueManager(
    private val store: TransferQueueStore,
    private val schedulingPolicy: QueueSchedulingPolicy = SingleActiveJobPolicy(),
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private val mutex = Mutex()
    private val _items = MutableStateFlow<List<TransferQueueItem>>(emptyList())
    val items: StateFlow<List<TransferQueueItem>> = _items.asStateFlow()

    private val _corruptionRecovered = MutableStateFlow(false)
    val corruptionRecovered: StateFlow<Boolean> = _corruptionRecovered.asStateFlow()

    @Volatile
    private var loaded = false

    suspend fun ensureLoaded() = mutex.withLock {
        if (loaded) return@withLock
        loadLocked()
    }

    /**
     * Loads persisted queue snapshots and honestly transitions any job that was active
     * before process death / crash so the UI never claims an interrupted transfer finished.
     */
    suspend fun recoverInterruptedJobs(): List<TransferQueueItem> = mutex.withLock {
        loadLocked()
        val now = clock()
        var changed = false
        val recoveredList = _items.value.map { item ->
            if (item.status.isActive) {
                changed = true
                val nextStatus = if (item.isResumable) {
                    TransferQueueStatus.RESUMABLE
                } else {
                    TransferQueueStatus.FAILED
                }
                val message = if (item.isResumable) {
                    "Transfer terputus saat aplikasi berhenti. Siap dilanjutkan setelah verifikasi ulang."
                } else {
                    "Transfer terputus sebelum selesai."
                }
                item.copy(
                    status = nextStatus,
                    updatedAtMillis = now,
                    pauseRequestedAfterCurrentFile = false,
                    canRetry = item.sourceRef.isNotBlank() && item.direction == TransferQueueDirection.SEND,
                    errorMessage = message
                )
            } else {
                item
            }
        }
        if (changed) {
            persistAndPublishLocked(recoveredList)
            ShareLishDiagnostics.record(
                category = DiagnosticCategory.RECOVERY,
                level = DiagnosticLevel.WARN,
                code = "QUEUE_RECOVERY",
                message = "Memulihkan pekerjaan antrean yang terputus tanpa menandainya selesai."
            )
        }
        recoveredList
    }

    suspend fun enqueue(item: TransferQueueItem): TransferQueueItem = mutex.withLock {
        if (!loaded) loadLocked()
        val current = _items.value
        val existingIdx = current.indexOfFirst { it.transferId == item.transferId }
        val normalized = item.copy(
            status = TransferQueueStatus.QUEUED,
            updatedAtMillis = clock()
        )
        val updated = if (existingIdx >= 0) {
            current.toMutableList().apply { set(existingIdx, normalized) }
        } else {
            current + normalized
        }
        persistAndPublishLocked(updated)
        ShareLishDiagnostics.record(
            category = DiagnosticCategory.TRANSFER,
            level = DiagnosticLevel.INFO,
            code = "QUEUE_ENQUEUE",
            message = "Pekerjaan ditambahkan ke antrean (${item.type.name}, ${item.totalItems} item)."
        )
        normalized
    }

    suspend fun nextRunnable(): TransferQueueItem? = mutex.withLock {
        if (!loaded) loadLocked()
        schedulingPolicy.selectNextRunnable(_items.value)
    }

    suspend fun activeJob(): TransferQueueItem? = mutex.withLock {
        if (!loaded) loadLocked()
        _items.value.firstOrNull { it.status.isActive }
    }

    /**
     * Atomically claims [transferId] as [TransferQueueStatus.PREPARING] only if allowed
     * by [schedulingPolicy] (prevents double-starting jobs concurrently).
     */
    suspend fun tryClaimNextForExecution(): TransferQueueItem? = mutex.withLock {
        if (!loaded) loadLocked()
        val candidate = schedulingPolicy.selectNextRunnable(_items.value) ?: return@withLock null
        val claimed = updateItemLocked(candidate.transferId) { item ->
            TransferQueueStateMachine.requireTransition(item.status, TransferQueueStatus.PREPARING)
            item.copy(
                status = TransferQueueStatus.PREPARING,
                updatedAtMillis = clock(),
                errorMessage = null,
                pauseRequestedAfterCurrentFile = false
            )
        }
        claimed
    }

    suspend fun transitionStatus(
        transferId: String,
        toStatus: TransferQueueStatus,
        errorMessage: String? = null,
        isResumable: Boolean? = null,
        canRetry: Boolean? = null
    ): TransferQueueItem? = mutex.withLock {
        if (!loaded) loadLocked()
        updateItemLocked(transferId) { item ->
            TransferQueueStateMachine.requireTransition(item.status, toStatus)
            val resolvedResumable = isResumable ?: item.isResumable
            val resolvedCanRetry = canRetry ?: when (toStatus) {
                TransferQueueStatus.FAILED, TransferQueueStatus.CANCELLED ->
                    item.sourceRef.isNotBlank() && item.direction == TransferQueueDirection.SEND
                else -> item.canRetry
            }
            item.copy(
                status = toStatus,
                updatedAtMillis = clock(),
                errorMessage = errorMessage,
                isResumable = if (toStatus == TransferQueueStatus.COMPLETED) false else resolvedResumable,
                canRetry = resolvedCanRetry,
                pauseRequestedAfterCurrentFile = if (toStatus.isTerminal || toStatus == TransferQueueStatus.PAUSED) {
                    false
                } else {
                    item.pauseRequestedAfterCurrentFile
                }
            )
        }
    }

    suspend fun updateProgress(
        transferId: String,
        completedItems: Int,
        failedItems: Int = 0,
        verifiedBytes: Long,
        totalSizeBytes: Long? = null,
        totalItems: Int? = null
    ): TransferQueueItem? = mutex.withLock {
        if (!loaded) loadLocked()
        updateItemLocked(transferId) { item ->
            val newTotalItems = totalItems ?: item.totalItems
            val newTotalBytes = totalSizeBytes ?: item.totalSizeBytes
            item.copy(
                totalItems = newTotalItems.coerceAtLeast(0),
                completedItems = completedItems.coerceIn(0, newTotalItems.coerceAtLeast(0)),
                failedItems = failedItems.coerceAtLeast(0),
                totalSizeBytes = newTotalBytes.coerceAtLeast(0L),
                verifiedBytes = verifiedBytes.coerceAtLeast(0L).let {
                    if (newTotalBytes > 0L) it.coerceAtMost(newTotalBytes) else it
                },
                updatedAtMillis = clock()
            )
        }
    }

    suspend fun requestPauseAfterCurrentFile(transferId: String): TransferQueueItem? = mutex.withLock {
        if (!loaded) loadLocked()
        updateItemLocked(transferId) { item ->
            when {
                item.status == TransferQueueStatus.QUEUED -> {
                    item.copy(
                        status = TransferQueueStatus.PAUSED,
                        pauseRequestedAfterCurrentFile = false,
                        updatedAtMillis = clock()
                    )
                }
                item.status.isActive -> {
                    item.copy(
                        pauseRequestedAfterCurrentFile = true,
                        updatedAtMillis = clock()
                    )
                }
                else -> item
            }
        }
    }

    suspend fun isPauseRequested(transferId: String): Boolean = mutex.withLock {
        if (!loaded) loadLocked()
        _items.value.firstOrNull { it.transferId == transferId }?.pauseRequestedAfterCurrentFile == true
    }

    suspend fun resumeJob(transferId: String): TransferQueueItem? = mutex.withLock {
        if (!loaded) loadLocked()
        updateItemLocked(transferId) { item ->
            if (item.status == TransferQueueStatus.PAUSED || item.status == TransferQueueStatus.RESUMABLE) {
                TransferQueueStateMachine.requireTransition(item.status, TransferQueueStatus.QUEUED)
                item.copy(
                    status = TransferQueueStatus.QUEUED,
                    pauseRequestedAfterCurrentFile = false,
                    errorMessage = null,
                    updatedAtMillis = clock()
                )
            } else {
                item
            }
        }
    }

    suspend fun retryJob(transferId: String): TransferQueueItem? = mutex.withLock {
        if (!loaded) loadLocked()
        updateItemLocked(transferId) { item ->
            if ((item.status == TransferQueueStatus.FAILED || item.status == TransferQueueStatus.CANCELLED) &&
                item.canRetry
            ) {
                TransferQueueStateMachine.requireTransition(item.status, TransferQueueStatus.QUEUED)
                item.copy(
                    status = TransferQueueStatus.QUEUED,
                    failedItems = 0,
                    errorMessage = null,
                    pauseRequestedAfterCurrentFile = false,
                    updatedAtMillis = clock()
                )
            } else {
                item
            }
        }
    }

    suspend fun cancelJob(transferId: String, reason: String? = "Dibatalkan pengguna."): TransferQueueItem? =
        mutex.withLock {
            if (!loaded) loadLocked()
            updateItemLocked(transferId) { item ->
                if (item.status == TransferQueueStatus.COMPLETED) return@updateItemLocked item
                if (TransferQueueStateMachine.canTransition(item.status, TransferQueueStatus.CANCELLED)) {
                    item.copy(
                        status = TransferQueueStatus.CANCELLED,
                        errorMessage = reason,
                        pauseRequestedAfterCurrentFile = false,
                        isResumable = false,
                        updatedAtMillis = clock()
                    )
                } else {
                    item
                }
            }
        }

    /**
     * Cancels/pauses any active or queued job targeting [peerDeviceId] when trust is revoked.
     * Verified files already saved on disk remain completely untouched.
     */
    suspend fun onTrustRevokedForPeer(peerDeviceId: String): List<TransferQueueItem> = mutex.withLock {
        if (!loaded) loadLocked()
        if (peerDeviceId.isBlank()) return@withLock emptyList()
        val now = clock()
        val affected = ArrayList<TransferQueueItem>()
        val updated = _items.value.map { item ->
            val matchesPeer = item.peerDeviceId == peerDeviceId
            if (matchesPeer && !item.status.isTerminal && item.status != TransferQueueStatus.PAUSED) {
                val nextStatus = TransferQueueStatus.CANCELLED
                if (TransferQueueStateMachine.canTransition(item.status, nextStatus)) {
                    val changed = item.copy(
                        status = nextStatus,
                        errorMessage = "Kepercayaan perangkat dicabut. File yang sudah terverifikasi tetap aman.",
                        pauseRequestedAfterCurrentFile = false,
                        isResumable = false,
                        updatedAtMillis = now
                    )
                    affected.add(changed)
                    changed
                } else {
                    item
                }
            } else {
                item
            }
        }
        if (affected.isNotEmpty()) {
            persistAndPublishLocked(updated)
            ShareLishDiagnostics.record(
                category = DiagnosticCategory.TRUST,
                level = DiagnosticLevel.WARN,
                code = "QUEUE_TRUST_REVOKED",
                message = "${affected.size} pekerjaan antrean dihentikan karena kepercayaan perangkat dicabut."
            )
        }
        affected
    }

    suspend fun onAllTrustRevoked(): List<TransferQueueItem> = mutex.withLock {
        if (!loaded) loadLocked()
        val now = clock()
        val affected = ArrayList<TransferQueueItem>()
        val updated = _items.value.map { item ->
            if (!item.status.isTerminal && item.status != TransferQueueStatus.PAUSED &&
                TransferQueueStateMachine.canTransition(item.status, TransferQueueStatus.CANCELLED)
            ) {
                val changed = item.copy(
                    status = TransferQueueStatus.CANCELLED,
                    errorMessage = "Semua perangkat tepercaya dihapus. File terverifikasi tetap aman.",
                    pauseRequestedAfterCurrentFile = false,
                    isResumable = false,
                    updatedAtMillis = now
                )
                affected.add(changed)
                changed
            } else {
                item
            }
        }
        if (affected.isNotEmpty()) {
            persistAndPublishLocked(updated)
            ShareLishDiagnostics.record(
                category = DiagnosticCategory.TRUST,
                level = DiagnosticLevel.WARN,
                code = "QUEUE_ALL_TRUST_REVOKED",
                message = "${affected.size} pekerjaan antrean dihentikan karena semua trust dihapus."
            )
        }
        affected
    }

    suspend fun removeJob(transferId: String): Boolean = mutex.withLock {
        if (!loaded) loadLocked()
        val current = _items.value
        val target = current.firstOrNull { it.transferId == transferId } ?: return@withLock false
        if (target.status.isActive) return@withLock false
        persistAndPublishLocked(current.filterNot { it.transferId == transferId })
        true
    }

    suspend fun clearCompleted(): Int = mutex.withLock {
        if (!loaded) loadLocked()
        val current = _items.value
        val remaining = current.filterNot { it.status == TransferQueueStatus.COMPLETED }
        val removed = current.size - remaining.size
        if (removed > 0) {
            persistAndPublishLocked(remaining)
        }
        removed
    }

    private suspend fun loadLocked() {
        val snapshot = store.load()
        _corruptionRecovered.value = snapshot.recoveredFromCorruption
        _items.value = snapshot.items
        loaded = true
    }

    private suspend fun updateItemLocked(
        transferId: String,
        transform: (TransferQueueItem) -> TransferQueueItem
    ): TransferQueueItem? {
        val current = _items.value
        val idx = current.indexOfFirst { it.transferId == transferId }
        if (idx < 0) return null
        val updatedItem = transform(current[idx])
        val nextList = current.toMutableList().apply { set(idx, updatedItem) }
        persistAndPublishLocked(nextList)
        return updatedItem
    }

    private suspend fun persistAndPublishLocked(list: List<TransferQueueItem>) {
        store.save(list)
        _items.value = list
    }
}

package com.example.core.transfer

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.domain.model.TransferDirection
import com.example.domain.model.TransferState
import com.example.domain.model.TransferSummary
import kotlinx.coroutines.flow.first

val Context.shareLishTransferRecoveryDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "sharelish_transfer_recovery"
)

/**
 * Reason why a transfer ended abnormally before completion or SHA-256 verification.
 * Used for honest status reporting and prepared for future resume support (not active yet).
 */
enum class TransferInterruptionReason {
    PROCESS_DEATH,
    SYSTEM_TIMEOUT,
    NETWORK_LOST,
    SERVICE_STOPPED
}

/**
 * Prepared descriptor for future Stage 4+ resume support.
 * Contains NO secrets, NO tokens, NO private keys, and NO raw IP/port endpoints.
 * Resume execution is intentionally NOT implemented in Stage 3D.
 */
data class TransferResumeDescriptor(
    val transferId: String,
    val direction: TransferDirection,
    val peerName: String,
    val totalFileCount: Int,
    val completedFileCount: Int,
    val totalBytes: Long,
    val totalBytesTransferred: Long,
    val lastFileName: String,
    val interruptionReason: TransferInterruptionReason,
    val recordedAtMillis: Long,
    val isResumableInCurrentStage: Boolean = false
)

/**
 * Minimal durable journal persisted while a transfer is actively running.
 * Allows honest recovery reporting as FAILED/interrupted after process death or reboot
 * without ever pretending a dead TLS/TCP session can auto-resume.
 */
data class ActiveTransferJournal(
    val transferId: String,
    val peerName: String,
    val direction: TransferDirection,
    val currentFileName: String,
    val completedFileCount: Int,
    val totalFileCount: Int,
    val totalBytes: Long,
    val totalBytesTransferred: Long,
    val startedAtMillis: Long,
    val lastUpdatedAtMillis: Long,
    val resumeMetadataVersion: Int = RESUME_METADATA_VERSION,
    val senderDeviceId: String = "",
    val receiverDeviceId: String = "",
    val chunkSizeBytes: Int = TransferConfig.DEFAULT_CHUNK_SIZE_BYTES,
    val status: TransferResumeStatus = TransferResumeStatus.ACTIVE,
    val files: List<ResumableFileMetadata> = emptyList(),
    val peerCertFingerprintSha256: String = ""
) {
    val isResumable: Boolean
        get() = files.isNotEmpty() &&
            resumeMetadataVersion == RESUME_METADATA_VERSION &&
            status != TransferResumeStatus.COMPLETED &&
            status != TransferResumeStatus.CANCELLED &&
            status != TransferResumeStatus.INVALID

    val verifiedBytes: Long
        get() = if (files.isNotEmpty()) {
            files.sumOf { it.verifiedBytes.coerceIn(0L, it.sizeBytes) }.coerceAtMost(totalBytes)
        } else {
            totalBytesTransferred.coerceIn(0L, totalBytes.coerceAtLeast(0L))
        }

    val verifiedProgressPercent: Int
        get() {
            if (totalBytes <= 0L) {
                return if (status == TransferResumeStatus.COMPLETED) 100 else 0
            }
            val raw = ((verifiedBytes.toDouble() / totalBytes.toDouble()) * 100.0).toInt().coerceIn(0, 100)
            val allCommitted = files.isNotEmpty() && files.all { it.isCompletedAndCommitted }
            return if (raw >= 100 && !(status == TransferResumeStatus.COMPLETED && allCommitted)) 99 else raw
        }

    fun toInterruptedSummary(
        reason: TransferInterruptionReason = TransferInterruptionReason.PROCESS_DEATH,
        nowMillis: Long = System.currentTimeMillis()
    ): TransferSummary {
        val label = if (currentFileName.isNotBlank()) {
            currentFileName
        } else if (totalFileCount > 0) {
            "$totalFileCount file"
        } else {
            "Transfer terputus"
        }
        val peerLabel = peerName.ifBlank { "Perangkat lain" }
        val suffix = when (reason) {
            TransferInterruptionReason.PROCESS_DEATH -> " (terputus)"
            TransferInterruptionReason.SYSTEM_TIMEOUT -> " (batas waktu)"
            TransferInterruptionReason.NETWORK_LOST -> " (jaringan terputus)"
            TransferInterruptionReason.SERVICE_STOPPED -> " (dihentikan sistem)"
        }
        return TransferSummary(
            id = transferId.ifBlank { "interrupted_$nowMillis" },
            fileName = "$label$suffix",
            totalBytes = verifiedBytes.coerceAtLeast(0L),
            direction = direction,
            peerDeviceName = peerLabel,
            state = if (isResumable) TransferState.RESUMABLE else TransferState.FAILED,
            timestampMillis = nowMillis
        )
    }

    fun toResumeDescriptor(
        reason: TransferInterruptionReason,
        nowMillis: Long = System.currentTimeMillis()
    ): TransferResumeDescriptor = TransferResumeDescriptor(
        transferId = transferId,
        direction = direction,
        peerName = peerName,
        totalFileCount = totalFileCount,
        completedFileCount = completedFileCount,
        totalBytes = totalBytes,
        totalBytesTransferred = verifiedBytes,
        lastFileName = currentFileName,
        interruptionReason = reason,
        recordedAtMillis = nowMillis,
        isResumableInCurrentStage = isResumable
    )
}

interface TransferRecoveryStore {
    suspend fun saveActiveJournal(journal: ActiveTransferJournal)
    suspend fun readActiveJournal(): ActiveTransferJournal?
    suspend fun clearActiveJournal()

    suspend fun saveResumableJournal(journal: ActiveTransferJournal) {}
    suspend fun readResumableJournal(transferId: String): ActiveTransferJournal? = null
    suspend fun readAllResumableJournals(): List<ActiveTransferJournal> = emptyList()
    suspend fun removeResumableJournal(transferId: String) {}
}

class InMemoryTransferRecoveryStore : TransferRecoveryStore {
    @Volatile
    private var journal: ActiveTransferJournal? = null
    private val resumables = java.util.concurrent.ConcurrentHashMap<String, ActiveTransferJournal>()

    override suspend fun saveActiveJournal(journal: ActiveTransferJournal) {
        this.journal = journal
    }

    override suspend fun readActiveJournal(): ActiveTransferJournal? = journal

    override suspend fun clearActiveJournal() {
        journal = null
    }

    override suspend fun saveResumableJournal(journal: ActiveTransferJournal) {
        resumables[journal.transferId] = journal
    }

    override suspend fun readResumableJournal(transferId: String): ActiveTransferJournal? =
        resumables[transferId]

    override suspend fun readAllResumableJournals(): List<ActiveTransferJournal> =
        resumables.values.sortedByDescending { it.lastUpdatedAtMillis }

    override suspend fun removeResumableJournal(transferId: String) {
        resumables.remove(transferId)
        if (journal?.transferId == transferId) {
            journal = null
        }
    }
}

class DataStoreTransferRecoveryStore(
    private val dataStore: DataStore<Preferences>
) : TransferRecoveryStore {

    override suspend fun saveActiveJournal(journal: ActiveTransferJournal) {
        dataStore.edit { prefs ->
            prefs[KEY_TRANSFER_ID] = journal.transferId
            prefs[KEY_PEER_NAME] = journal.peerName
            prefs[KEY_DIRECTION] = journal.direction.name
            prefs[KEY_CURRENT_FILE] = journal.currentFileName
            prefs[KEY_COMPLETED_COUNT] = journal.completedFileCount
            prefs[KEY_TOTAL_COUNT] = journal.totalFileCount
            prefs[KEY_TOTAL_BYTES] = journal.totalBytes
            prefs[KEY_TRANSFERRED_BYTES] = journal.totalBytesTransferred
            prefs[KEY_STARTED_AT] = journal.startedAtMillis
            prefs[KEY_UPDATED_AT] = journal.lastUpdatedAtMillis
            if (journal.files.isNotEmpty()) {
                prefs[KEY_ACTIVE_ENCODED_RESUME] = ResumeJournalCodec.encodeToBase64(journal)
            } else {
                prefs.remove(KEY_ACTIVE_ENCODED_RESUME)
            }
        }
    }

    override suspend fun readActiveJournal(): ActiveTransferJournal? {
        val prefs = dataStore.data.first()
        val encoded = prefs[KEY_ACTIVE_ENCODED_RESUME]
        if (!encoded.isNullOrBlank()) {
            when (val res = ResumeJournalCodec.decodeFromBase64WithDiagnostics(encoded)) {
                is JournalDecodeResult.Success -> return res.journal
                is JournalDecodeResult.Corrupted -> {
                    // Never trust corrupted encoded resume payload; fall back safely to summary-only
                    // so recovery clears orphaned staging instead of resuming invalid chunk claims.
                    return prefs[KEY_TRANSFER_ID]?.takeIf { it.isNotBlank() }?.let { transferId ->
                        val directionName = prefs[KEY_DIRECTION] ?: TransferDirection.RECEIVED.name
                        val direction = runCatching { TransferDirection.valueOf(directionName) }
                            .getOrDefault(TransferDirection.RECEIVED)
                        ActiveTransferJournal(
                            transferId = transferId,
                            peerName = prefs[KEY_PEER_NAME].orEmpty(),
                            direction = direction,
                            currentFileName = prefs[KEY_CURRENT_FILE].orEmpty(),
                            completedFileCount = prefs[KEY_COMPLETED_COUNT] ?: 0,
                            totalFileCount = prefs[KEY_TOTAL_COUNT] ?: 0,
                            totalBytes = prefs[KEY_TOTAL_BYTES] ?: 0L,
                            totalBytesTransferred = prefs[KEY_TRANSFERRED_BYTES] ?: 0L,
                            startedAtMillis = prefs[KEY_STARTED_AT] ?: 0L,
                            lastUpdatedAtMillis = prefs[KEY_UPDATED_AT] ?: 0L,
                            status = TransferResumeStatus.INVALID
                        )
                    }
                }
                JournalDecodeResult.Empty -> Unit
            }
        }
        val transferId = prefs[KEY_TRANSFER_ID]?.takeIf { it.isNotBlank() } ?: return null
        val directionName = prefs[KEY_DIRECTION] ?: TransferDirection.RECEIVED.name
        val direction = runCatching { TransferDirection.valueOf(directionName) }
            .getOrDefault(TransferDirection.RECEIVED)
        return ActiveTransferJournal(
            transferId = transferId,
            peerName = prefs[KEY_PEER_NAME].orEmpty(),
            direction = direction,
            currentFileName = prefs[KEY_CURRENT_FILE].orEmpty(),
            completedFileCount = prefs[KEY_COMPLETED_COUNT] ?: 0,
            totalFileCount = prefs[KEY_TOTAL_COUNT] ?: 0,
            totalBytes = prefs[KEY_TOTAL_BYTES] ?: 0L,
            totalBytesTransferred = prefs[KEY_TRANSFERRED_BYTES] ?: 0L,
            startedAtMillis = prefs[KEY_STARTED_AT] ?: 0L,
            lastUpdatedAtMillis = prefs[KEY_UPDATED_AT] ?: 0L
        )
    }

    override suspend fun clearActiveJournal() {
        dataStore.edit { prefs ->
            prefs.remove(KEY_TRANSFER_ID)
            prefs.remove(KEY_PEER_NAME)
            prefs.remove(KEY_DIRECTION)
            prefs.remove(KEY_CURRENT_FILE)
            prefs.remove(KEY_COMPLETED_COUNT)
            prefs.remove(KEY_TOTAL_COUNT)
            prefs.remove(KEY_TOTAL_BYTES)
            prefs.remove(KEY_TRANSFERRED_BYTES)
            prefs.remove(KEY_STARTED_AT)
            prefs.remove(KEY_UPDATED_AT)
            prefs.remove(KEY_ACTIVE_ENCODED_RESUME)
        }
    }

    override suspend fun saveResumableJournal(journal: ActiveTransferJournal) {
        val encoded = ResumeJournalCodec.encodeToBase64(journal)
        dataStore.edit { prefs ->
            prefs[resumableKey(journal.transferId)] = encoded
        }
    }

    override suspend fun readResumableJournal(transferId: String): ActiveTransferJournal? {
        val prefs = dataStore.data.first()
        val encoded = prefs[resumableKey(transferId)] ?: return null
        return when (val res = ResumeJournalCodec.decodeFromBase64WithDiagnostics(encoded)) {
            is JournalDecodeResult.Success -> {
                if (res.migratedFromVersion != null) {
                    runCatching { saveResumableJournal(res.journal) }
                }
                res.journal
            }
            else -> null
        }
    }

    override suspend fun readAllResumableJournals(): List<ActiveTransferJournal> {
        val prefs = dataStore.data.first()
        val result = ArrayList<ActiveTransferJournal>()
        val migratedToPersist = ArrayList<ActiveTransferJournal>()
        for ((key, value) in prefs.asMap()) {
            if (!key.name.startsWith(RESUMABLE_KEY_PREFIX)) continue
            val encoded = value as? String ?: continue
            val decoded = ResumeJournalCodec.decodeFromBase64WithDiagnostics(encoded)
            if (decoded is JournalDecodeResult.Success) {
                result.add(decoded.journal)
                if (decoded.migratedFromVersion != null) {
                    migratedToPersist.add(decoded.journal)
                }
            }
        }
        migratedToPersist.forEach { migrated ->
            runCatching { saveResumableJournal(migrated) }
        }
        return result.sortedByDescending { it.lastUpdatedAtMillis }
    }

    override suspend fun removeResumableJournal(transferId: String) {
        dataStore.edit { prefs ->
            prefs.remove(resumableKey(transferId))
            if (prefs[KEY_TRANSFER_ID] == transferId) {
                prefs.remove(KEY_TRANSFER_ID)
                prefs.remove(KEY_PEER_NAME)
                prefs.remove(KEY_DIRECTION)
                prefs.remove(KEY_CURRENT_FILE)
                prefs.remove(KEY_COMPLETED_COUNT)
                prefs.remove(KEY_TOTAL_COUNT)
                prefs.remove(KEY_TOTAL_BYTES)
                prefs.remove(KEY_TRANSFERRED_BYTES)
                prefs.remove(KEY_STARTED_AT)
                prefs.remove(KEY_UPDATED_AT)
                prefs.remove(KEY_ACTIVE_ENCODED_RESUME)
            }
        }
    }

    private companion object {
        const val RESUMABLE_KEY_PREFIX = "resumable_journal_"
        fun resumableKey(transferId: String) = stringPreferencesKey("$RESUMABLE_KEY_PREFIX$transferId")

        val KEY_TRANSFER_ID = stringPreferencesKey("active_transfer_id")
        val KEY_PEER_NAME = stringPreferencesKey("active_peer_name")
        val KEY_DIRECTION = stringPreferencesKey("active_direction")
        val KEY_CURRENT_FILE = stringPreferencesKey("active_current_file")
        val KEY_COMPLETED_COUNT = intPreferencesKey("active_completed_count")
        val KEY_TOTAL_COUNT = intPreferencesKey("active_total_count")
        val KEY_TOTAL_BYTES = longPreferencesKey("active_total_bytes")
        val KEY_TRANSFERRED_BYTES = longPreferencesKey("active_transferred_bytes")
        val KEY_STARTED_AT = longPreferencesKey("active_started_at")
        val KEY_UPDATED_AT = longPreferencesKey("active_updated_at")
        val KEY_ACTIVE_ENCODED_RESUME = stringPreferencesKey("active_encoded_resume_v1")
    }
}

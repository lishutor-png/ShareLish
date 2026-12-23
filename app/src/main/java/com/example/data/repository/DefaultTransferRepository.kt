package com.example.data.repository

import com.example.core.common.AppDispatchers
import com.example.core.common.DefaultAppDispatchers
import com.example.core.diagnostics.DiagnosticCategory
import com.example.core.diagnostics.DiagnosticLevel
import com.example.core.diagnostics.ShareLishDiagnostics
import com.example.core.network.tcp.ActiveConnectionSession
import com.example.core.network.tcp.ProtocolFrame
import com.example.core.network.tcp.ProtocolMessageType
import com.example.core.network.tcp.SessionChannelListener
import com.example.core.network.tcp.SessionRole
import com.example.core.network.tcp.SessionSecurityBinding
import com.example.core.network.tcp.TransferProtocol
import com.example.core.storage.FileStreamReader
import com.example.core.storage.FileStreamWriter
import com.example.core.transfer.ActiveTransferJournal
import com.example.core.transfer.DuplicateFilePolicy
import com.example.core.transfer.FileTransferEngine
import com.example.core.transfer.IncomingTransferOffer
import com.example.core.transfer.NoOpTransferServiceController
import com.example.core.transfer.ResumeCapabilities
import com.example.core.transfer.ResumeHandshakeContext
import com.example.core.transfer.ResumeProtocolCodec
import com.example.core.transfer.ResumeSessionState
import com.example.core.transfer.SelectedLocalFile
import com.example.core.transfer.TransferApprovalDecision
import com.example.core.transfer.TransferCancellationManager
import com.example.core.transfer.TransferErrorCode
import com.example.core.transfer.TransferInterruptionReason
import com.example.core.transfer.TransferRecoveryStore
import com.example.core.transfer.TransferResumeEngine
import com.example.core.transfer.TransferResumeStatus
import com.example.core.transfer.TransferServiceController
import com.example.core.transfer.TransferSessionState
import com.example.core.transfer.isActive
import com.example.domain.model.TransferDirection
import com.example.domain.model.TransferState
import com.example.domain.model.TransferSummary
import com.example.domain.repository.TransferRepository
import java.io.IOException
import java.net.Socket
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Real Stage 3B implementation of [TransferRepository].
 *
 * Bridges authenticated Stage 3A TCP sockets with [FileTransferEngine], SAF buffered streaming,
 * explicit receiver manifest consent, cancellation, and real in-memory verified history.
 * Zero fake/simulated transfer records or progress timers are emitted.
 */
class DefaultTransferRepository(
    private val dispatchers: AppDispatchers = DefaultAppDispatchers(),
    private val streamReader: FileStreamReader? = null,
    private val streamWriter: FileStreamWriter? = null,
    private val fileTransferEngine: FileTransferEngine = FileTransferEngine(),
    private val cancellationManager: TransferCancellationManager = TransferCancellationManager(),
    private val serviceController: TransferServiceController = NoOpTransferServiceController(),
    private val recoveryStore: TransferRecoveryStore? = null,
    private val resumeEngine: TransferResumeEngine = TransferResumeEngine(),
    private val onDisconnectSession: (suspend () -> Unit)? = null,
    private val clock: () -> Long = { System.currentTimeMillis() }
) : TransferRepository, SessionChannelListener {

    private val _transferHistory = MutableStateFlow<List<TransferSummary>>(emptyList())
    override val transferHistory: Flow<List<TransferSummary>> = _transferHistory.asStateFlow()
    override val lastTransfer: Flow<TransferSummary?> = _transferHistory.map { it.firstOrNull() }

    private val _transferState = MutableStateFlow<TransferSessionState>(TransferSessionState.Idle)
    override val transferState: StateFlow<TransferSessionState> = _transferState.asStateFlow()

    private val _incomingOffer = MutableStateFlow<IncomingTransferOffer?>(null)
    override val incomingOffer: StateFlow<IncomingTransferOffer?> = _incomingOffer.asStateFlow()

    private val _selectedFiles = MutableStateFlow<List<SelectedLocalFile>>(emptyList())
    override val selectedFiles: StateFlow<List<SelectedLocalFile>> = _selectedFiles.asStateFlow()

    private val _resumableTransfers = MutableStateFlow<List<ActiveTransferJournal>>(emptyList())
    override val resumableTransfers: StateFlow<List<ActiveTransferJournal>> = _resumableTransfers.asStateFlow()

    private val sessionMutex = Mutex()
    private val sendInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
    private val activeSecurityBindings = java.util.concurrent.ConcurrentHashMap<String, SessionSecurityBinding>()
    private val activeResumeIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private var activeSenderSocket: Socket? = null
    private var activeSenderSession: ActiveConnectionSession? = null
    private var activeSenderLocalDeviceId: String = ""
    @Volatile
    private var activeSenderGeneration: Long? = null
    @Volatile
    private var activeSenderSessionId: String? = null
    @Volatile
    private var activeReceiverGeneration: Long? = null
    @Volatile
    private var activeReceiverSessionId: String? = null
    @Volatile
    private var lastTransferPeerDeviceId: String = ""
    private var senderSessionClosedDeferred: CompletableDeferred<Unit>? = null
    private var pendingApprovalDeferred: CompletableDeferred<TransferApprovalDecision>? = null
    private var pendingApprovalTransferId: String? = null
    private var pendingApprovalGeneration: Long? = null
    private var pendingApprovalSessionId: String? = null
    private var lastJournalWriteMillis: Long = 0L
    private var activeTransferStartedAtMillis: Long = 0L
    private val journalExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        ShareLishDiagnostics.recordNonFatal(
            category = DiagnosticCategory.RECOVERY,
            component = "TransferRepository.journal",
            throwable = throwable,
            code = "JOURNAL_ERR"
        )
    }
    private val journalScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + dispatchers.io + journalExceptionHandler
    )

    override fun onSessionSecurityEstablished(binding: SessionSecurityBinding) {
        activeSecurityBindings[binding.sessionId] = binding
    }

    override fun onSessionSecurityClosed(sessionId: String) {
        activeSecurityBindings.remove(sessionId)
    }

    private fun applyTransferState(state: TransferSessionState) {
        val previous = _transferState.value
        _transferState.value = state
        if (state.isActive) {
            if (!previous.isActive) {
                activeTransferStartedAtMillis = clock()
                lastJournalWriteMillis = 0L
                serviceController.startForActiveTransfer()
            }
            if (recoveryStore != null) {
                journalScope.launch { persistJournalThrottled(state) }
            }
        } else {
            if (previous.isActive) {
                if (recoveryStore != null) {
                    journalScope.launch { clearJournalSafely() }
                }
                serviceController.stopWhenIdle()
            }
        }
    }

    private suspend fun persistJournalThrottled(state: TransferSessionState) {
        val store = recoveryStore ?: return
        val now = clock()
        val progress = when (state) {
            is TransferSessionState.Transferring -> state.progress
            is TransferSessionState.Verifying -> state.progress
            else -> return
        }
        val shouldWrite = (now - lastJournalWriteMillis) >= 1_500L || state is TransferSessionState.Verifying
        if (!shouldWrite) return
        lastJournalWriteMillis = now
        val completed = progress.files.count {
            it.status == com.example.core.transfer.TransferFileStatus.VERIFIED_COMPLETED ||
                it.status == com.example.core.transfer.TransferFileStatus.SKIPPED
        }
        runCatching {
            store.saveActiveJournal(
                ActiveTransferJournal(
                    transferId = progress.transferId,
                    peerName = progress.peerName,
                    direction = progress.direction,
                    currentFileName = progress.currentFileName,
                    completedFileCount = completed,
                    totalFileCount = progress.totalFileCount,
                    totalBytes = progress.totalBytes,
                    totalBytesTransferred = progress.totalBytesTransferred,
                    startedAtMillis = activeTransferStartedAtMillis.takeIf { it > 0L } ?: now,
                    lastUpdatedAtMillis = now
                )
            )
        }
    }

    private suspend fun clearJournalSafely() {
        recoveryStore?.let { store ->
            runCatching { store.clearActiveJournal() }
        }
    }

    override suspend fun onSessionEstablished(
        socket: Socket,
        session: ActiveConnectionSession,
        localDeviceId: String,
        generation: Long
    ) {
        if (session.role == SessionRole.RECEIVER) {
            sessionMutex.withLock {
                activeReceiverGeneration = generation
                activeReceiverSessionId = session.sessionId
                lastTransferPeerDeviceId = session.peerDeviceId
                if (!_transferState.value.isActive) {
                    _transferState.value = TransferSessionState.Idle
                }
            }
            runReceiverLoop(socket, session, localDeviceId, generation)
        } else {
            val closedSignal = CompletableDeferred<Unit>()
            sessionMutex.withLock {
                activeSenderSocket = socket
                activeSenderSession = session
                activeSenderLocalDeviceId = localDeviceId
                activeSenderGeneration = generation
                activeSenderSessionId = session.sessionId
                lastTransferPeerDeviceId = session.peerDeviceId
                senderSessionClosedDeferred = closedSignal
                _incomingOffer.value = null
                _transferState.value = TransferSessionState.Idle
            }
            try {
                closedSignal.await()
            } finally {
                sessionMutex.withLock {
                    if (activeSenderSocket === socket && activeSenderGeneration == generation) {
                        activeSenderSocket = null
                        activeSenderSession = null
                        activeSenderGeneration = null
                        activeSenderSessionId = null
                        senderSessionClosedDeferred = null
                    }
                }
                withContext(dispatchers.io) {
                    runCatching { socket.close() }
                }
                stopServiceIfIdle()
            }
        }
    }

    /**
     * Clears stale non-active UI/transfer state when initiating a connection to a peer
     * (e.g. switching from HP 2 to HP 3) while strictly preserving transfer history.
     */
    fun clearStaleTransferStateForNewConnection(peerDeviceId: String) {
        val current = _transferState.value
        if (!current.isActive) {
            _transferState.value = TransferSessionState.Idle
            _incomingOffer.value = null
            if (lastTransferPeerDeviceId.isNotEmpty() && lastTransferPeerDeviceId != peerDeviceId) {
                _selectedFiles.value = emptyList()
            }
        }
    }

    private fun stopServiceIfIdle() {
        if (!_transferState.value.isActive && activeResumeIds.isEmpty()) {
            serviceController.stopWhenIdle()
        }
    }

    override fun addSelectedFiles(files: List<SelectedLocalFile>) {
        if (files.isEmpty()) return
        _selectedFiles.update { current ->
            val existingUris = current.mapTo(HashSet()) { it.uriString }
            current + files.filter { existingUris.add(it.uriString) }
        }
    }

    override fun removeSelectedFile(fileId: String) {
        _selectedFiles.update { list -> list.filterNot { it.fileId == fileId } }
    }

    override fun clearSelectedFiles() {
        _selectedFiles.value = emptyList()
    }

    override suspend fun startSendingSelectedFiles() {
        val reader = streamReader ?: run {
            _transferState.value = TransferSessionState.Failed(
                peerName = "",
                errorCode = TransferErrorCode.SOURCE_UNREADABLE,
                message = "Pembaca file belum dikonfigurasi.",
                completedFileCount = 0,
                totalFileCount = 0
            )
            return
        }

        val files = _selectedFiles.value
        if (files.isEmpty()) return
        if (!sendInFlight.compareAndSet(false, true)) return

        val sendContext = try {
            sessionMutex.withLock {
                val s = activeSenderSocket
                val sess = activeSenderSession
                val gen = activeSenderGeneration
                val socketReady = s != null &&
                    !s.isClosed &&
                    s.isConnected &&
                    !s.isInputShutdown &&
                    !s.isOutputShutdown
                if (!socketReady || sess == null || gen == null) {
                    ShareLishDiagnostics.record(
                        DiagnosticCategory.TRANSFER,
                        DiagnosticLevel.WARN,
                        "SEND_ABORTED_DISCONNECTED",
                        "Pengiriman dibatalkan karena sesi atau socket sudah tertutup."
                    )
                    _transferState.value = TransferSessionState.Failed(
                        peerName = sess?.peerDisplayName.orEmpty(),
                        errorCode = TransferErrorCode.DISCONNECTED,
                        message = "Koneksi ke ${sess?.peerDisplayName ?: "perangkat penerima"} sudah terputus. Hubungkan ulang perangkat terlebih dahulu.",
                        completedFileCount = 0,
                        totalFileCount = files.size
                    )
                    sendInFlight.set(false)
                    return
                }
                SendContext(s, sess, activeSenderLocalDeviceId, gen, senderSessionClosedDeferred)
            }
        } catch (t: Throwable) {
            sendInFlight.set(false)
            throw t
        }
        val (socket, session, localDeviceId, generation, closedSignal) = sendContext

        try {
            val result = withContext(dispatchers.io) {
                fileTransferEngine.sendFiles(
                    input = socket.getInputStream(),
                    output = socket.getOutputStream(),
                    localDeviceId = localDeviceId,
                    sessionId = session.sessionId,
                    peerName = session.peerDisplayName,
                    selectedFiles = files,
                    streamReader = reader,
                    cancellationManager = cancellationManager,
                    onStateChanged = { state ->
                        if (activeSenderGeneration == generation &&
                            activeSenderSessionId == session.sessionId
                        ) {
                            applyTransferState(state)
                        }
                    },
                    isTlsEncrypted = session.isTlsEncrypted,
                    tlsProtocol = session.tlsProtocol.orEmpty()
                )
            }

            val stillCurrent = activeSenderGeneration == generation &&
                activeSenderSessionId == session.sessionId
            if (stillCurrent) {
                persistOrClearJournalForResult(result)
            }
            recordHistoryIfTerminal(result)
            if (result is TransferSessionState.Completed && stillCurrent) {
                _selectedFiles.value = emptyList()
            }

            if (!result.isActive) {
                // Always release the single-transfer TCP/TLS session once a terminal state is reached
                // so neither sender nor receiver remains stuck in BUSY on subsequent sends.
                withContext(dispatchers.io) {
                    if (!socket.isClosed &&
                        !(result is TransferSessionState.Failed && result.errorCode == TransferErrorCode.DISCONNECTED)
                    ) {
                        runCatching {
                            TransferProtocol.writeFrame(
                                socket.getOutputStream(),
                                ProtocolFrame(
                                    type = ProtocolMessageType.DISCONNECT,
                                    deviceId = localDeviceId,
                                    sessionId = session.sessionId,
                                    requestId = UUID.randomUUID().toString().replace("-", "").take(12)
                                )
                            )
                        }
                    }
                    runCatching { socket.close() }
                }
                closedSignal?.complete(Unit)
            }
        } finally {
            sendInFlight.set(false)
            stopServiceIfIdle()
        }
    }

    private data class SendContext(
        val socket: Socket,
        val session: ActiveConnectionSession,
        val localDeviceId: String,
        val generation: Long,
        val closedSignal: CompletableDeferred<Unit>?
    )

    private suspend fun persistOrClearJournalForResult(result: TransferSessionState) {
        if (!result.isActive) {
            clearJournalSafely()
        }
    }

    override suspend fun approveIncomingTransfer(
        transferId: String,
        duplicatePolicy: DuplicateFilePolicy
    ): Boolean = sessionMutex.withLock {
        if (pendingApprovalTransferId != transferId) return@withLock false
        if (pendingApprovalSessionId != null && pendingApprovalSessionId != activeReceiverSessionId) {
            return@withLock false
        }
        val deferred = pendingApprovalDeferred ?: return@withLock false
        _incomingOffer.value = null
        pendingApprovalDeferred = null
        pendingApprovalTransferId = null
        pendingApprovalGeneration = null
        pendingApprovalSessionId = null
        deferred.complete(
            TransferApprovalDecision(
                approved = true,
                duplicatePolicy = duplicatePolicy
            )
        )
    }

    override suspend fun rejectIncomingTransfer(transferId: String): Boolean = sessionMutex.withLock {
        if (pendingApprovalTransferId != transferId) return@withLock false
        if (pendingApprovalSessionId != null && pendingApprovalSessionId != activeReceiverSessionId) {
            return@withLock false
        }
        val deferred = pendingApprovalDeferred ?: return@withLock false
        _incomingOffer.value = null
        pendingApprovalDeferred = null
        pendingApprovalTransferId = null
        pendingApprovalGeneration = null
        pendingApprovalSessionId = null
        deferred.complete(
            TransferApprovalDecision(
                approved = false,
                rejectReason = "Daftar file ditolak oleh penerima."
            )
        )
    }

    override suspend fun cancelActiveTransfer(reason: String) {
        cancellationManager.requestCancel(reason)
        val socketToClose = sessionMutex.withLock {
            pendingApprovalDeferred?.complete(
                TransferApprovalDecision(approved = false, rejectReason = reason)
            )
            pendingApprovalDeferred = null
            pendingApprovalTransferId = null
            _incomingOffer.value = null
            val currentSocket = activeSenderSocket
            senderSessionClosedDeferred?.complete(Unit)
            currentSocket
        }
        runCatching { socketToClose?.close() }
        onDisconnectSession?.let { disconnect ->
            runCatching { disconnect() }
        }
        clearJournalSafely()
        val current = _transferState.value
        if (current.isActive) {
            val peerName = when (current) {
                is TransferSessionState.Transferring -> current.progress.peerName
                is TransferSessionState.Verifying -> current.progress.peerName
                is TransferSessionState.AwaitingManifestApproval -> current.peerName
                else -> ""
            }
            val (done, total) = when (current) {
                is TransferSessionState.Transferring -> current.progress.files.count {
                    it.status == com.example.core.transfer.TransferFileStatus.VERIFIED_COMPLETED
                } to current.progress.totalFileCount
                is TransferSessionState.Verifying -> current.progress.files.count {
                    it.status == com.example.core.transfer.TransferFileStatus.VERIFIED_COMPLETED
                } to current.progress.totalFileCount
                is TransferSessionState.AwaitingManifestApproval -> 0 to current.manifest.fileCount
                is TransferSessionState.PreparingManifest -> 0 to current.fileCount
                else -> 0 to 0
            }
            val cancelled = TransferSessionState.Cancelled(
                peerName = peerName,
                reason = reason,
                completedFileCount = done,
                totalFileCount = total
            )
            _transferState.value = cancelled
            recordHistoryIfTerminal(cancelled)
        }
        serviceController.stopWhenIdle()
    }

    override suspend fun handleNetworkLostDuringTransfer() {
        val current = _transferState.value
        if (!current.isActive) return
        val peerName = when (current) {
            is TransferSessionState.Transferring -> current.progress.peerName
            is TransferSessionState.Verifying -> current.progress.peerName
            is TransferSessionState.AwaitingManifestApproval -> current.peerName
            else -> ""
        }
        cancellationManager.requestCancel("Koneksi Wi-Fi terputus.")
        sessionMutex.withLock {
            pendingApprovalDeferred?.complete(
                TransferApprovalDecision(approved = false, rejectReason = "Koneksi Wi-Fi terputus.")
            )
            pendingApprovalDeferred = null
            pendingApprovalTransferId = null
            _incomingOffer.value = null
            senderSessionClosedDeferred?.complete(Unit)
        }
        onDisconnectSession?.let { disconnect ->
            runCatching { disconnect() }
        }
        clearJournalSafely()
        val failed = TransferSessionState.Failed(
            peerName = peerName,
            errorCode = TransferErrorCode.DISCONNECTED,
            message = "Koneksi Wi-Fi terputus sebelum transfer selesai & terverifikasi.",
            completedFileCount = 0,
            totalFileCount = when (current) {
                is TransferSessionState.Transferring -> current.progress.totalFileCount
                is TransferSessionState.Verifying -> current.progress.totalFileCount
                is TransferSessionState.AwaitingManifestApproval -> current.manifest.fileCount
                is TransferSessionState.PreparingManifest -> current.fileCount
                else -> 0
            }
        )
        _transferState.value = failed
        recordHistoryIfTerminal(failed)
        serviceController.stopWhenIdle()
    }

    override suspend fun recoverInterruptedTransferIfNeeded(): Boolean {
        val journal = recoveryStore?.let { runCatching { it.readActiveJournal() }.getOrNull() }
        val savedResumables = recoveryStore?.let {
            runCatching { it.readAllResumableJournals() }.getOrDefault(emptyList())
        }.orEmpty()

        // Normalize any incomplete durable resumable journals to WAITING_RECONNECT without faking auto-resume.
        val normalizedResumables = savedResumables
            .filter { it.isResumable }
            .map { j ->
                if (j.status == TransferResumeStatus.ACTIVE ||
                    j.status == TransferResumeStatus.RESUMING ||
                    j.status == TransferResumeStatus.CHECKING_FILES ||
                    j.status == TransferResumeStatus.VERIFYING_CHUNKS ||
                    j.status == TransferResumeStatus.VERIFYING_FINAL
                ) {
                    j.copy(status = TransferResumeStatus.WAITING_RECONNECT, lastUpdatedAtMillis = clock()).also { paused ->
                        runCatching { recoveryStore?.saveResumableJournal(paused) }
                    }
                } else {
                    j
                }
            }
            .toMutableList()

        val activeTransferIds = HashSet<String>()
        activeTransferIds.addAll(activeResumeIds)
        if (_transferState.value.isActive) {
            when (val s = _transferState.value) {
                is TransferSessionState.Transferring -> activeTransferIds.add(s.progress.transferId)
                is TransferSessionState.Verifying -> activeTransferIds.add(s.progress.transferId)
                is TransferSessionState.AwaitingManifestApproval -> activeTransferIds.add(s.manifest.transferId)
                else -> Unit
            }
        }
        normalizedResumables.forEach { activeTransferIds.add(it.transferId) }

        if (journal != null && journal.isResumable) {
            val pausedJournal = journal.copy(
                status = TransferResumeStatus.WAITING_RECONNECT,
                lastUpdatedAtMillis = clock()
            )
            activeTransferIds.add(pausedJournal.transferId)
            runCatching { recoveryStore?.saveResumableJournal(pausedJournal) }
            if (normalizedResumables.none { it.transferId == pausedJournal.transferId }) {
                normalizedResumables.add(0, pausedJournal)
            }
        }

        _resumableTransfers.value = normalizedResumables.sortedByDescending { it.lastUpdatedAtMillis }

        // Remove orphaned temporary staging files ONLY; keep `.part` staging for valid resumable transfers
        // and NEVER touch completed/verified user files.
        withContext(dispatchers.io) {
            streamWriter?.cleanupOrphanedStagingFiles(activeTransferIds)
        }

        if (journal == null || _transferState.value.isActive) {
            return normalizedResumables.isNotEmpty()
        }

        val interrupted = journal.toInterruptedSummary(
            reason = TransferInterruptionReason.PROCESS_DEATH,
            nowMillis = clock()
        )
        _transferHistory.update { listOf(interrupted) + it.take(49) }
        val message = if (journal.isResumable) {
            "Transfer terputus dan dapat dilanjutkan setelah kedua perangkat kembali di Wi-Fi lokal yang sama."
        } else {
            "Transfer sebelumnya terputus karena proses aplikasi dihentikan. File sementara dibersihkan."
        }
        _transferState.value = TransferSessionState.Failed(
            peerName = journal.peerName,
            errorCode = TransferErrorCode.DISCONNECTED,
            message = message,
            completedFileCount = journal.completedFileCount,
            totalFileCount = journal.totalFileCount
        )
        clearJournalSafely()
        return true
    }

    override suspend fun requestResumeTransfer(transferId: String): Result<Unit> {
        val store = recoveryStore
            ?: return Result.failure(IllegalStateException("Penyimpanan pemulihan tidak tersedia."))
        val reader = streamReader
            ?: return Result.failure(IllegalStateException("Pembaca file tidak tersedia."))
        val journal = store.readResumableJournal(transferId)
            ?: return Result.failure(IllegalStateException("Catatan transfer tidak ditemukan atau rusak."))
        if (!journal.isResumable) {
            return Result.failure(IllegalStateException("Transfer ini tidak dapat dilanjutkan."))
        }

        val (socket, session, localDeviceId) = sessionMutex.withLock {
            val s = activeSenderSocket
            val sess = activeSenderSession
            if (s == null || s.isClosed || sess == null) {
                return Result.failure(
                    IllegalStateException(
                        "Belum ada sesi aman aktif. Hubungkan kembali kedua perangkat di Wi-Fi lokal yang sama."
                    )
                )
            }
            Triple(s, sess, activeSenderLocalDeviceId)
        }

        val securityBinding = activeSecurityBindings[session.sessionId]
        if (!session.isTlsEncrypted || securityBinding == null) {
            return Result.failure(
                SecurityException("Resume hanya diizinkan melalui sesi mutual TLS baru.")
            )
        }

        val handshake = ResumeHandshakeContext(
            sessionId = session.sessionId,
            sessionToken = securityBinding.ephemeralSessionToken,
            localDeviceId = localDeviceId,
            peerDeviceId = session.peerDeviceId,
            peerName = session.peerDisplayName,
            localCertFingerprintSha256 = securityBinding.localCertFingerprintSha256,
            peerCertFingerprintSha256 = securityBinding.peerCertFingerprintSha256,
            tlsProtocol = session.tlsProtocol.orEmpty(),
            localCapabilities = ResumeCapabilities.LOCAL_SUPPORTED,
            remoteCapabilities = ResumeCapabilities.LOCAL_SUPPORTED
        )

        if (!activeResumeIds.add(transferId)) {
            return Result.failure(IllegalStateException("Transfer ini sedang dilanjutkan."))
        }
        serviceController.startForActiveTransfer()
        val resumeResult = try {
            withContext(dispatchers.io) {
                resumeEngine.sendResumable(
                    input = socket.getInputStream(),
                    output = socket.getOutputStream(),
                    handshake = handshake,
                    journal = journal,
                    streamReader = reader,
                    recoveryStore = store,
                    cancellationManager = cancellationManager,
                    onStateChanged = { state ->
                        if (state is ResumeSessionState.Invalid ||
                            state is ResumeSessionState.Failed ||
                            state is ResumeSessionState.Cancelled
                        ) {
                            journalScope.launch { refreshResumableList() }
                        }
                    }
                )
            }
        } finally {
            activeResumeIds.remove(transferId)
            serviceController.stopWhenIdle()
            refreshResumableList()
        }

        return when (resumeResult) {
            is ResumeSessionState.Completed -> {
                _transferHistory.update { list ->
                    val summary = TransferSummary(
                        id = resumeResult.transferId,
                        fileName = resumeResult.savedFileNames.firstOrNull() ?: "${resumeResult.completedFileCount} file",
                        totalBytes = resumeResult.totalBytes,
                        direction = TransferDirection.SENT,
                        peerDeviceName = resumeResult.peerName,
                        state = TransferState.COMPLETED,
                        timestampMillis = clock()
                    )
                    listOf(summary) + list.filterNot { it.id == summary.id }.take(49)
                }
                Result.success(Unit)
            }
            is ResumeSessionState.Invalid -> Result.failure(IllegalStateException(resumeResult.message))
            is ResumeSessionState.Failed -> Result.failure(IOException(resumeResult.message))
            is ResumeSessionState.Cancelled -> Result.failure(IllegalStateException("Melanjutkan transfer dibatalkan."))
            else -> Result.success(Unit)
        }
    }

    override suspend fun deleteResumableTransfer(transferId: String) {
        if (transferId in activeResumeIds) {
            // Refuse to delete staging/journal while this transfer is actively resuming.
            return
        }
        val store = recoveryStore
        val existing = store?.let { runCatching { it.readResumableJournal(transferId) }.getOrNull() }
            ?: _resumableTransfers.value.firstOrNull { it.transferId == transferId }
        withContext(dispatchers.io) {
            existing?.files?.forEach { fileMeta ->
                streamWriter?.deleteStagingFile(transferId, fileMeta.fileId)
            }
        }
        store?.let { runCatching { it.removeResumableJournal(transferId) } }
        _resumableTransfers.update { list -> list.filterNot { it.transferId == transferId } }
        _transferHistory.update { list -> list.filterNot { it.id == transferId && it.state == TransferState.RESUMABLE } }
    }

    private suspend fun refreshResumableList() {
        val list = recoveryStore?.let {
            runCatching { it.readAllResumableJournals() }.getOrDefault(emptyList())
        }.orEmpty()
        _resumableTransfers.value = list.filter { it.isResumable }.sortedByDescending { it.lastUpdatedAtMillis }
    }

    override fun resetTransferState() {
        val state = _transferState.value
        if (!state.isActive) {
            _transferState.value = TransferSessionState.Idle
        }
    }

    private suspend fun runReceiverLoop(
        socket: Socket,
        session: ActiveConnectionSession,
        localDeviceId: String,
        generation: Long
    ) {
        val writer = streamWriter ?: return
        val (input, output) = try {
            socket.getInputStream() to socket.getOutputStream()
        } catch (e: IOException) {
            ShareLishDiagnostics.recordNonFatal(
                category = DiagnosticCategory.TRANSFER,
                component = "TransferRepository.recvStreams",
                throwable = e,
                code = "RECV_STREAM_OPEN_ERR"
            )
            handleReceiverDisconnect(session.peerDisplayName, generation, session.sessionId)
            return
        }

        ShareLishDiagnostics.record(
            DiagnosticCategory.TRANSFER,
            DiagnosticLevel.INFO,
            "RECV_SESSION_START",
            "Loop penerima aktif (tls=${session.isTlsEncrypted})."
        )

        try {
            while (!socket.isClosed) {
                val frame = try {
                    TransferProtocol.readFrame(input)
                } catch (_: IOException) {
                    handleReceiverDisconnect(session.peerDisplayName, generation, session.sessionId)
                    return
                }

                when (frame.type) {
                    ProtocolMessageType.TRANSFER_MANIFEST -> {
                        ShareLishDiagnostics.record(
                            DiagnosticCategory.TRANSFER,
                            DiagnosticLevel.INFO,
                            "RECV_MANIFEST_RECEIVED",
                            "Manifest transfer masuk diterima."
                        )
                        val result = try {
                            fileTransferEngine.receiveTransfer(
                                manifestFrame = frame,
                                input = input,
                                output = output,
                                localDeviceId = localDeviceId,
                                sessionId = session.sessionId,
                                peerName = session.peerDisplayName,
                                storageWriter = writer,
                                cancellationManager = cancellationManager,
                                onRequestApproval = { offer ->
                                    awaitReceiverApproval(offer, generation, session.sessionId)
                                },
                                onStateChanged = { state ->
                                    if (activeReceiverGeneration == generation &&
                                        activeReceiverSessionId == session.sessionId
                                    ) {
                                        applyTransferState(state)
                                    }
                                },
                                isTlsEncrypted = session.isTlsEncrypted,
                                tlsProtocol = session.tlsProtocol.orEmpty()
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            ShareLishDiagnostics.recordNonFatal(
                                category = DiagnosticCategory.TRANSFER,
                                component = "TransferRepository.receive",
                                throwable = e,
                                code = "RECV_UNEXPECTED_ERR"
                            )
                            val failed = TransferSessionState.Failed(
                                peerName = session.peerDisplayName,
                                errorCode = TransferErrorCode.IO_ERROR,
                                message = "Penerimaan file gagal (${e.javaClass.simpleName}). File sementara dibersihkan.",
                                completedFileCount = 0,
                                totalFileCount = 0
                            )
                            if (activeReceiverGeneration == generation &&
                                activeReceiverSessionId == session.sessionId
                            ) {
                                applyTransferState(failed)
                            }
                            failed
                        }
                        if (activeReceiverGeneration == generation &&
                            activeReceiverSessionId == session.sessionId
                        ) {
                            clearJournalSafely()
                        }
                        recordHistoryIfTerminal(result)
                        if (!result.isActive) {
                            // For Completed/Rejected, wait briefly for the sender's orderly DISCONNECT/EOF
                            // so the sender always drains the final FILE_VERIFIED or TRANSFER_REJECT frame
                            // before the TLS socket closes. Always exit afterwards so receiver returns READY.
                            if (result is TransferSessionState.Completed || result is TransferSessionState.Rejected) {
                                withContext(dispatchers.io) {
                                    runCatching {
                                        socket.soTimeout = POST_TRANSFER_DISCONNECT_WAIT_MS
                                        TransferProtocol.readFrame(input)
                                    }
                                }
                            }
                            return
                        }
                    }

                    ProtocolMessageType.RESUME_MANIFEST -> {
                        val store = recoveryStore ?: continue
                        val manifest = runCatching {
                            ResumeProtocolCodec.decodeResumeManifest(frame.payload)
                        }.getOrNull() ?: continue
                        val journal = runCatching { store.readResumableJournal(manifest.transferId) }.getOrNull() ?: continue
                        val securityBinding = activeSecurityBindings[session.sessionId]
                        if (!session.isTlsEncrypted || securityBinding == null) continue
                        val handshake = ResumeHandshakeContext(
                            sessionId = session.sessionId,
                            sessionToken = securityBinding.ephemeralSessionToken,
                            localDeviceId = localDeviceId,
                            peerDeviceId = session.peerDeviceId,
                            peerName = session.peerDisplayName,
                            localCertFingerprintSha256 = securityBinding.localCertFingerprintSha256,
                            peerCertFingerprintSha256 = securityBinding.peerCertFingerprintSha256,
                            tlsProtocol = session.tlsProtocol.orEmpty(),
                            localCapabilities = ResumeCapabilities.LOCAL_SUPPORTED,
                            remoteCapabilities = ResumeCapabilities.LOCAL_SUPPORTED
                        )
                        if (!activeResumeIds.add(journal.transferId)) continue
                        serviceController.startForActiveTransfer()
                        try {
                            val result = resumeEngine.receiveResumable(
                                input = input,
                                output = output,
                                handshake = handshake,
                                journal = journal,
                                streamWriter = writer,
                                recoveryStore = store,
                                cancellationManager = cancellationManager,
                                onStateChanged = {}
                            )
                            if (result is ResumeSessionState.Completed) {
                                _transferHistory.update { list ->
                                    val summary = TransferSummary(
                                        id = result.transferId,
                                        fileName = result.savedFileNames.firstOrNull()
                                            ?: "${result.completedFileCount} file",
                                        totalBytes = result.totalBytes,
                                        direction = TransferDirection.RECEIVED,
                                        peerDeviceName = result.peerName,
                                        state = TransferState.COMPLETED,
                                        timestampMillis = clock()
                                    )
                                    listOf(summary) + list.filterNot { it.id == summary.id }.take(49)
                                }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            ShareLishDiagnostics.recordNonFatal(
                                category = DiagnosticCategory.RESUME,
                                component = "TransferRepository.resume",
                                throwable = e,
                                code = "RESUME_RECV_ERR"
                            )
                        } finally {
                            activeResumeIds.remove(journal.transferId)
                            serviceController.stopWhenIdle()
                            refreshResumableList()
                        }
                    }

                    ProtocolMessageType.HEARTBEAT_PING -> {
                        runCatching {
                            TransferProtocol.writeFrame(
                                output,
                                ProtocolFrame(
                                    type = ProtocolMessageType.HEARTBEAT_PONG,
                                    deviceId = localDeviceId,
                                    sessionId = session.sessionId,
                                    requestId = frame.requestId
                                )
                            )
                        }.onFailure {
                            handleReceiverDisconnect(session.peerDisplayName, generation, session.sessionId)
                            return
                        }
                    }

                    ProtocolMessageType.DISCONNECT -> {
                        handleReceiverDisconnect(session.peerDisplayName, generation, session.sessionId)
                        return
                    }

                    else -> Unit
                }
            }
        } finally {
            ShareLishDiagnostics.record(
                DiagnosticCategory.TRANSFER,
                DiagnosticLevel.INFO,
                "RECV_SESSION_END",
                "Loop penerima selesai."
            )
            sessionMutex.withLock {
                if (activeReceiverGeneration == generation && activeReceiverSessionId == session.sessionId) {
                    activeReceiverGeneration = null
                    activeReceiverSessionId = null
                    pendingApprovalDeferred?.cancel()
                    pendingApprovalDeferred = null
                    pendingApprovalTransferId = null
                    pendingApprovalGeneration = null
                    pendingApprovalSessionId = null
                    _incomingOffer.value = null
                }
            }
            clearJournalSafely()
            stopServiceIfIdle()
        }
    }

    private suspend fun awaitReceiverApproval(
        offer: IncomingTransferOffer,
        generation: Long,
        sessionId: String
    ): TransferApprovalDecision {
        val deferred = CompletableDeferred<TransferApprovalDecision>()
        sessionMutex.withLock {
            pendingApprovalDeferred?.cancel()
            pendingApprovalDeferred = deferred
            pendingApprovalTransferId = offer.manifest.transferId
            pendingApprovalGeneration = generation
            pendingApprovalSessionId = sessionId
            _incomingOffer.value = offer
        }
        return try {
            deferred.await()
        } finally {
            sessionMutex.withLock {
                if (pendingApprovalDeferred === deferred) {
                    pendingApprovalDeferred = null
                    pendingApprovalTransferId = null
                    pendingApprovalGeneration = null
                    pendingApprovalSessionId = null
                    _incomingOffer.value = null
                }
            }
        }
    }

    private suspend fun handleReceiverDisconnect(
        peerName: String,
        generation: Long,
        sessionId: String
    ) {
        if (activeReceiverGeneration != generation || activeReceiverSessionId != sessionId) return
        val current = _transferState.value
        if (current.isActive) {
            cancellationManager.requestCancel("Koneksi terputus.")
            clearJournalSafely()
            val failed = TransferSessionState.Failed(
                peerName = peerName,
                errorCode = TransferErrorCode.DISCONNECTED,
                message = "Koneksi terputus sebelum transfer selesai.",
                completedFileCount = 0,
                totalFileCount = 0
            )
            _transferState.value = failed
            recordHistoryIfTerminal(failed)
            serviceController.stopWhenIdle()
        }
    }

    private fun recordHistoryIfTerminal(state: TransferSessionState) {
        val summary = when (state) {
            is TransferSessionState.Completed -> {
                val label = if (state.files.size == 1) {
                    state.files.first().savedDisplayName
                } else {
                    "${state.files.first().savedDisplayName} (+${state.files.size - 1} lainnya)"
                }
                TransferSummary(
                    id = state.transferId,
                    fileName = label,
                    totalBytes = state.totalBytes,
                    direction = state.direction,
                    peerDeviceName = state.peerName,
                    state = TransferState.COMPLETED,
                    timestampMillis = clock()
                )
            }

            is TransferSessionState.Cancelled -> TransferSummary(
                id = UUID.randomUUID().toString().take(12),
                fileName = "${state.totalFileCount} file",
                totalBytes = 0L,
                direction = TransferDirection.SENT,
                peerDeviceName = state.peerName,
                state = TransferState.CANCELLED,
                timestampMillis = clock()
            )

            is TransferSessionState.Failed -> TransferSummary(
                id = UUID.randomUUID().toString().take(12),
                fileName = if (state.totalFileCount > 0) "${state.totalFileCount} file" else "Transfer",
                totalBytes = 0L,
                direction = TransferDirection.RECEIVED,
                peerDeviceName = state.peerName,
                state = TransferState.FAILED,
                timestampMillis = clock()
            )

            else -> null
        }
        if (summary != null) {
            val (level, code, msg) = when (state) {
                is TransferSessionState.Completed -> Triple(
                    DiagnosticLevel.OK,
                    "TRANSFER_COMPLETED",
                    "Transfer selesai & terverifikasi SHA-256 (${state.files.size} file, ${state.totalBytes} B)."
                )
                is TransferSessionState.Cancelled -> Triple(
                    DiagnosticLevel.WARN,
                    "TRANSFER_CANCELLED",
                    "Transfer dibatalkan (${state.completedFileCount}/${state.totalFileCount} file selesai)."
                )
                is TransferSessionState.Failed -> Triple(
                    DiagnosticLevel.ERROR,
                    "TRANSFER_${state.errorCode.name}",
                    "Transfer gagal (${state.errorCode.name})."
                )
                else -> Triple(DiagnosticLevel.INFO, "TRANSFER_EVENT", "Status transfer diperbarui.")
            }
            ShareLishDiagnostics.record(DiagnosticCategory.TRANSFER, level, code, msg)
            _transferHistory.update { listOf(summary) + it.take(49) }
        }
    }

    companion object {
        const val POST_TRANSFER_DISCONNECT_WAIT_MS = 1_500
    }
}

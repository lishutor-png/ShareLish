package com.example.core.network.tcp

import java.net.Socket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Single source of truth for the active connection session and pending consent/code verification.
 *
 * Uses a monotonic generation token so stale callbacks from closed sockets can never overwrite
 * the state of a newer session.
 */
class ConnectionSessionManager(
    private val rateLimitWindowMs: Long = DEFAULT_RATE_LIMIT_WINDOW_MS,
    private val maxAttemptsPerWindow: Int = DEFAULT_MAX_ATTEMPTS_PER_WINDOW,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private val mutex = Mutex()

    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Idle)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _incomingRequest = MutableStateFlow<IncomingConnectionRequest?>(null)
    val incomingRequest: StateFlow<IncomingConnectionRequest?> = _incomingRequest.asStateFlow()

    private var activeGeneration: Long = 0L
    private var activeSocket: Socket? = null
    private var activePeerDeviceId: String? = null
    private var activeSessionId: String? = null
    private var pendingApprovalDeferred: CompletableDeferred<Boolean>? = null
    private var pendingOutgoingCodeDeferred: CompletableDeferred<Boolean>? = null
    private var pendingOutgoingCodeSessionId: String? = null
    private val recentAttemptsByDevice = HashMap<String, MutableList<Long>>()

    suspend fun beginSession(peerDeviceId: String, initialState: ConnectionState): Long =
        mutex.withLock {
            closeActiveSocketLocked()
            cancelPendingDeferredsLocked()
            _incomingRequest.value = null
            val gen = ++activeGeneration
            activePeerDeviceId = peerDeviceId
            activeSessionId = null
            _connectionState.value = initialState
            gen
        }

    suspend fun attachSocket(generation: Long, socket: Socket): Boolean = mutex.withLock {
        if (generation != activeGeneration) {
            runCatching { socket.close() }
            return@withLock false
        }
        activeSocket = socket
        true
    }

    suspend fun hasActiveSessionForPeer(peerDeviceId: String): Boolean = mutex.withLock {
        val state = _connectionState.value
        val active = isBusyState(state)
        active && activePeerDeviceId == peerDeviceId
    }

    suspend fun isSessionBusy(): Boolean = mutex.withLock {
        isBusyState(_connectionState.value)
    }

    suspend fun isRateLimited(senderDeviceId: String): Boolean = mutex.withLock {
        val now = clock()
        val timestamps = recentAttemptsByDevice.getOrPut(senderDeviceId) { mutableListOf() }
        timestamps.removeAll { now - it > rateLimitWindowMs }
        if (timestamps.size >= maxAttemptsPerWindow) {
            return@withLock true
        }
        timestamps.add(now)
        false
    }

    suspend fun registerIncomingApproval(
        generation: Long,
        request: IncomingConnectionRequest
    ): CompletableDeferred<Boolean>? = mutex.withLock {
        if (generation != activeGeneration) return@withLock null
        val deferred = CompletableDeferred<Boolean>()
        pendingApprovalDeferred?.cancel()
        pendingApprovalDeferred = deferred
        activeSessionId = request.sessionId
        _incomingRequest.value = request
        _connectionState.value = if (request.requiresCodeVerification &&
            request.verificationCode != null &&
            request.peerCertFingerprintShort != null
        ) {
            ConnectionState.AwaitingCodeVerification(
                peerName = request.senderDisplayName,
                peerDeviceId = request.senderDeviceId,
                sessionId = request.sessionId,
                verificationCode = request.verificationCode,
                peerCertFingerprintShort = request.peerCertFingerprintShort,
                isIncoming = true,
                isFingerprintChanged = request.isFingerprintChanged,
                tlsProtocol = request.tlsProtocol ?: "TLSv1.2",
                previousCertFingerprintShort = request.previousCertFingerprintShort
            )
        } else {
            ConnectionState.AwaitingApproval(
                peerName = request.senderDisplayName,
                peerDeviceId = request.senderDeviceId,
                sessionId = request.sessionId,
                isIncoming = true,
                isTlsVerified = request.isTlsVerified,
                tlsProtocol = request.tlsProtocol,
                peerCertFingerprintShort = request.peerCertFingerprintShort
            )
        }
        deferred
    }

    suspend fun registerOutgoingCodeVerification(
        generation: Long,
        sessionId: String,
        peerName: String,
        peerDeviceId: String,
        verificationCode: String,
        peerCertFingerprintShort: String,
        isFingerprintChanged: Boolean,
        tlsProtocol: String,
        previousCertFingerprintShort: String? = null
    ): CompletableDeferred<Boolean>? = mutex.withLock {
        if (generation != activeGeneration) return@withLock null
        val deferred = CompletableDeferred<Boolean>()
        pendingOutgoingCodeDeferred?.cancel()
        pendingOutgoingCodeDeferred = deferred
        pendingOutgoingCodeSessionId = sessionId
        activeSessionId = sessionId
        _connectionState.value = ConnectionState.AwaitingCodeVerification(
            peerName = peerName,
            peerDeviceId = peerDeviceId,
            sessionId = sessionId,
            verificationCode = verificationCode,
            peerCertFingerprintShort = peerCertFingerprintShort,
            isIncoming = false,
            isFingerprintChanged = isFingerprintChanged,
            tlsProtocol = tlsProtocol,
            previousCertFingerprintShort = previousCertFingerprintShort
        )
        deferred
    }

    suspend fun respondToIncomingRequest(sessionId: String, approved: Boolean): Boolean =
        mutex.withLock {
            val request = _incomingRequest.value ?: return@withLock false
            if (request.sessionId != sessionId) return@withLock false
            if (activeSessionId != sessionId || activePeerDeviceId != request.senderDeviceId) {
                return@withLock false
            }
            val deferred = pendingApprovalDeferred ?: return@withLock false
            _incomingRequest.value = null
            pendingApprovalDeferred = null
            deferred.complete(approved)
        }

    suspend fun respondToVerificationCode(sessionId: String, approved: Boolean): Boolean =
        mutex.withLock {
            // Check incoming receiver approval first
            val incoming = _incomingRequest.value
            if (incoming != null && incoming.sessionId == sessionId) {
                if (activeSessionId != sessionId || activePeerDeviceId != incoming.senderDeviceId) {
                    return@withLock false
                }
                val deferred = pendingApprovalDeferred ?: return@withLock false
                _incomingRequest.value = null
                pendingApprovalDeferred = null
                return@withLock deferred.complete(approved)
            }
            // Otherwise check outgoing sender code verification
            if (pendingOutgoingCodeSessionId == sessionId && activeSessionId == sessionId) {
                val deferred = pendingOutgoingCodeDeferred ?: return@withLock false
                pendingOutgoingCodeDeferred = null
                pendingOutgoingCodeSessionId = null
                return@withLock deferred.complete(approved)
            }
            false
        }

    suspend fun updateStateIfCurrent(generation: Long, newState: ConnectionState): Boolean =
        mutex.withLock {
            if (generation != activeGeneration) return@withLock false
            val targetPeerId = when (newState) {
                is ConnectionState.Connecting -> newState.peerDeviceId
                is ConnectionState.SecuringTls -> newState.peerDeviceId
                is ConnectionState.AwaitingApproval -> newState.peerDeviceId
                is ConnectionState.AwaitingCodeVerification -> newState.peerDeviceId
                is ConnectionState.Connected -> newState.session.peerDeviceId
                else -> null
            }
            if (targetPeerId != null &&
                !activePeerDeviceId.isNullOrEmpty() &&
                activePeerDeviceId != targetPeerId
            ) {
                return@withLock false
            }
            when (newState) {
                is ConnectionState.AwaitingApproval -> activeSessionId = newState.sessionId
                is ConnectionState.AwaitingCodeVerification -> activeSessionId = newState.sessionId
                is ConnectionState.Connected -> activeSessionId = newState.session.sessionId
                else -> Unit
            }
            if (newState !is ConnectionState.AwaitingApproval &&
                newState !is ConnectionState.AwaitingCodeVerification
            ) {
                _incomingRequest.value = null
            }
            _connectionState.value = newState
            true
        }

    suspend fun finishSessionIfCurrent(generation: Long, terminalState: ConnectionState) =
        mutex.withLock {
            if (generation != activeGeneration) return@withLock
            closeActiveSocketLocked()
            cancelPendingDeferredsLocked()
            _incomingRequest.value = null
            activePeerDeviceId = null
            activeSessionId = null
            _connectionState.value = terminalState
        }

    suspend fun cancelOrDisconnectCurrent(
        asCancelled: Boolean = false,
        disconnectReason: String = "Koneksi diakhiri."
    ) = mutex.withLock {
        val previousPeerName = when (val state = _connectionState.value) {
            is ConnectionState.Connecting -> state.peerName
            is ConnectionState.SecuringTls -> state.peerName
            is ConnectionState.AwaitingApproval -> state.peerName
            is ConnectionState.AwaitingCodeVerification -> state.peerName
            is ConnectionState.Connected -> state.session.peerDisplayName
            else -> null
        }
        activeGeneration++
        completePendingFalseLocked()
        _incomingRequest.value = null
        closeActiveSocketLocked()
        activePeerDeviceId = null
        activeSessionId = null
        if (previousPeerName != null) {
            _connectionState.value = if (asCancelled) {
                ConnectionState.Cancelled(previousPeerName)
            } else {
                ConnectionState.Disconnected(previousPeerName, disconnectReason)
            }
        } else {
            _connectionState.value = ConnectionState.Idle
        }
    }

    suspend fun resetToIdle() = mutex.withLock {
        activeGeneration++
        completePendingFalseLocked()
        _incomingRequest.value = null
        closeActiveSocketLocked()
        activePeerDeviceId = null
        activeSessionId = null
        _connectionState.value = ConnectionState.Idle
    }

    suspend fun getActivePeerDeviceId(): String? = mutex.withLock {
        if (isBusyState(_connectionState.value)) activePeerDeviceId else null
    }

    /**
     * Immediately terminates the live session (and rejects pending approvals/SAS prompts) if it
     * belongs to [peerDeviceId]. Returns true if an active session for that peer was closed.
     */
    suspend fun disconnectIfPeer(
        peerDeviceId: String,
        reason: String = "Kepercayaan perangkat dicabut. Sesi dihentikan."
    ): Boolean = mutex.withLock {
        val matches = activePeerDeviceId == peerDeviceId && isBusyState(_connectionState.value)
        if (!matches) return@withLock false
        val peerName = currentPeerDisplayNameLocked() ?: "Perangkat"
        activeGeneration++
        completePendingFalseLocked()
        _incomingRequest.value = null
        closeActiveSocketLocked()
        activePeerDeviceId = null
        activeSessionId = null
        _connectionState.value = ConnectionState.Disconnected(peerName, reason)
        true
    }

    /**
     * Immediately terminates any live connection session when all trusted peers are cleared.
     */
    suspend fun disconnectAllActiveSessions(
        reason: String = "Semua perangkat tepercaya dihapus. Sesi dihentikan."
    ): Boolean = mutex.withLock {
        if (!isBusyState(_connectionState.value)) return@withLock false
        val peerName = currentPeerDisplayNameLocked() ?: "Perangkat"
        activeGeneration++
        completePendingFalseLocked()
        _incomingRequest.value = null
        closeActiveSocketLocked()
        activePeerDeviceId = null
        activeSessionId = null
        _connectionState.value = ConnectionState.Disconnected(peerName, reason)
        true
    }

    private fun currentPeerDisplayNameLocked(): String? = when (val state = _connectionState.value) {
        is ConnectionState.Connecting -> state.peerName
        is ConnectionState.SecuringTls -> state.peerName
        is ConnectionState.AwaitingApproval -> state.peerName
        is ConnectionState.AwaitingCodeVerification -> state.peerName
        is ConnectionState.Connected -> state.session.peerDisplayName
        else -> null
    }

    suspend fun dispose() = mutex.withLock {
        activeGeneration++
        cancelPendingDeferredsLocked()
        _incomingRequest.value = null
        closeActiveSocketLocked()
        activePeerDeviceId = null
        activeSessionId = null
        recentAttemptsByDevice.clear()
        _connectionState.value = ConnectionState.Idle
    }

    private fun isBusyState(state: ConnectionState): Boolean =
        state is ConnectionState.Connecting ||
            state is ConnectionState.SecuringTls ||
            state is ConnectionState.AwaitingApproval ||
            state is ConnectionState.AwaitingCodeVerification ||
            state is ConnectionState.Connected

    private fun cancelPendingDeferredsLocked() {
        pendingApprovalDeferred?.cancel()
        pendingApprovalDeferred = null
        pendingOutgoingCodeDeferred?.cancel()
        pendingOutgoingCodeDeferred = null
        pendingOutgoingCodeSessionId = null
    }

    private fun completePendingFalseLocked() {
        pendingApprovalDeferred?.complete(false)
        pendingApprovalDeferred = null
        pendingOutgoingCodeDeferred?.complete(false)
        pendingOutgoingCodeDeferred = null
        pendingOutgoingCodeSessionId = null
    }

    private fun closeActiveSocketLocked() {
        val socket = activeSocket
        activeSocket = null
        if (socket != null) {
            runCatching { socket.close() }
        }
    }

    companion object {
        const val DEFAULT_RATE_LIMIT_WINDOW_MS = 10_000L
        const val DEFAULT_MAX_ATTEMPTS_PER_WINDOW = 3
    }
}

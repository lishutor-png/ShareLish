package com.example.data.repository

import com.example.core.common.AppDispatchers
import com.example.core.diagnostics.DiagnosticCategory
import com.example.core.diagnostics.DiagnosticLevel
import com.example.core.diagnostics.ShareLishDiagnostics
import com.example.core.network.NetworkStatus
import com.example.core.network.nsd.DiscoveredDevice
import com.example.core.network.tcp.ConnectionFailureReason
import com.example.core.network.tcp.ConnectionSessionManager
import com.example.core.network.tcp.ConnectionState
import com.example.core.network.tcp.IncomingConnectionRequest
import com.example.core.network.tcp.TcpClientManager
import com.example.core.network.tcp.TcpServerManager
import com.example.core.network.tcp.TcpServerState
import com.example.domain.repository.ConnectionRepository
import com.example.domain.repository.NetworkRepository
import com.example.domain.repository.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Default implementation bridging TcpServerManager, TcpClientManager, ConnectionSessionManager,
 * NetworkRepository, and SettingsRepository.
 *
 * Automatically cancels invalid active sessions if Wi-Fi drops, and never persists peer IPs.
 */
class DefaultConnectionRepository(
    private val sessionManager: ConnectionSessionManager,
    private val tcpServerManager: TcpServerManager,
    private val tcpClientManager: TcpClientManager,
    private val networkRepository: NetworkRepository,
    private val settingsRepository: SettingsRepository,
    dispatchers: AppDispatchers,
    private val onStartingNewConnection: ((peerDeviceId: String) -> Unit)? = null,
    private val networkDropGraceMs: Long = DEFAULT_NETWORK_DROP_GRACE_MS
) : ConnectionRepository {

    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private var networkObserverJob: Job? = null
    private var pendingNetworkDropJob: Job? = null

    override val connectionState: StateFlow<ConnectionState> = sessionManager.connectionState
    override val incomingRequest: StateFlow<IncomingConnectionRequest?> =
        sessionManager.incomingRequest
    override val serverState: StateFlow<TcpServerState> = tcpServerManager.serverState

    init {
        networkObserverJob = scope.launch {
            networkRepository.networkStatus
                .distinctUntilChanged()
                .collect { status ->
                    handleNetworkChange(status)
                }
        }
    }

    override suspend fun connectToDevice(device: DiscoveredDevice) {
        onStartingNewConnection?.invoke(device.deviceId)
        val currentNetwork = networkRepository.getCurrentStatus()
        if (!currentNetwork.isReadyForLocalSharing) {
            val generation = sessionManager.beginSession(
                peerDeviceId = device.deviceId,
                initialState = ConnectionState.Connecting(device.displayName, device.deviceId)
            )
            sessionManager.finishSessionIfCurrent(
                generation,
                ConnectionState.Failed(
                    peerName = device.displayName,
                    reason = ConnectionFailureReason.NETWORK_UNAVAILABLE,
                    detailMessage = "Hubungkan ke Wi-Fi lokal terlebih dahulu."
                )
            )
            return
        }

        val settings = settingsRepository.settings.first()
        val ownDeviceId = settingsRepository.getOrCreateAnonymousDeviceId()
        tcpClientManager.connect(
            hostAddress = device.hostAddress,
            port = device.port,
            peerDeviceId = device.deviceId,
            peerDisplayName = device.displayName,
            localDeviceId = ownDeviceId,
            localDisplayName = settings.deviceIdentity.displayName
        )
    }

    override suspend fun approveIncomingRequest(sessionId: String): Boolean {
        return sessionManager.respondToIncomingRequest(sessionId = sessionId, approved = true)
    }

    override suspend fun rejectIncomingRequest(sessionId: String): Boolean {
        return sessionManager.respondToIncomingRequest(sessionId = sessionId, approved = false)
    }

    override suspend fun confirmVerificationCode(sessionId: String): Boolean {
        return sessionManager.respondToVerificationCode(sessionId = sessionId, approved = true)
    }

    override suspend fun rejectVerificationCode(sessionId: String): Boolean {
        return sessionManager.respondToVerificationCode(sessionId = sessionId, approved = false)
    }

    override suspend fun cancelOrDisconnect() {
        val isConnecting = connectionState.value is ConnectionState.Connecting ||
            connectionState.value is ConnectionState.SecuringTls ||
            connectionState.value is ConnectionState.AwaitingApproval ||
            connectionState.value is ConnectionState.AwaitingCodeVerification
        tcpClientManager.disconnectCurrent(sendByeFrame = !isConnecting)
    }

    override suspend fun resetIdle() {
        sessionManager.resetToIdle()
    }

    override suspend fun shutdown() {
        pendingNetworkDropJob?.cancel()
        pendingNetworkDropJob = null
        networkObserverJob?.cancel()
        networkObserverJob = null
        tcpClientManager.shutdown()
        tcpServerManager.shutdown()
        scope.cancel()
    }

    private suspend fun handleNetworkChange(status: NetworkStatus) {
        if (status.isReadyForLocalSharing) {
            pendingNetworkDropJob?.cancel()
            pendingNetworkDropJob = null
            return
        }
        if (!sessionManager.isSessionBusy()) return
        if (networkDropGraceMs <= 0L) {
            disconnectForNetworkLoss()
            return
        }
        pendingNetworkDropJob?.cancel()
        pendingNetworkDropJob = scope.launch {
            delay(networkDropGraceMs)
            val rechecked = networkRepository.getCurrentStatus()
            if (!rechecked.isReadyForLocalSharing && sessionManager.isSessionBusy()) {
                disconnectForNetworkLoss()
            }
        }
    }

    private suspend fun disconnectForNetworkLoss() {
        ShareLishDiagnostics.record(
            DiagnosticCategory.NETWORK,
            DiagnosticLevel.WARN,
            "NETWORK_LOSS_DISCONNECT",
            "Sesi dihentikan karena koneksi Wi-Fi lokal terputus."
        )
        tcpClientManager.disconnectCurrent(
            sendByeFrame = false,
            asCancelled = false,
            disconnectReason = "Koneksi Wi-Fi terputus."
        )
    }

    companion object {
        const val DEFAULT_NETWORK_DROP_GRACE_MS = 1_500L
    }
}

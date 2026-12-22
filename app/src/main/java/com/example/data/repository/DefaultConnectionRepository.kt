package com.example.data.repository

import com.example.core.common.AppDispatchers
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
    dispatchers: AppDispatchers
) : ConnectionRepository {

    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private var networkObserverJob: Job? = null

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
        networkObserverJob?.cancel()
        networkObserverJob = null
        tcpClientManager.shutdown()
        tcpServerManager.shutdown()
        scope.cancel()
    }

    private suspend fun handleNetworkChange(status: NetworkStatus) {
        if (!status.isReadyForLocalSharing && sessionManager.isSessionBusy()) {
            sessionManager.cancelOrDisconnectCurrent(asCancelled = false)
        }
    }
}

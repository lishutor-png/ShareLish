package com.example.data.repository

import com.example.core.common.AppDispatchers
import com.example.core.diagnostics.DiagnosticCategory
import com.example.core.diagnostics.DiagnosticLevel
import com.example.core.diagnostics.ShareLishDiagnostics
import com.example.core.network.ConnectivityStatus
import com.example.core.network.NetworkStatus
import com.example.core.network.nsd.NetworkUnavailableReason
import com.example.core.network.nsd.NsdFailureReason
import com.example.core.network.nsd.NsdRegistrationState
import com.example.core.network.nsd.NsdServiceManager
import com.example.core.network.tcp.TcpServerManager
import com.example.core.network.tcp.TcpServerState
import com.example.domain.repository.NetworkRepository
import com.example.domain.repository.NsdRegistrationRepository
import com.example.domain.repository.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Coordinates NSD advertisement with the REAL TcpServerManager listening port.
 *
 * Guarantee (Stage 3A):
 * When TcpServerManager is provided, ServerSocket is ALWAYS bound & listening BEFORE
 * NSD advertises the service, and NSD always uses the exact bound ServerSocket port.
 * When Receive Mode stops or Wi-Fi drops, both NSD advertisement AND ServerSocket stop safely.
 */
class DefaultNsdRegistrationRepository(
    private val nsdServiceManager: NsdServiceManager,
    private val networkRepository: NetworkRepository,
    private val settingsRepository: SettingsRepository,
    dispatchers: AppDispatchers,
    private val tcpServerManager: TcpServerManager? = null,
    private val restartSettleDelayMs: Long = 0L
) : NsdRegistrationRepository {

    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val controlMutex = Mutex()

    private val _isReceiveModeEnabled = MutableStateFlow(false)
    override val isReceiveModeEnabled: StateFlow<Boolean> = _isReceiveModeEnabled.asStateFlow()

    override val registrationState: StateFlow<NsdRegistrationState> = nsdServiceManager.state

    private var networkObserverJob: Job? = null
    private var lastKnownNetwork: NetworkStatus = networkRepository.getCurrentStatus()

    init {
        startNetworkObserver()
    }

    override suspend fun startAdvertising() = controlMutex.withLock {
        _isReceiveModeEnabled.value = true
        if (networkObserverJob == null || networkObserverJob?.isActive != true) {
            startNetworkObserver()
        }
        val currentNetwork = networkRepository.getCurrentStatus()
        lastKnownNetwork = currentNetwork
        val api = ShareLishDiagnostics.safeApiLevel()
        ShareLishDiagnostics.record(
            DiagnosticCategory.DISCOVERY,
            DiagnosticLevel.INFO,
            "REGISTER_STARTED",
            "Permintaan mulai registrasi NSD (source=start api=$api iface=${currentNetwork.interfaceKind} ready=${currentNetwork.isReadyForLocalSharing})."
        )
        if (!currentNetwork.isReadyForLocalSharing) {
            val unavailableReason = mapUnavailableReason(currentNetwork)
            ShareLishDiagnostics.record(
                DiagnosticCategory.DISCOVERY,
                DiagnosticLevel.WARN,
                "REGISTER_FAILED",
                "Registrasi NSD tidak dimulai (reason=NETWORK_UNAVAILABLE detail=${unavailableReason.name} api=$api iface=${currentNetwork.interfaceKind})."
            )
            tcpServerManager?.stopServer()
            nsdServiceManager.stopRegistration(
                nextState = NsdRegistrationState.NetworkUnavailable(
                    reason = unavailableReason,
                    pendingRestart = true
                )
            )
            return@withLock
        }

        val currentState = registrationState.value
        val serverListening = tcpServerManager == null ||
            tcpServerManager.serverState.value is TcpServerState.Listening
        if (serverListening &&
            (currentState is NsdRegistrationState.Preparing ||
                currentState is NsdRegistrationState.Registered)
        ) {
            return@withLock
        }

        startServerAndRegister()
    }

    override suspend fun stopAdvertising(): Unit = controlMutex.withLock {
        _isReceiveModeEnabled.value = false
        nsdServiceManager.stopRegistration(nextState = NsdRegistrationState.Inactive)
        tcpServerManager?.stopServer()
    }

    override suspend fun retryAdvertising() = controlMutex.withLock {
        if (!_isReceiveModeEnabled.value) {
            _isReceiveModeEnabled.value = true
        }
        val currentNetwork = networkRepository.getCurrentStatus()
        lastKnownNetwork = currentNetwork
        val api = ShareLishDiagnostics.safeApiLevel()
        ShareLishDiagnostics.record(
            DiagnosticCategory.DISCOVERY,
            DiagnosticLevel.INFO,
            "REGISTER_STARTED",
            "Permintaan ulang registrasi NSD (source=retry api=$api iface=${currentNetwork.interfaceKind} ready=${currentNetwork.isReadyForLocalSharing})."
        )
        if (!currentNetwork.isReadyForLocalSharing) {
            val unavailableReason = mapUnavailableReason(currentNetwork)
            ShareLishDiagnostics.record(
                DiagnosticCategory.DISCOVERY,
                DiagnosticLevel.WARN,
                "REGISTER_FAILED",
                "Registrasi ulang NSD tidak dimulai (reason=NETWORK_UNAVAILABLE detail=${unavailableReason.name} api=$api iface=${currentNetwork.interfaceKind})."
            )
            tcpServerManager?.stopServer()
            nsdServiceManager.stopRegistration(
                nextState = NsdRegistrationState.NetworkUnavailable(
                    reason = unavailableReason,
                    pendingRestart = true
                )
            )
            return@withLock
        }
        nsdServiceManager.stopRegistration(nextState = NsdRegistrationState.Inactive)
        tcpServerManager?.stopServer()
        if (restartSettleDelayMs > 0L) {
            kotlinx.coroutines.delay(restartSettleDelayMs)
            if (!_isReceiveModeEnabled.value) return@withLock
        }
        startServerAndRegister()
    }

    override suspend fun shutdown() {
        controlMutex.withLock {
            _isReceiveModeEnabled.value = false
            networkObserverJob?.cancel()
            networkObserverJob = null
            nsdServiceManager.dispose()
            tcpServerManager?.shutdown()
        }
        scope.cancel()
    }

    private fun startNetworkObserver() {
        networkObserverJob?.cancel()
        networkObserverJob = scope.launch {
            networkRepository.networkStatus
                .distinctUntilChanged()
                .collect { status ->
                    handleNetworkTransition(status)
                }
        }
    }

    private suspend fun handleNetworkTransition(status: NetworkStatus) = controlMutex.withLock {
        val previous = lastKnownNetwork
        lastKnownNetwork = status

        if (!_isReceiveModeEnabled.value) {
            return@withLock
        }

        if (!status.isReadyForLocalSharing) {
            nsdServiceManager.stopRegistration(
                nextState = NsdRegistrationState.NetworkUnavailable(
                    reason = mapUnavailableReason(status),
                    pendingRestart = true
                )
            )
            tcpServerManager?.stopServer()
        } else {
            val state = registrationState.value
            val needsRestart = !previous.isReadyForLocalSharing ||
                state is NsdRegistrationState.NetworkUnavailable ||
                state is NsdRegistrationState.Inactive
            if (needsRestart) {
                startServerAndRegister()
            }
        }
    }

    private suspend fun startServerAndRegister() {
        val currentSettings = settingsRepository.settings.first()
        val anonymousId = settingsRepository.getOrCreateAnonymousDeviceId()
        val displayName = currentSettings.deviceIdentity.displayName

        val boundPort: Int? = if (tcpServerManager != null) {
            val serverResult = tcpServerManager.startServer(
                deviceId = anonymousId,
                displayName = displayName
            )
            serverResult.getOrElse { error ->
                ShareLishDiagnostics.record(
                    DiagnosticCategory.DISCOVERY,
                    DiagnosticLevel.ERROR,
                    "REGISTER_FAILED",
                    "Registrasi NSD dibatalkan karena server TCP gagal bind (error_code=${NsdServiceManager.ERROR_PORT_ALLOCATION} reason=TCP_SERVER_BIND_FAILED exc=${error.javaClass.simpleName} api=${ShareLishDiagnostics.safeApiLevel()} iface=${lastKnownNetwork.interfaceKind})."
                )
                // NEVER advertise NSD if TCP ServerSocket failed to bind!
                nsdServiceManager.stopRegistration(
                    nextState = NsdRegistrationState.Failed(
                        errorCode = NsdServiceManager.ERROR_PORT_ALLOCATION,
                        reason = NsdFailureReason.PORT_ALLOCATION_FAILED,
                        detailMessage = error.message ?: "Gagal menjalankan server TCP lokal."
                    )
                )
                return
            }
        } else {
            null
        }

        nsdServiceManager.startRegistration(
            rawDeviceName = displayName,
            anonymousDeviceId = anonymousId,
            explicitPort = boundPort
        )
    }

    private fun mapUnavailableReason(status: NetworkStatus): NetworkUnavailableReason {
        return when (status.connectivityStatus) {
            ConnectivityStatus.CONNECTED_OTHER -> NetworkUnavailableReason.NON_WIFI
            else -> NetworkUnavailableReason.DISCONNECTED
        }
    }
}

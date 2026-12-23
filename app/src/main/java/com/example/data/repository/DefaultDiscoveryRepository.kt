package com.example.data.repository

import com.example.core.common.AppDispatchers
import com.example.core.diagnostics.DiagnosticCategory
import com.example.core.diagnostics.DiagnosticLevel
import com.example.core.diagnostics.ShareLishDiagnostics
import com.example.core.network.ConnectivityStatus
import com.example.core.network.NetworkStatus
import com.example.core.network.nsd.DiscoveredDevice
import com.example.core.network.nsd.NetworkUnavailableReason
import com.example.core.network.nsd.NsdDiscoveryManager
import com.example.core.network.nsd.NsdDiscoveryState
import com.example.domain.repository.DiscoveryRepository
import com.example.domain.repository.NetworkRepository
import com.example.domain.repository.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Bridges NsdDiscoveryManager with NetworkRepository and SettingsRepository.
 * Automatically stops on Wi-Fi loss and restarts discovery when Wi-Fi returns
 * ONLY while discovery remains actively enabled (e.g. Sender screen open).
 */
class DefaultDiscoveryRepository(
    private val nsdDiscoveryManager: NsdDiscoveryManager,
    private val networkRepository: NetworkRepository,
    private val settingsRepository: SettingsRepository,
    dispatchers: AppDispatchers,
    private val restartSettleDelayMs: Long = 0L
) : DiscoveryRepository {

    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val controlMutex = Mutex()

    private val _isDiscoveryEnabled = MutableStateFlow(false)
    override val isDiscoveryEnabled: StateFlow<Boolean> = _isDiscoveryEnabled.asStateFlow()

    override val discoveryState: StateFlow<NsdDiscoveryState> = nsdDiscoveryManager.state
    override val discoveredDevices: StateFlow<List<DiscoveredDevice>> = nsdDiscoveryManager.devices

    private var networkObserverJob: Job? = null
    private var lastKnownNetwork: NetworkStatus = networkRepository.getCurrentStatus()

    init {
        startNetworkObserver()
    }

    override suspend fun startDiscovery() = controlMutex.withLock {
        _isDiscoveryEnabled.value = true
        if (networkObserverJob == null || networkObserverJob?.isActive != true) {
            startNetworkObserver()
        }
        val currentNetwork = networkRepository.getCurrentStatus()
        lastKnownNetwork = currentNetwork
        val api = ShareLishDiagnostics.safeApiLevel()
        ShareLishDiagnostics.record(
            DiagnosticCategory.DISCOVERY,
            DiagnosticLevel.INFO,
            "DISCOVERY_START_REQUESTED",
            "Permintaan mulai pencarian NSD (source=start api=$api iface=${currentNetwork.interfaceKind} ready=${currentNetwork.isReadyForLocalSharing})."
        )
        if (!currentNetwork.isReadyForLocalSharing) {
            val unavailableReason = mapUnavailableReason(currentNetwork)
            ShareLishDiagnostics.record(
                DiagnosticCategory.DISCOVERY,
                DiagnosticLevel.WARN,
                "DISCOVERY_START_FAILED",
                "Pencarian NSD tidak dimulai (reason=NETWORK_UNAVAILABLE detail=${unavailableReason.name} api=$api iface=${currentNetwork.interfaceKind})."
            )
            nsdDiscoveryManager.stopDiscovery(
                nextState = NsdDiscoveryState.NetworkUnavailable(
                    reason = unavailableReason,
                    pendingRestart = true
                ),
                clearDevices = true
            )
            return@withLock
        }

        if (discoveryState.value is NsdDiscoveryState.Discovering) {
            return@withLock
        }

        val ownId = settingsRepository.getOrCreateAnonymousDeviceId()
        nsdDiscoveryManager.startDiscovery(ownDeviceId = ownId)
    }

    override suspend fun refreshDiscovery() = controlMutex.withLock {
        _isDiscoveryEnabled.value = true
        if (networkObserverJob == null || networkObserverJob?.isActive != true) {
            startNetworkObserver()
        }
        val currentNetwork = networkRepository.getCurrentStatus()
        lastKnownNetwork = currentNetwork
        val api = ShareLishDiagnostics.safeApiLevel()
        ShareLishDiagnostics.record(
            DiagnosticCategory.DISCOVERY,
            DiagnosticLevel.INFO,
            "DISCOVERY_START_REQUESTED",
            "Permintaan mulai ulang pencarian NSD (source=refresh api=$api iface=${currentNetwork.interfaceKind} ready=${currentNetwork.isReadyForLocalSharing})."
        )
        if (!currentNetwork.isReadyForLocalSharing) {
            val unavailableReason = mapUnavailableReason(currentNetwork)
            ShareLishDiagnostics.record(
                DiagnosticCategory.DISCOVERY,
                DiagnosticLevel.WARN,
                "DISCOVERY_START_FAILED",
                "Pencarian ulang NSD tidak dimulai (reason=NETWORK_UNAVAILABLE detail=${unavailableReason.name} api=$api iface=${currentNetwork.interfaceKind})."
            )
            nsdDiscoveryManager.stopDiscovery(
                nextState = NsdDiscoveryState.NetworkUnavailable(
                    reason = unavailableReason,
                    pendingRestart = true
                ),
                clearDevices = true
            )
            return@withLock
        }

        val ownId = settingsRepository.getOrCreateAnonymousDeviceId()
        if (restartSettleDelayMs > 0L && discoveryState.value is NsdDiscoveryState.Discovering) {
            nsdDiscoveryManager.stopDiscovery(nextState = NsdDiscoveryState.Inactive, clearDevices = true)
            kotlinx.coroutines.delay(restartSettleDelayMs)
            if (!_isDiscoveryEnabled.value) return@withLock
            nsdDiscoveryManager.startDiscovery(ownDeviceId = ownId)
        } else {
            nsdDiscoveryManager.restartDiscovery(ownDeviceId = ownId)
        }
    }

    override suspend fun stopDiscovery() = controlMutex.withLock {
        _isDiscoveryEnabled.value = false
        nsdDiscoveryManager.stopDiscovery(
            nextState = NsdDiscoveryState.Inactive,
            clearDevices = true
        )
    }

    override suspend fun shutdown() {
        controlMutex.withLock {
            _isDiscoveryEnabled.value = false
            networkObserverJob?.cancel()
            networkObserverJob = null
            nsdDiscoveryManager.dispose()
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

        if (!_isDiscoveryEnabled.value) {
            return@withLock
        }

        if (!status.isReadyForLocalSharing) {
            val unavailableReason = mapUnavailableReason(status)
            ShareLishDiagnostics.record(
                DiagnosticCategory.DISCOVERY,
                DiagnosticLevel.WARN,
                "DISCOVERY_STOPPED",
                "Pencarian NSD dihentikan karena jaringan tidak siap (reason=network_lost detail=${unavailableReason.name} api=${ShareLishDiagnostics.safeApiLevel()} iface=${status.interfaceKind})."
            )
            nsdDiscoveryManager.stopDiscovery(
                nextState = NsdDiscoveryState.NetworkUnavailable(
                    reason = unavailableReason,
                    pendingRestart = true
                ),
                clearDevices = true
            )
        } else {
            val state = discoveryState.value
            val needsRestart = !previous.isReadyForLocalSharing ||
                state is NsdDiscoveryState.NetworkUnavailable ||
                state is NsdDiscoveryState.Inactive
            if (needsRestart) {
                val ownId = settingsRepository.getOrCreateAnonymousDeviceId()
                nsdDiscoveryManager.restartDiscovery(ownDeviceId = ownId)
            }
        }
    }

    private fun mapUnavailableReason(status: NetworkStatus): NetworkUnavailableReason {
        return when (status.connectivityStatus) {
            ConnectivityStatus.CONNECTED_OTHER -> NetworkUnavailableReason.NON_WIFI
            else -> NetworkUnavailableReason.DISCONNECTED
        }
    }
}

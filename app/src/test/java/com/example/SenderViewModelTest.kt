package com.example

import com.example.core.common.DeviceInfoProvider
import com.example.core.network.ConnectivityStatus
import com.example.core.network.NetworkMonitor
import com.example.core.network.NetworkStatus
import com.example.core.network.nsd.DiscoveredDevice
import com.example.core.network.nsd.NsdDiscoveryState
import com.example.data.local.PreferencesDataSource
import com.example.data.local.StoredPreferences
import com.example.data.repository.DefaultNetworkRepository
import com.example.data.repository.DefaultSettingsRepository
import com.example.core.network.tcp.ConnectionState
import com.example.core.network.tcp.IncomingConnectionRequest
import com.example.core.network.tcp.TcpServerState
import com.example.domain.repository.ConnectionRepository
import com.example.domain.repository.DiscoveryRepository
import com.example.domain.usecase.ConnectToDeviceUseCase
import com.example.domain.usecase.GetDeviceSettingsUseCase
import com.example.domain.usecase.ObserveConnectionStateUseCase
import com.example.domain.usecase.ObserveDiscoveredDevicesUseCase
import com.example.domain.usecase.ObserveDiscoveryStateUseCase
import com.example.domain.usecase.ObserveNetworkStatusUseCase
import com.example.domain.usecase.RefreshDiscoveryUseCase
import com.example.domain.usecase.StartDiscoveryUseCase
import com.example.domain.usecase.StopDiscoveryUseCase
import com.example.feature.sender.SenderViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SenderViewModelTest {

    private val testDispatcher = StandardTestDispatcher()

    private class FakePrefs : PreferencesDataSource {
        private val flow = MutableStateFlow(StoredPreferences(customDeviceName = "Sender Phone"))
        override val preferencesFlow: Flow<StoredPreferences> = flow
        override suspend fun setCustomDeviceName(name: String) {
            flow.update { it.copy(customDeviceName = name) }
        }
        override suspend fun clearCustomDeviceName() {
            flow.update { it.copy(customDeviceName = null) }
        }
        override suspend fun setThemeModeKey(key: String) {
            flow.update { it.copy(themeModeKey = key) }
        }
        override suspend fun setStorageFolderKey(key: String) {
            flow.update { it.copy(storageFolderKey = key) }
        }
        override suspend fun setAnonymousDeviceId(id: String) {
            flow.update { it.copy(anonymousDeviceId = id) }
        }
    }

    private class FakeDeviceInfo : DeviceInfoProvider {
        override fun getDefaultDeviceName(): String = "Default"
        override fun getAndroidSdkInt(): Int = 36
    }

    private class FakeNetworkMonitor : NetworkMonitor {
        private val flow = MutableStateFlow(
            NetworkStatus(
                connectivityStatus = ConnectivityStatus.CONNECTED_WIFI,
                isWifiConnected = true,
                isLocalNetworkAvailable = true
            )
        )
        override fun observeNetworkStatus(): Flow<NetworkStatus> = flow
        override fun getCurrentNetworkStatus(): NetworkStatus = flow.value
    }

    private class FakeDiscoveryRepo : DiscoveryRepository {
        val state = MutableStateFlow<NsdDiscoveryState>(NsdDiscoveryState.Inactive)
        val devices = MutableStateFlow<List<DiscoveredDevice>>(emptyList())
        val enabled = MutableStateFlow(false)
        var refreshCount = 0

        override val discoveryState: StateFlow<NsdDiscoveryState> = state
        override val discoveredDevices: StateFlow<List<DiscoveredDevice>> = devices
        override val isDiscoveryEnabled: StateFlow<Boolean> = enabled

        override suspend fun startDiscovery() {
            enabled.value = true
            state.value = NsdDiscoveryState.Discovering()
        }

        override suspend fun refreshDiscovery() {
            refreshCount++
            enabled.value = true
            state.value = NsdDiscoveryState.Discovering()
        }

        override suspend fun stopDiscovery() {
            enabled.value = false
            state.value = NsdDiscoveryState.Inactive
            devices.value = emptyList()
        }

        override suspend fun shutdown() {
            stopDiscovery()
        }
    }

    private class FakeConnectionRepo : ConnectionRepository {
        override val connectionState: StateFlow<ConnectionState> = MutableStateFlow(ConnectionState.Idle)
        override val incomingRequest: StateFlow<IncomingConnectionRequest?> = MutableStateFlow(null)
        override val serverState: StateFlow<TcpServerState> = MutableStateFlow(TcpServerState.Stopped)
        override suspend fun connectToDevice(device: DiscoveredDevice) = Unit
        override suspend fun approveIncomingRequest(sessionId: String): Boolean = false
        override suspend fun rejectIncomingRequest(sessionId: String): Boolean = false
        override suspend fun cancelOrDisconnect() = Unit
        override suspend fun resetIdle() = Unit
        override suspend fun shutdown() = Unit
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `manages discovery lifecycle and updates discovered devices list`() = runTest {
        val settingsRepo = DefaultSettingsRepository(FakePrefs(), FakeDeviceInfo())
        val networkRepo = DefaultNetworkRepository(FakeNetworkMonitor())
        val discoveryRepo = FakeDiscoveryRepo()
        val connectionRepo = FakeConnectionRepo()

        val viewModel = SenderViewModel(
            getDeviceSettingsUseCase = GetDeviceSettingsUseCase(settingsRepo),
            observeNetworkStatusUseCase = ObserveNetworkStatusUseCase(networkRepo),
            observeDiscoveryStateUseCase = ObserveDiscoveryStateUseCase(discoveryRepo),
            observeDiscoveredDevicesUseCase = ObserveDiscoveredDevicesUseCase(discoveryRepo),
            observeConnectionStateUseCase = ObserveConnectionStateUseCase(connectionRepo),
            startDiscoveryUseCase = StartDiscoveryUseCase(discoveryRepo),
            refreshDiscoveryUseCase = RefreshDiscoveryUseCase(discoveryRepo),
            stopDiscoveryUseCase = StopDiscoveryUseCase(discoveryRepo),
            connectToDeviceUseCase = ConnectToDeviceUseCase(connectionRepo)
        )

        val job = launch { viewModel.uiState.collect {} }
        advanceUntilIdle()

        viewModel.startDiscovery()
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.discoveryState is NsdDiscoveryState.Discovering)

        discoveryRepo.devices.value = listOf(
            DiscoveredDevice(
                deviceId = "peer100",
                displayName = "HP Sari",
                serviceName = "HP Sari",
                hostAddress = "192.168.1.25",
                port = 44444,
                protocolVersion = "1"
            )
        )
        advanceUntilIdle()
        assertEquals(1, viewModel.uiState.value.discoveredDevices.size)

        viewModel.refreshDiscovery()
        advanceUntilIdle()
        assertEquals(1, discoveryRepo.refreshCount)

        viewModel.stopDiscovery()
        advanceUntilIdle()
        assertEquals(NsdDiscoveryState.Inactive, viewModel.uiState.value.discoveryState)
        assertTrue(viewModel.uiState.value.discoveredDevices.isEmpty())

        job.cancel()
    }
}

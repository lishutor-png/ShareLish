package com.example

import com.example.core.common.DeviceInfoProvider
import com.example.core.network.ConnectivityStatus
import com.example.core.network.NetworkMonitor
import com.example.core.network.NetworkStatus
import com.example.core.network.nsd.NsdRegistrationState
import com.example.data.local.PreferencesDataSource
import com.example.data.local.StoredPreferences
import com.example.data.repository.DefaultNetworkRepository
import com.example.data.repository.DefaultSettingsRepository
import com.example.core.network.nsd.DiscoveredDevice
import com.example.core.network.tcp.ConnectionState
import com.example.core.network.tcp.IncomingConnectionRequest
import com.example.core.network.tcp.TcpServerState
import com.example.domain.repository.ConnectionRepository
import com.example.domain.repository.NsdRegistrationRepository
import com.example.domain.usecase.GetDeviceSettingsUseCase
import com.example.domain.usecase.ObserveConnectionStateUseCase
import com.example.domain.usecase.ObserveNetworkStatusUseCase
import com.example.domain.usecase.ObserveNsdRegistrationStateUseCase
import com.example.domain.usecase.RespondIncomingConnectionUseCase
import com.example.domain.usecase.RetryReceivingAdvertisementUseCase
import com.example.domain.usecase.StartReceivingAdvertisementUseCase
import com.example.domain.usecase.StopReceivingAdvertisementUseCase
import com.example.feature.receiver.ReceiverViewModel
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ReceiverViewModelTest {

    private val testDispatcher = StandardTestDispatcher()

    private class FakePrefs : PreferencesDataSource {
        private val flow = MutableStateFlow(StoredPreferences(customDeviceName = "Receiver Tab"))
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

    private class FakeNsdRepository : NsdRegistrationRepository {
        val state = MutableStateFlow<NsdRegistrationState>(NsdRegistrationState.Inactive)
        val enabled = MutableStateFlow(false)
        override val registrationState: StateFlow<NsdRegistrationState> = state
        override val isReceiveModeEnabled: StateFlow<Boolean> = enabled

        override suspend fun startAdvertising() {
            enabled.value = true
            state.value = NsdRegistrationState.Registered(
                registeredServiceName = "Receiver Tab",
                requestedServiceName = "Receiver Tab",
                serviceType = "_sharelish._tcp.",
                port = 44000,
                protocolVersion = "1",
                anonymousDeviceId = "abcd1234",
                wasNameRenamed = false
            )
        }

        override suspend fun stopAdvertising() {
            enabled.value = false
            state.value = NsdRegistrationState.Inactive
        }

        override suspend fun retryAdvertising() {
            startAdvertising()
        }

        override suspend fun shutdown() {
            stopAdvertising()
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
    fun `toggles Receive Mode on and off accurately`() = runTest {
        val settingsRepo = DefaultSettingsRepository(FakePrefs(), FakeDeviceInfo())
        val networkRepo = DefaultNetworkRepository(FakeNetworkMonitor())
        val nsdRepo = FakeNsdRepository()
        val connectionRepo = FakeConnectionRepo()

        val viewModel = ReceiverViewModel(
            getDeviceSettingsUseCase = GetDeviceSettingsUseCase(settingsRepo),
            observeNetworkStatusUseCase = ObserveNetworkStatusUseCase(networkRepo),
            observeNsdRegistrationStateUseCase = ObserveNsdRegistrationStateUseCase(nsdRepo),
            observeConnectionStateUseCase = ObserveConnectionStateUseCase(connectionRepo),
            startReceivingAdvertisementUseCase = StartReceivingAdvertisementUseCase(nsdRepo),
            stopReceivingAdvertisementUseCase = StopReceivingAdvertisementUseCase(nsdRepo),
            retryReceivingAdvertisementUseCase = RetryReceivingAdvertisementUseCase(nsdRepo),
            respondIncomingConnectionUseCase = RespondIncomingConnectionUseCase(connectionRepo)
        )

        val job = launch { viewModel.uiState.collect {} }
        advanceUntilIdle()

        assertFalse(viewModel.uiState.value.isReceiveModeEnabled)
        assertEquals(NsdRegistrationState.Inactive, viewModel.uiState.value.nsdState)

        viewModel.toggleReceiving(true)
        advanceUntilIdle()

        assertTrue(viewModel.uiState.value.isReceiveModeEnabled)
        assertTrue(viewModel.uiState.value.nsdState is NsdRegistrationState.Registered)

        viewModel.toggleReceiving(false)
        advanceUntilIdle()

        assertFalse(viewModel.uiState.value.isReceiveModeEnabled)
        assertEquals(NsdRegistrationState.Inactive, viewModel.uiState.value.nsdState)

        job.cancel()
    }
}

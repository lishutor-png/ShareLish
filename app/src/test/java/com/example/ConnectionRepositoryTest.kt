package com.example

import com.example.core.common.AppDispatchers
import com.example.core.common.DeviceInfoProvider
import com.example.core.network.ConnectivityStatus
import com.example.core.network.NetworkMonitor
import com.example.core.network.NetworkStatus
import com.example.core.network.nsd.DiscoveredDevice
import com.example.core.network.tcp.ConnectionFailureReason
import com.example.core.network.tcp.ConnectionSessionManager
import com.example.core.network.tcp.ConnectionState
import com.example.core.network.tcp.TcpClientManager
import com.example.core.network.tcp.TcpServerManager
import com.example.data.local.PreferencesDataSource
import com.example.data.local.StoredPreferences
import com.example.data.repository.DefaultConnectionRepository
import com.example.data.repository.DefaultNetworkRepository
import com.example.data.repository.DefaultSettingsRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectionRepositoryTest {

    private class TestDispatchers(dispatcher: CoroutineDispatcher) : AppDispatchers {
        override val io: CoroutineDispatcher = dispatcher
        override val default: CoroutineDispatcher = dispatcher
        override val main: CoroutineDispatcher = dispatcher
    }

    private class FakeNetworkMonitor(initial: NetworkStatus) : NetworkMonitor {
        val state = MutableStateFlow(initial)
        override fun observeNetworkStatus(): Flow<NetworkStatus> = state
        override fun getCurrentNetworkStatus(): NetworkStatus = state.value
    }

    private class FakePrefs : PreferencesDataSource {
        private val flow = MutableStateFlow(StoredPreferences(customDeviceName = "Sender Device"))
        override val preferencesFlow: Flow<StoredPreferences> = flow
        override suspend fun setCustomDeviceName(name: String) = flow.update { it.copy(customDeviceName = name) }
        override suspend fun clearCustomDeviceName() = flow.update { it.copy(customDeviceName = null) }
        override suspend fun setThemeModeKey(key: String) = flow.update { it.copy(themeModeKey = key) }
        override suspend fun setStorageFolderKey(key: String) = flow.update { it.copy(storageFolderKey = key) }
        override suspend fun setAnonymousDeviceId(id: String) = flow.update { it.copy(anonymousDeviceId = id) }
    }

    private class FakeDeviceInfo : DeviceInfoProvider {
        override fun getDefaultDeviceName(): String = "Default"
        override fun getAndroidSdkInt(): Int = 36
    }

    private val sampleDevice = DiscoveredDevice(
        deviceId = "peer_99",
        displayName = "Receiver Phone",
        serviceName = "Receiver Phone",
        hostAddress = "127.0.0.1",
        port = 45000,
        protocolVersion = "1"
    )

    @Test
    fun `fails cleanly with NETWORK_UNAVAILABLE when connecting offline`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val dispatchers = TestDispatchers(dispatcher)
        val monitor = FakeNetworkMonitor(NetworkStatus.Disconnected)
        val sessionManager = ConnectionSessionManager()
        val repo = DefaultConnectionRepository(
            sessionManager = sessionManager,
            tcpServerManager = TcpServerManager(sessionManager, dispatchers = dispatchers),
            tcpClientManager = TcpClientManager(sessionManager, dispatchers = dispatchers),
            networkRepository = DefaultNetworkRepository(monitor),
            settingsRepository = DefaultSettingsRepository(FakePrefs(), FakeDeviceInfo()),
            dispatchers = dispatchers
        )

        repo.connectToDevice(sampleDevice)
        val failed = repo.connectionState.value as ConnectionState.Failed
        assertEquals(ConnectionFailureReason.NETWORK_UNAVAILABLE, failed.reason)
        repo.shutdown()
    }

    @Test
    fun `disconnects active session automatically when Wi-Fi drops`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val dispatchers = TestDispatchers(dispatcher)
        val wifi = NetworkStatus(
            connectivityStatus = ConnectivityStatus.CONNECTED_WIFI,
            isWifiConnected = true,
            isLocalNetworkAvailable = true,
            isValidated = true
        )
        val monitor = FakeNetworkMonitor(wifi)
        val sessionManager = ConnectionSessionManager()
        val repo = DefaultConnectionRepository(
            sessionManager = sessionManager,
            tcpServerManager = TcpServerManager(sessionManager, dispatchers = dispatchers),
            tcpClientManager = TcpClientManager(sessionManager, dispatchers = dispatchers),
            networkRepository = DefaultNetworkRepository(monitor),
            settingsRepository = DefaultSettingsRepository(FakePrefs(), FakeDeviceInfo()),
            dispatchers = dispatchers
        )

        sessionManager.beginSession(
            peerDeviceId = "peer_99",
            initialState = ConnectionState.Connecting("Receiver Phone", "peer_99")
        )
        advanceUntilIdle()
        assertTrue(repo.connectionState.value is ConnectionState.Connecting)

        monitor.state.value = NetworkStatus.Disconnected
        advanceUntilIdle()
        assertTrue(repo.connectionState.value is ConnectionState.Disconnected)
        repo.shutdown()
    }
}

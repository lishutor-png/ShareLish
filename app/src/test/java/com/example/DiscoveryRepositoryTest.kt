package com.example

import com.example.core.common.AppDispatchers
import com.example.core.common.DeviceInfoProvider
import com.example.core.network.ConnectivityStatus
import com.example.core.network.NetworkMonitor
import com.example.core.network.NetworkStatus
import com.example.core.network.nsd.NetworkUnavailableReason
import com.example.core.network.nsd.NsdDiscoveryAdapter
import com.example.core.network.nsd.NsdDiscoveryCallback
import com.example.core.network.nsd.NsdDiscoveryHandle
import com.example.core.network.nsd.NsdDiscoveryManager
import com.example.core.network.nsd.NsdDiscoveryState
import com.example.core.network.nsd.NsdResolveCallback
import com.example.core.network.nsd.RawDiscoveredService
import com.example.core.network.nsd.ResolvedNsdService
import com.example.data.local.PreferencesDataSource
import com.example.data.local.StoredPreferences
import com.example.data.repository.DefaultDiscoveryRepository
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DiscoveryRepositoryTest {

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
        private val flow = MutableStateFlow(StoredPreferences(anonymousDeviceId = "selfdevice01"))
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
        override fun getDefaultDeviceName(): String = "Model Z"
        override fun getAndroidSdkInt(): Int = 36
    }

    private class FakeHandle : NsdDiscoveryHandle

    private class FakeAdapter : NsdDiscoveryAdapter {
        var startCount = 0
        var stopCount = 0
        var multicastHeld = false
        val callbacks = mutableListOf<NsdDiscoveryCallback>()
        val resolves = mutableListOf<Pair<RawDiscoveredService, NsdResolveCallback>>()

        override fun startDiscovery(
            serviceType: String,
            callback: NsdDiscoveryCallback
        ): Result<NsdDiscoveryHandle> {
            startCount++
            callbacks.add(callback)
            return Result.success(FakeHandle())
        }

        override fun stopDiscovery(handle: NsdDiscoveryHandle): Result<Unit> {
            stopCount++
            return Result.success(Unit)
        }

        override fun resolveService(
            service: RawDiscoveredService,
            callback: NsdResolveCallback
        ): Result<Unit> {
            resolves.add(service to callback)
            return Result.success(Unit)
        }

        override fun cancelPendingResolutions() = Unit
        override fun acquireMulticastLock() {
            multicastHeld = true
        }
        override fun releaseMulticastLock() {
            multicastHeld = false
        }
    }

    private val wifiConnected = NetworkStatus(
        connectivityStatus = ConnectivityStatus.CONNECTED_WIFI,
        isWifiConnected = true,
        isLocalNetworkAvailable = true,
        isValidated = true
    )

    @Test
    fun `restarts discovery when Wi-Fi disconnects and reconnects while enabled`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val networkMonitor = FakeNetworkMonitor(wifiConnected)
        val adapter = FakeAdapter()
        val manager = NsdDiscoveryManager(adapter)
        val repository = DefaultDiscoveryRepository(
            nsdDiscoveryManager = manager,
            networkRepository = DefaultNetworkRepository(networkMonitor),
            settingsRepository = DefaultSettingsRepository(FakePrefs(), FakeDeviceInfo()),
            dispatchers = TestDispatchers(dispatcher)
        )

        repository.startDiscovery()
        advanceUntilIdle()
        assertEquals(1, adapter.startCount)
        assertTrue(repository.discoveryState.value is NsdDiscoveryState.Discovering)

        // Add a peer, then disconnect Wi-Fi -> peer list clears and state becomes NetworkUnavailable
        adapter.callbacks.last().onServiceFound(RawDiscoveredService("Peer Alpha", "_sharelish._tcp."))
        adapter.resolves.last().second.onServiceResolved(
            ResolvedNsdService(
                serviceName = "Peer Alpha",
                serviceType = "_sharelish._tcp.",
                hostAddress = "192.168.1.90",
                port = 47000,
                attributes = mapOf("v" to "1", "id" to "alpha1234", "name" to "Peer Alpha")
            )
        )
        assertEquals(1, repository.discoveredDevices.value.size)

        networkMonitor.state.value = NetworkStatus.Disconnected
        advanceUntilIdle()
        assertTrue(repository.discoveryState.value is NsdDiscoveryState.NetworkUnavailable)
        assertTrue(repository.discoveredDevices.value.isEmpty())
        assertFalse(adapter.multicastHeld)

        // Reconnect Wi-Fi -> discovery restarts automatically
        networkMonitor.state.value = wifiConnected
        advanceUntilIdle()
        assertEquals(2, adapter.startCount)
        assertTrue(repository.discoveryState.value is NsdDiscoveryState.Discovering)

        // Stop discovery -> Wi-Fi toggle afterwards must NOT auto-restart
        repository.stopDiscovery()
        advanceUntilIdle()
        assertEquals(NsdDiscoveryState.Inactive, repository.discoveryState.value)

        networkMonitor.state.value = NetworkStatus.Disconnected
        advanceUntilIdle()
        networkMonitor.state.value = wifiConnected
        advanceUntilIdle()
        assertEquals(2, adapter.startCount)

        repository.shutdown()
    }

    @Test
    fun `reports NON_WIFI unavailable state when only mobile data is connected`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val cellular = NetworkStatus(
            connectivityStatus = ConnectivityStatus.CONNECTED_OTHER,
            isWifiConnected = false,
            isLocalNetworkAvailable = false
        )
        val networkMonitor = FakeNetworkMonitor(cellular)
        val adapter = FakeAdapter()
        val manager = NsdDiscoveryManager(adapter)
        val repository = DefaultDiscoveryRepository(
            nsdDiscoveryManager = manager,
            networkRepository = DefaultNetworkRepository(networkMonitor),
            settingsRepository = DefaultSettingsRepository(FakePrefs(), FakeDeviceInfo()),
            dispatchers = TestDispatchers(dispatcher)
        )

        repository.startDiscovery()
        advanceUntilIdle()

        val state = repository.discoveryState.value as NsdDiscoveryState.NetworkUnavailable
        assertEquals(NetworkUnavailableReason.NON_WIFI, state.reason)
        assertEquals(0, adapter.startCount)

        repository.shutdown()
    }
}

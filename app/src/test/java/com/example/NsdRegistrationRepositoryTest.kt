package com.example

import com.example.core.common.AppDispatchers
import com.example.core.common.DeviceInfoProvider
import com.example.core.network.ConnectivityStatus
import com.example.core.network.NetworkMonitor
import com.example.core.network.NetworkStatus
import com.example.core.network.nsd.LocalPortAllocator
import com.example.core.network.nsd.NetworkUnavailableReason
import com.example.core.network.nsd.NsdPlatformAdapter
import com.example.core.network.nsd.NsdRegistrationCallback
import com.example.core.network.nsd.NsdRegistrationHandle
import com.example.core.network.nsd.NsdRegistrationState
import com.example.core.network.nsd.NsdServiceConfiguration
import com.example.core.network.nsd.NsdServiceManager
import com.example.data.local.PreferencesDataSource
import com.example.data.local.StoredPreferences
import com.example.data.repository.DefaultNetworkRepository
import com.example.data.repository.DefaultNsdRegistrationRepository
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
class NsdRegistrationRepositoryTest {

    private class TestDispatchers(
        dispatcher: CoroutineDispatcher
    ) : AppDispatchers {
        override val io: CoroutineDispatcher = dispatcher
        override val default: CoroutineDispatcher = dispatcher
        override val main: CoroutineDispatcher = dispatcher
    }

    private class FakeNetworkMonitor(initial: NetworkStatus) : NetworkMonitor {
        val state = MutableStateFlow(initial)
        override fun observeNetworkStatus(): Flow<NetworkStatus> = state
        override fun getCurrentNetworkStatus(): NetworkStatus = state.value
    }

    private class FakePrefsDataSource : PreferencesDataSource {
        val state = MutableStateFlow(StoredPreferences(customDeviceName = "Lab Phone"))
        override val preferencesFlow: Flow<StoredPreferences> = state
        override suspend fun setCustomDeviceName(name: String) {
            state.update { it.copy(customDeviceName = name) }
        }
        override suspend fun clearCustomDeviceName() {
            state.update { it.copy(customDeviceName = null) }
        }
        override suspend fun setThemeModeKey(key: String) {
            state.update { it.copy(themeModeKey = key) }
        }
        override suspend fun setStorageFolderKey(key: String) {
            state.update { it.copy(storageFolderKey = key) }
        }
        override suspend fun setAnonymousDeviceId(id: String) {
            state.update { it.copy(anonymousDeviceId = id) }
        }
    }

    private class FakeDeviceInfo : DeviceInfoProvider {
        override fun getDefaultDeviceName(): String = "Model X"
        override fun getAndroidSdkInt(): Int = 36
    }

    private class FakeHandle : NsdRegistrationHandle

    private class FakePlatformAdapter : NsdPlatformAdapter {
        var registerCount = 0
        var unregisterCount = 0
        var multicastHeld = false
        val callbacks = mutableListOf<NsdRegistrationCallback>()
        val configs = mutableListOf<NsdServiceConfiguration>()

        override fun registerService(
            config: NsdServiceConfiguration,
            callback: NsdRegistrationCallback
        ): Result<NsdRegistrationHandle> {
            registerCount++
            configs.add(config)
            callbacks.add(callback)
            return Result.success(FakeHandle())
        }

        override fun unregisterService(handle: NsdRegistrationHandle): Result<Unit> {
            unregisterCount++
            return Result.success(Unit)
        }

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
    fun `waits when started offline and automatically registers when Wi-Fi connects`() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val networkMonitor = FakeNetworkMonitor(NetworkStatus.Disconnected)
        val adapter = FakePlatformAdapter()
        val manager = NsdServiceManager(adapter, object : LocalPortAllocator {
            override fun allocateEphemeralPort(): Result<Int> = Result.success(51000)
        })
        val repository = DefaultNsdRegistrationRepository(
            nsdServiceManager = manager,
            networkRepository = DefaultNetworkRepository(networkMonitor),
            settingsRepository = DefaultSettingsRepository(FakePrefsDataSource(), FakeDeviceInfo()),
            dispatchers = TestDispatchers(testDispatcher)
        )

        repository.startAdvertising()
        advanceUntilIdle()

        assertTrue(repository.isReceiveModeEnabled.value)
        val unavailable = repository.registrationState.value as NsdRegistrationState.NetworkUnavailable
        assertEquals(NetworkUnavailableReason.DISCONNECTED, unavailable.reason)
        assertTrue(unavailable.pendingRestart)
        assertEquals(0, adapter.registerCount)

        networkMonitor.state.value = wifiConnected
        advanceUntilIdle()

        assertEquals(1, adapter.registerCount)
        assertEquals(51000, adapter.configs.last().port)
        assertTrue(adapter.configs.last().anonymousDeviceId.isNotBlank())

        adapter.callbacks.last().onServiceRegistered("Lab Phone")
        assertTrue(repository.registrationState.value is NsdRegistrationState.Registered)

        repository.shutdown()
    }

    @Test
    fun `unregisters on Wi-Fi drop and recovers on reconnect only while Receive Mode enabled`() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val networkMonitor = FakeNetworkMonitor(wifiConnected)
        val adapter = FakePlatformAdapter()
        val manager = NsdServiceManager(adapter, object : LocalPortAllocator {
            override fun allocateEphemeralPort(): Result<Int> = Result.success(52000)
        })
        val repository = DefaultNsdRegistrationRepository(
            nsdServiceManager = manager,
            networkRepository = DefaultNetworkRepository(networkMonitor),
            settingsRepository = DefaultSettingsRepository(FakePrefsDataSource(), FakeDeviceInfo()),
            dispatchers = TestDispatchers(testDispatcher)
        )

        repository.startAdvertising()
        advanceUntilIdle()
        adapter.callbacks.last().onServiceRegistered("Lab Phone")
        assertEquals(1, adapter.registerCount)

        // Wi-Fi drops while active -> safely unregister and mark pending restart.
        networkMonitor.state.value = NetworkStatus.Disconnected
        advanceUntilIdle()
        assertEquals(1, adapter.unregisterCount)
        assertFalse(adapter.multicastHeld)
        assertTrue(repository.registrationState.value is NsdRegistrationState.NetworkUnavailable)

        // User disables Receive Mode while offline -> must NOT auto-restart when Wi-Fi returns.
        repository.stopAdvertising()
        advanceUntilIdle()
        assertFalse(repository.isReceiveModeEnabled.value)
        assertEquals(NsdRegistrationState.Inactive, repository.registrationState.value)

        networkMonitor.state.value = wifiConnected
        advanceUntilIdle()
        assertEquals(1, adapter.registerCount)

        repository.shutdown()
    }

    @Test
    fun `reports NON_WIFI reason when only cellular network is active`() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val cellular = NetworkStatus(
            connectivityStatus = ConnectivityStatus.CONNECTED_OTHER,
            isWifiConnected = false,
            isLocalNetworkAvailable = false,
            isValidated = true
        )
        val networkMonitor = FakeNetworkMonitor(cellular)
        val adapter = FakePlatformAdapter()
        val manager = NsdServiceManager(adapter, object : LocalPortAllocator {
            override fun allocateEphemeralPort(): Result<Int> = Result.success(53000)
        })
        val repository = DefaultNsdRegistrationRepository(
            nsdServiceManager = manager,
            networkRepository = DefaultNetworkRepository(networkMonitor),
            settingsRepository = DefaultSettingsRepository(FakePrefsDataSource(), FakeDeviceInfo()),
            dispatchers = TestDispatchers(testDispatcher)
        )

        repository.startAdvertising()
        advanceUntilIdle()

        val state = repository.registrationState.value as NsdRegistrationState.NetworkUnavailable
        assertEquals(NetworkUnavailableReason.NON_WIFI, state.reason)
        assertEquals(0, adapter.registerCount)

        repository.shutdown()
    }
}

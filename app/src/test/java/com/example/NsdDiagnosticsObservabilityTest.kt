package com.example

import android.net.nsd.NsdManager
import com.example.core.common.AppDispatchers
import com.example.core.common.AppResult
import com.example.core.diagnostics.ShareLishDiagnostics
import com.example.core.network.ConnectivityStatus
import com.example.core.network.NetworkStatus
import com.example.core.network.nsd.LocalPortAllocator
import com.example.core.network.nsd.NsdDiscoveryAdapter
import com.example.core.network.nsd.NsdDiscoveryCallback
import com.example.core.network.nsd.NsdDiscoveryHandle
import com.example.core.network.nsd.NsdDiscoveryManager
import com.example.core.network.nsd.NsdPlatformAdapter
import com.example.core.network.nsd.NsdRegistrationCallback
import com.example.core.network.nsd.NsdRegistrationHandle
import com.example.core.network.nsd.NsdResolveCallback
import com.example.core.network.nsd.NsdServiceConfiguration
import com.example.core.network.nsd.NsdServiceManager
import com.example.core.network.nsd.RawDiscoveredService
import com.example.core.network.nsd.ResolvedNsdService
import com.example.data.repository.DefaultDiscoveryRepository
import com.example.data.repository.DefaultNsdRegistrationRepository
import com.example.domain.model.AppSettings
import com.example.domain.model.DeviceIdentity
import com.example.domain.model.StorageFolderOption
import com.example.domain.model.ThemeMode
import com.example.domain.repository.NetworkRepository
import com.example.domain.repository.SettingsRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Verifies that all NSD discovery and registration lifecycle events are recorded into
 * ShareLishDiagnostics, exported cleanly in the debug diagnostic report, and never leak
 * sensitive data such as raw IP addresses or port numbers.
 */
class NsdDiagnosticsObservabilityTest {

    private val testDispatchers = object : AppDispatchers {
        override val io: CoroutineDispatcher = Dispatchers.Unconfined
        override val default: CoroutineDispatcher = Dispatchers.Unconfined
        override val main: CoroutineDispatcher = Dispatchers.Unconfined
    }

    @Before
    fun setUp() {
        ShareLishDiagnostics.clear()
    }

    @After
    fun tearDown() {
        ShareLishDiagnostics.clear()
    }

    @Test
    fun `discovery lifecycle events appear in exported report without leaking IP or port`() = runTest {
        assertTrue("ShareLishDiagnostics must be enabled in Debug unit tests", ShareLishDiagnostics.isEnabled)

        val adapter = FakeDiscoveryAdapter()
        val discoveryManager = NsdDiscoveryManager(adapter = adapter)
        val networkRepo = FakeNetworkRepository(
            NetworkStatus(
                connectivityStatus = ConnectivityStatus.CONNECTED_WIFI,
                isWifiConnected = true,
                isLocalNetworkAvailable = true,
                isValidated = true,
                interfaceKind = "wifi"
            )
        )
        val repo = DefaultDiscoveryRepository(
            nsdDiscoveryManager = discoveryManager,
            networkRepository = networkRepo,
            settingsRepository = FakeSettingsRepository("self_dev_01", "Poco M4 Pro"),
            dispatchers = testDispatchers
        )

        repo.startDiscovery()
        val cb = requireNotNull(adapter.lastDiscoveryCallback)
        cb.onDiscoveryStarted(NsdServiceConfiguration.SERVICE_TYPE)

        val rawPeer = RawDiscoveredService("Oppo A58", NsdServiceConfiguration.SERVICE_TYPE)
        cb.onServiceFound(rawPeer)

        val resolveCb = requireNotNull(adapter.lastResolveCallback)
        resolveCb.onServiceResolved(
            ResolvedNsdService(
                serviceName = "Oppo A58",
                serviceType = NsdServiceConfiguration.SERVICE_TYPE,
                hostAddress = "192.168.1.44",
                port = 45000,
                attributes = mapOf(
                    NsdServiceConfiguration.TXT_KEY_VERSION to NsdServiceConfiguration.PROTOCOL_VERSION,
                    NsdServiceConfiguration.TXT_KEY_DEVICE_ID to "peer_oppo_01",
                    NsdServiceConfiguration.TXT_KEY_DEVICE_NAME to "Oppo A58"
                )
            )
        )

        cb.onServiceLost(rawPeer)
        repo.stopDiscovery()
        cb.onDiscoveryStopped(NsdServiceConfiguration.SERVICE_TYPE)
        repo.shutdown()

        val report = ShareLishDiagnostics.exportReport(
            appVersion = "1.0.0-debug",
            sdkInt = 35,
            deviceLabel = "Xiaomi Poco M4 Pro"
        )
        val codes = ShareLishDiagnostics.snapshot().map { it.code }.toSet()

        assertTrue(report.contains("debug_enabled=true"))
        assertTrue(report.contains("android_api=35"))
        assertTrue(report.contains("iface=wifi"))
        assertTrue(report.contains("api="))
        assertTrue("entry_count must be > 0", ShareLishDiagnostics.eventCount.value > 0)
        assertFalse(report.contains("entry_count=0"))

        assertTrue(codes.contains("DISCOVERY_START_REQUESTED"))
        assertTrue(codes.contains("DISCOVERY_STARTED"))
        assertTrue(codes.contains("SERVICE_FOUND"))
        assertTrue(codes.contains("RESOLVE_STARTED"))
        assertTrue(codes.contains("RESOLVE_SUCCEEDED"))
        assertTrue(codes.contains("SERVICE_LOST"))
        assertTrue(codes.contains("DISCOVERY_STOPPED"))

        // Privacy checks: never expose raw IP or port in diagnostics.
        assertFalse(report.contains("192.168.1.44"))
        assertFalse(report.contains("45000"))
    }

    @Test
    fun `network unavailable discovery and registration record failures instead of empty log`() = runTest {
        val networkRepo = FakeNetworkRepository(
            NetworkStatus(
                connectivityStatus = ConnectivityStatus.CONNECTED_OTHER,
                isWifiConnected = false,
                isLocalNetworkAvailable = false,
                isValidated = true,
                interfaceKind = "cellular"
            )
        )
        val settingsRepo = FakeSettingsRepository("self_dev_02", "Oppo A58")

        val discoveryRepo = DefaultDiscoveryRepository(
            nsdDiscoveryManager = NsdDiscoveryManager(adapter = FakeDiscoveryAdapter()),
            networkRepository = networkRepo,
            settingsRepository = settingsRepo,
            dispatchers = testDispatchers
        )
        val regRepo = DefaultNsdRegistrationRepository(
            nsdServiceManager = NsdServiceManager(
                platformAdapter = FakePlatformAdapter(),
                portAllocator = object : LocalPortAllocator {
                    override fun allocateEphemeralPort(): Result<Int> = Result.success(41234)
                }
            ),
            networkRepository = networkRepo,
            settingsRepository = settingsRepo,
            dispatchers = testDispatchers
        )

        discoveryRepo.startDiscovery()
        regRepo.startAdvertising()

        discoveryRepo.shutdown()
        regRepo.shutdown()

        val report = ShareLishDiagnostics.exportReport(
            appVersion = "1.0.0-debug",
            sdkInt = 34,
            deviceLabel = "Oppo A58"
        )
        val codes = ShareLishDiagnostics.snapshot().map { it.code }.toSet()

        assertTrue(codes.contains("DISCOVERY_START_REQUESTED"))
        assertTrue(codes.contains("DISCOVERY_START_FAILED"))
        assertTrue(codes.contains("REGISTER_STARTED"))
        assertTrue(codes.contains("REGISTER_FAILED"))
        assertTrue(report.contains("NETWORK_UNAVAILABLE"))
        assertTrue(report.contains("iface=cellular"))
    }

    @Test
    fun `discovery failures and resolve timeout record error codes and reasons`() = runTest {
        var timeoutAction: (() -> Unit)? = null
        val adapter = FakeDiscoveryAdapter()
        val manager = NsdDiscoveryManager(
            adapter = adapter,
            resolveTimeoutMs = 5_000L,
            resolveTimeoutScheduler = { _, action ->
                timeoutAction = action
                ({})
            }
        )

        // 1) Resolve failure + timeout
        manager.startDiscovery("self_dev_03")
        val cb1 = requireNotNull(adapter.lastDiscoveryCallback)
        cb1.onDiscoveryStarted(NsdServiceConfiguration.SERVICE_TYPE)
        cb1.onServiceFound(RawDiscoveredService("Peer-Fail", NsdServiceConfiguration.SERVICE_TYPE))
        requireNotNull(adapter.lastResolveCallback).onResolveFailed("Peer-Fail", NsdManager.FAILURE_INTERNAL_ERROR)

        cb1.onServiceFound(RawDiscoveredService("Peer-Timeout", NsdServiceConfiguration.SERVICE_TYPE))
        requireNotNull(timeoutAction).invoke()

        // 2) Start discovery failure
        manager.restartDiscovery("self_dev_03")
        requireNotNull(adapter.lastDiscoveryCallback).onStartDiscoveryFailed(NsdManager.FAILURE_INTERNAL_ERROR)

        val report = ShareLishDiagnostics.exportReport(appVersion = "1.0.0-debug", sdkInt = 36, deviceLabel = "Test")
        val codes = ShareLishDiagnostics.snapshot().map { it.code }.toSet()

        assertTrue(codes.contains("RESOLVE_STARTED"))
        assertTrue(codes.contains("RESOLVE_FAILED"))
        assertTrue(codes.contains("RESOLVE_TIMEOUT"))
        assertTrue(codes.contains("DISCOVERY_START_FAILED"))
        assertTrue(report.contains("error_code=${NsdManager.FAILURE_INTERNAL_ERROR}"))
        assertTrue(report.contains("INTERNAL_ERROR"))
    }

    @Test
    fun `registration start success and failure events appear in exported report`() = runTest {
        val platformAdapter = FakePlatformAdapter()
        val manager = NsdServiceManager(
            platformAdapter = platformAdapter,
            portAllocator = object : LocalPortAllocator {
                override fun allocateEphemeralPort(): Result<Int> = Result.success(42345)
            }
        )

        manager.startRegistration("Poco M4 Pro", "self_dev_04", explicitPort = 42345)
        requireNotNull(platformAdapter.lastCallback).onServiceRegistered("Poco M4 Pro")

        manager.stopRegistration()

        manager.startRegistration("Poco M4 Pro", "self_dev_04", explicitPort = 42346)
        requireNotNull(platformAdapter.lastCallback).onRegistrationFailed(NsdManager.FAILURE_MAX_LIMIT)

        // Invalid port failure also records REGISTER_FAILED without leaking raw port.
        manager.startRegistration("Poco M4 Pro", "self_dev_04", explicitPort = 0)

        val report = ShareLishDiagnostics.exportReport(appVersion = "1.0.0-debug", sdkInt = 33, deviceLabel = "Poco M4 Pro")
        val codes = ShareLishDiagnostics.snapshot().map { it.code }.toSet()

        assertTrue(codes.contains("REGISTER_STARTED"))
        assertTrue(codes.contains("REGISTER_SUCCEEDED"))
        assertTrue(codes.contains("REGISTER_FAILED"))
        assertTrue(report.contains("error_code=${NsdManager.FAILURE_MAX_LIMIT}"))
        assertTrue(report.contains("MAX_LIMIT_REACHED"))
        assertTrue(report.contains("INVALID_PORT"))
        assertFalse(report.contains("42345"))
        assertFalse(report.contains("42346"))
    }

    @Test
    fun `unsupported serviceType rejection logs normalized type safely without IP or port`() = runTest {
        val adapter = FakeDiscoveryAdapter()
        val manager = NsdDiscoveryManager(adapter = adapter)

        manager.startDiscovery("self_dev_05")
        val cb = requireNotNull(adapter.lastDiscoveryCallback)
        cb.onDiscoveryStarted(NsdServiceConfiguration.SERVICE_TYPE)

        // 1) Unsupported serviceType rejected with safe diagnostic detail (no IP/port).
        cb.onServiceFound(RawDiscoveredService("Other-Service", NsdServiceConfiguration.SERVICE_TYPE))
        requireNotNull(adapter.lastResolveCallback).onServiceResolved(
            ResolvedNsdService(
                serviceName = "Other-Service",
                serviceType = "._http._tcp",
                hostAddress = "10.0.0.99",
                port = 49999,
                attributes = mapOf(
                    NsdServiceConfiguration.TXT_KEY_VERSION to NsdServiceConfiguration.PROTOCOL_VERSION,
                    NsdServiceConfiguration.TXT_KEY_DEVICE_ID to "other_peer_01",
                    NsdServiceConfiguration.TXT_KEY_DEVICE_NAME to "Other"
                )
            )
        )

        // 2) Legacy API 26-33 leading-dot ShareLish serviceType accepted cleanly.
        cb.onServiceFound(RawDiscoveredService("Poco M4 Pro", NsdServiceConfiguration.SERVICE_TYPE))
        requireNotNull(adapter.lastResolveCallback).onServiceResolved(
            ResolvedNsdService(
                serviceName = "Poco M4 Pro",
                serviceType = "._sharelish._tcp",
                hostAddress = "10.0.0.42",
                port = 48888,
                attributes = mapOf(
                    NsdServiceConfiguration.TXT_KEY_VERSION to NsdServiceConfiguration.PROTOCOL_VERSION,
                    NsdServiceConfiguration.TXT_KEY_DEVICE_ID to "peer_poco_m4",
                    NsdServiceConfiguration.TXT_KEY_DEVICE_NAME to "Poco M4 Pro"
                )
            )
        )

        val report = ShareLishDiagnostics.exportReport(
            appVersion = "1.0.0-debug",
            sdkInt = 33,
            deviceLabel = "Xiaomi Poco M4 Pro"
        )
        val codes = ShareLishDiagnostics.snapshot().map { it.code }.toSet()

        assertTrue(codes.contains("RESOLVE_FAILED"))
        assertTrue(codes.contains("RESOLVE_SUCCEEDED"))
        assertTrue(report.contains("UNSUPPORTED_SERVICE_TYPE"))
        assertTrue(report.contains("raw_type=._http._tcp"))
        assertTrue(report.contains("normalized_type=_http._tcp."))
        assertTrue(report.contains("active_peers=1"))
        assertFalse(report.contains("10.0.0.99"))
        assertFalse(report.contains("49999"))
        assertFalse(report.contains("10.0.0.42"))
        assertFalse(report.contains("48888"))
    }

    private class FakeDiscoveryHandle : NsdDiscoveryHandle

    private class FakeDiscoveryAdapter : NsdDiscoveryAdapter {
        var lastDiscoveryCallback: NsdDiscoveryCallback? = null
        var lastResolveCallback: NsdResolveCallback? = null

        override fun startDiscovery(
            serviceType: String,
            callback: NsdDiscoveryCallback
        ): Result<NsdDiscoveryHandle> {
            lastDiscoveryCallback = callback
            return Result.success(FakeDiscoveryHandle())
        }

        override fun stopDiscovery(handle: NsdDiscoveryHandle): Result<Unit> = Result.success(Unit)

        override fun resolveService(
            service: RawDiscoveredService,
            callback: NsdResolveCallback
        ): Result<Unit> {
            lastResolveCallback = callback
            return Result.success(Unit)
        }

        override fun cancelPendingResolutions() = Unit
        override fun acquireMulticastLock() = Unit
        override fun releaseMulticastLock() = Unit
    }

    private class FakeRegistrationHandle : NsdRegistrationHandle

    private class FakePlatformAdapter : NsdPlatformAdapter {
        var lastCallback: NsdRegistrationCallback? = null

        override fun registerService(
            config: NsdServiceConfiguration,
            callback: NsdRegistrationCallback
        ): Result<NsdRegistrationHandle> {
            lastCallback = callback
            return Result.success(FakeRegistrationHandle())
        }

        override fun unregisterService(handle: NsdRegistrationHandle): Result<Unit> = Result.success(Unit)
        override fun acquireMulticastLock() = Unit
        override fun releaseMulticastLock() = Unit
    }

    private class FakeNetworkRepository(initialStatus: NetworkStatus) : NetworkRepository {
        private val statusFlow = MutableStateFlow(initialStatus)
        override val networkStatus: Flow<NetworkStatus> = statusFlow.asStateFlow()
        override fun getCurrentStatus(): NetworkStatus = statusFlow.value
    }

    private class FakeSettingsRepository(
        private val deviceId: String,
        displayName: String
    ) : SettingsRepository {
        private val settingsFlow = MutableStateFlow(
            AppSettings(
                deviceIdentity = DeviceIdentity(
                    displayName = displayName,
                    defaultModelName = displayName,
                    isCustomName = false
                ),
                themeMode = ThemeMode.SYSTEM,
                storageFolder = StorageFolderOption.DOWNLOADS
            )
        )
        override val settings: Flow<AppSettings> = settingsFlow.asStateFlow()
        override suspend fun updateDeviceName(name: String): AppResult<Unit> = AppResult.Success(Unit)
        override suspend fun resetDeviceName(): AppResult<Unit> = AppResult.Success(Unit)
        override suspend fun updateThemeMode(themeMode: ThemeMode): AppResult<Unit> = AppResult.Success(Unit)
        override suspend fun updateStorageFolder(folderOption: StorageFolderOption): AppResult<Unit> = AppResult.Success(Unit)
        override suspend fun getOrCreateAnonymousDeviceId(): String = deviceId
    }
}

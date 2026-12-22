package com.example

import android.net.nsd.NsdManager
import com.example.core.network.nsd.LocalPortAllocator
import com.example.core.network.nsd.NsdFailureReason
import com.example.core.network.nsd.NsdPlatformAdapter
import com.example.core.network.nsd.NsdRegistrationCallback
import com.example.core.network.nsd.NsdRegistrationHandle
import com.example.core.network.nsd.NsdRegistrationState
import com.example.core.network.nsd.NsdServiceConfiguration
import com.example.core.network.nsd.NsdServiceManager
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NsdServiceManagerTest {

    private class FakeHandle(val id: Int) : NsdRegistrationHandle

    private class FakeNsdPlatformAdapter : NsdPlatformAdapter {
        var registerCallCount = 0
        var unregisterCallCount = 0
        var multicastAcquireCount = 0
        var multicastReleaseCount = 0
        var isMulticastHeld = false
        var failRegisterWith: Throwable? = null
        val callbacks = mutableListOf<NsdRegistrationCallback>()
        val registeredConfigs = mutableListOf<NsdServiceConfiguration>()
        val unregisteredHandleIds = mutableListOf<Int>()

        override fun registerService(
            config: NsdServiceConfiguration,
            callback: NsdRegistrationCallback
        ): Result<NsdRegistrationHandle> {
            registerCallCount++
            failRegisterWith?.let { return Result.failure(it) }
            registeredConfigs.add(config)
            callbacks.add(callback)
            return Result.success(FakeHandle(registerCallCount))
        }

        override fun unregisterService(handle: NsdRegistrationHandle): Result<Unit> {
            unregisterCallCount++
            if (handle is FakeHandle) {
                unregisteredHandleIds.add(handle.id)
            }
            return Result.success(Unit)
        }

        override fun acquireMulticastLock() {
            multicastAcquireCount++
            isMulticastHeld = true
        }

        override fun releaseMulticastLock() {
            multicastReleaseCount++
            isMulticastHeld = false
        }
    }

    private class FakePortAllocator(
        private val result: Result<Int> = Result.success(41234)
    ) : LocalPortAllocator {
        override fun allocateEphemeralPort(): Result<Int> = result
    }

    @Test
    fun `transitions from Inactive to Preparing to Registered`() = runTest {
        val adapter = FakeNsdPlatformAdapter()
        val manager = NsdServiceManager(adapter, FakePortAllocator(Result.success(49152)))

        assertEquals(NsdRegistrationState.Inactive, manager.state.value)

        manager.startRegistration("HP Kerja", "anon1234")
        val preparing = manager.state.value as NsdRegistrationState.Preparing
        assertEquals("HP Kerja", preparing.requestedServiceName)
        assertEquals(49152, preparing.port)
        assertTrue(adapter.isMulticastHeld)

        adapter.callbacks.last().onServiceRegistered("HP Kerja")
        val registered = manager.state.value as NsdRegistrationState.Registered
        assertEquals("HP Kerja", registered.registeredServiceName)
        assertEquals("_sharelish._tcp.", registered.serviceType)
        assertEquals(49152, registered.port)
        assertEquals("1", registered.protocolVersion)
        assertEquals("anon1234", registered.anonymousDeviceId)
        assertFalse(registered.wasNameRenamed)
    }

    @Test
    fun `prevents duplicate registration when already preparing or registered`() = runTest {
        val adapter = FakeNsdPlatformAdapter()
        val manager = NsdServiceManager(adapter, FakePortAllocator())

        manager.startRegistration("Pixel 8", "id001")
        manager.startRegistration("Pixel 8", "id001")
        assertEquals(1, adapter.registerCallCount)

        adapter.callbacks.last().onServiceRegistered("Pixel 8")
        manager.startRegistration("Pixel 8", "id001")
        assertEquals(1, adapter.registerCallCount)
    }

    @Test
    fun `detects and surfaces service name conflict when Android renames service`() = runTest {
        val adapter = FakeNsdPlatformAdapter()
        val manager = NsdServiceManager(adapter, FakePortAllocator())

        manager.startRegistration("Galaxy Tab", "id002")
        adapter.callbacks.last().onServiceRegistered("Galaxy Tab (2)")

        val state = manager.state.value as NsdRegistrationState.Registered
        assertEquals("Galaxy Tab", state.requestedServiceName)
        assertEquals("Galaxy Tab (2)", state.registeredServiceName)
        assertTrue(state.wasNameRenamed)
    }

    @Test
    fun `handles registration failure and releases multicast lock`() = runTest {
        val adapter = FakeNsdPlatformAdapter()
        val manager = NsdServiceManager(adapter, FakePortAllocator())

        manager.startRegistration("ShareLish A", "id003")
        adapter.callbacks.last().onRegistrationFailed(NsdManager.FAILURE_MAX_LIMIT)

        val failed = manager.state.value as NsdRegistrationState.Failed
        assertEquals(NsdManager.FAILURE_MAX_LIMIT, failed.errorCode)
        assertEquals(NsdFailureReason.MAX_LIMIT_REACHED, failed.reason)
        assertFalse(adapter.isMulticastHeld)
    }

    @Test
    fun `handles dynamic port allocation failure cleanly without calling platform register`() = runTest {
        val adapter = FakeNsdPlatformAdapter()
        val manager = NsdServiceManager(
            platformAdapter = adapter,
            portAllocator = FakePortAllocator(Result.failure(IllegalStateException("no port")))
        )

        manager.startRegistration("ShareLish B", "id004")

        val failed = manager.state.value as NsdRegistrationState.Failed
        assertEquals(NsdFailureReason.PORT_ALLOCATION_FAILED, failed.reason)
        assertEquals(0, adapter.registerCallCount)
        assertFalse(adapter.isMulticastHeld)
    }

    @Test
    fun `unregister releases handle and multicast lock and drops late registration callback`() = runTest {
        val adapter = FakeNsdPlatformAdapter()
        val manager = NsdServiceManager(adapter, FakePortAllocator())

        manager.startRegistration("HP Studio", "id005")
        val staleCallback = adapter.callbacks.last()

        manager.stopRegistration()
        assertEquals(NsdRegistrationState.Inactive, manager.state.value)
        assertEquals(1, adapter.unregisterCallCount)
        assertFalse(adapter.isMulticastHeld)

        // Simulate overdue callback arriving after user disabled Receive Mode.
        staleCallback.onServiceRegistered("HP Studio")
        assertEquals(NsdRegistrationState.Inactive, manager.state.value)

        // Overdue failure callback must also be ignored.
        staleCallback.onRegistrationFailed(NsdManager.FAILURE_INTERNAL_ERROR)
        assertEquals(NsdRegistrationState.Inactive, manager.state.value)
    }

    @Test
    fun `dispose cleans up active registration safely`() = runTest {
        val adapter = FakeNsdPlatformAdapter()
        val manager = NsdServiceManager(adapter, FakePortAllocator())

        manager.startRegistration("Device Cleanup", "id006")
        adapter.callbacks.last().onServiceRegistered("Device Cleanup")

        manager.dispose()
        assertEquals(NsdRegistrationState.Inactive, manager.state.value)
        assertEquals(1, adapter.unregisterCallCount)
        assertFalse(adapter.isMulticastHeld)
    }
}

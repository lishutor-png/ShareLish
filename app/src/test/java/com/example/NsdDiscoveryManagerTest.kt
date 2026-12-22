package com.example

import android.net.nsd.NsdManager
import com.example.core.network.nsd.NsdDiscoveryAdapter
import com.example.core.network.nsd.NsdDiscoveryCallback
import com.example.core.network.nsd.NsdDiscoveryHandle
import com.example.core.network.nsd.NsdDiscoveryManager
import com.example.core.network.nsd.NsdDiscoveryState
import com.example.core.network.nsd.NsdResolveCallback
import com.example.core.network.nsd.RawDiscoveredService
import com.example.core.network.nsd.ResolvedNsdService
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NsdDiscoveryManagerTest {

    private class FakeHandle(val id: Int) : NsdDiscoveryHandle

    private class FakeDiscoveryAdapter : NsdDiscoveryAdapter {
        var startCount = 0
        var stopCount = 0
        var cancelPendingCount = 0
        var multicastHeld = false
        val discoveryCallbacks = mutableListOf<NsdDiscoveryCallback>()
        val resolveRequests = mutableListOf<Pair<RawDiscoveredService, NsdResolveCallback>>()

        override fun startDiscovery(
            serviceType: String,
            callback: NsdDiscoveryCallback
        ): Result<NsdDiscoveryHandle> {
            startCount++
            discoveryCallbacks.add(callback)
            return Result.success(FakeHandle(startCount))
        }

        override fun stopDiscovery(handle: NsdDiscoveryHandle): Result<Unit> {
            stopCount++
            return Result.success(Unit)
        }

        override fun resolveService(
            service: RawDiscoveredService,
            callback: NsdResolveCallback
        ): Result<Unit> {
            resolveRequests.add(service to callback)
            return Result.success(Unit)
        }

        override fun cancelPendingResolutions() {
            cancelPendingCount++
        }

        override fun acquireMulticastLock() {
            multicastHeld = true
        }

        override fun releaseMulticastLock() {
            multicastHeld = false
        }
    }

    private fun resolvedPeer(
        serviceName: String,
        deviceId: String,
        displayName: String = serviceName,
        host: String = "192.168.1.50",
        port: Int = 46000,
        version: String = "1",
        serviceType: String = "_sharelish._tcp."
    ) = ResolvedNsdService(
        serviceName = serviceName,
        serviceType = serviceType,
        hostAddress = host,
        port = port,
        attributes = mapOf("v" to version, "id" to deviceId, "name" to displayName)
    )

    @Test
    fun `handles service found, resolve success, and service lost`() = runTest {
        val adapter = FakeDiscoveryAdapter()
        val manager = NsdDiscoveryManager(adapter, clock = { 1000L })

        manager.startDiscovery(ownDeviceId = "self123456")
        assertTrue(adapter.multicastHeld)
        val callback = adapter.discoveryCallbacks.last()
        callback.onDiscoveryStarted("_sharelish._tcp.")

        callback.onServiceFound(RawDiscoveredService("HP Budi", "_sharelish._tcp."))
        assertEquals(1, adapter.resolveRequests.size)

        adapter.resolveRequests.last().second.onServiceResolved(
            resolvedPeer(serviceName = "HP Budi", deviceId = "peerA001", displayName = "HP Budi")
        )

        assertEquals(1, manager.devices.value.size)
        assertEquals("peerA001", manager.devices.value.first().deviceId)
        assertEquals("HP Budi", manager.devices.value.first().displayName)

        callback.onServiceLost(RawDiscoveredService("HP Budi", "_sharelish._tcp."))
        assertTrue(manager.devices.value.isEmpty())
    }

    @Test
    fun `deduplicates service by deviceId even when service name changes`() = runTest {
        val adapter = FakeDiscoveryAdapter()
        val manager = NsdDiscoveryManager(adapter)

        manager.startDiscovery(ownDeviceId = "self123456")
        val callback = adapter.discoveryCallbacks.last()

        callback.onServiceFound(RawDiscoveredService("Tablet Lab", "_sharelish._tcp."))
        adapter.resolveRequests.last().second.onServiceResolved(
            resolvedPeer(serviceName = "Tablet Lab", deviceId = "same_dev_01", displayName = "Tablet Lab")
        )

        // Same peer re-advertises with mDNS conflict suffix "(2)"
        callback.onServiceFound(RawDiscoveredService("Tablet Lab (2)", "_sharelish._tcp."))
        adapter.resolveRequests.last().second.onServiceResolved(
            resolvedPeer(serviceName = "Tablet Lab (2)", deviceId = "same_dev_01", displayName = "Tablet Lab Baru")
        )

        assertEquals(1, manager.devices.value.size)
        assertEquals("Tablet Lab Baru", manager.devices.value.first().displayName)
        assertEquals("Tablet Lab (2)", manager.devices.value.first().serviceName)

        // Losing old name must NOT delete the updated device entry
        callback.onServiceLost(RawDiscoveredService("Tablet Lab", "_sharelish._tcp."))
        assertEquals(1, manager.devices.value.size)

        // Losing current name removes the device cleanly
        callback.onServiceLost(RawDiscoveredService("Tablet Lab (2)", "_sharelish._tcp."))
        assertTrue(manager.devices.value.isEmpty())
    }

    @Test
    fun `serializes concurrent resolve requests and continues after resolve failure`() = runTest {
        val adapter = FakeDiscoveryAdapter()
        val manager = NsdDiscoveryManager(adapter)

        manager.startDiscovery(ownDeviceId = "self123456")
        val callback = adapter.discoveryCallbacks.last()

        callback.onServiceFound(RawDiscoveredService("Peer One", "_sharelish._tcp."))
        callback.onServiceFound(RawDiscoveredService("Peer Two", "_sharelish._tcp."))

        // Only the first service should be resolving initially
        assertEquals(1, adapter.resolveRequests.size)

        // Fail the first resolve -> queue must advance to second peer
        adapter.resolveRequests[0].second.onResolveFailed("Peer One", NsdManager.FAILURE_INTERNAL_ERROR)
        assertEquals(2, adapter.resolveRequests.size)

        adapter.resolveRequests[1].second.onServiceResolved(
            resolvedPeer(serviceName = "Peer Two", deviceId = "peerB002")
        )
        assertEquals(1, manager.devices.value.size)
        assertEquals("peerB002", manager.devices.value.first().deviceId)
        assertTrue(manager.state.value is NsdDiscoveryState.Discovering)
    }

    @Test
    fun `ignores invalid service types, incompatible versions, and self advertisement`() = runTest {
        val adapter = FakeDiscoveryAdapter()
        val manager = NsdDiscoveryManager(adapter)

        manager.startDiscovery(ownDeviceId = "self123456")
        val callback = adapter.discoveryCallbacks.last()

        // Wrong service type -> never even queued for resolution
        callback.onServiceFound(RawDiscoveredService("Printer", "_ipp._tcp."))
        assertEquals(0, adapter.resolveRequests.size)

        // Incompatible protocol version
        callback.onServiceFound(RawDiscoveredService("Old Peer", "_sharelish._tcp."))
        adapter.resolveRequests.last().second.onServiceResolved(
            resolvedPeer(serviceName = "Old Peer", deviceId = "oldPeer01", version = "9")
        )
        assertTrue(manager.devices.value.isEmpty())

        // Self advertisement
        callback.onServiceFound(RawDiscoveredService("My Phone", "_sharelish._tcp."))
        adapter.resolveRequests.last().second.onServiceResolved(
            resolvedPeer(serviceName = "My Phone", deviceId = "self123456")
        )
        assertTrue(manager.devices.value.isEmpty())
    }

    @Test
    fun `drops late callbacks after stopDiscovery and cleanup`() = runTest {
        val adapter = FakeDiscoveryAdapter()
        val manager = NsdDiscoveryManager(adapter)

        manager.startDiscovery(ownDeviceId = "self123456")
        val staleDiscoveryCallback = adapter.discoveryCallbacks.last()
        staleDiscoveryCallback.onServiceFound(RawDiscoveredService("Late Peer", "_sharelish._tcp."))
        val staleResolveCallback = adapter.resolveRequests.last().second

        manager.stopDiscovery()
        assertEquals(NsdDiscoveryState.Inactive, manager.state.value)
        assertEquals(1, adapter.stopCount)
        assertFalse(adapter.multicastHeld)
        assertTrue(manager.devices.value.isEmpty())

        // Late resolve & discovery callbacks must NOT repopulate state
        staleResolveCallback.onServiceResolved(
            resolvedPeer(serviceName = "Late Peer", deviceId = "latePeer01")
        )
        staleDiscoveryCallback.onServiceFound(RawDiscoveredService("Ghost Peer", "_sharelish._tcp."))
        staleDiscoveryCallback.onStartDiscoveryFailed(NsdManager.FAILURE_INTERNAL_ERROR)

        assertEquals(NsdDiscoveryState.Inactive, manager.state.value)
        assertTrue(manager.devices.value.isEmpty())
    }

    @Test
    fun `restartDiscovery clears stale devices and ignores previous generation callbacks`() = runTest {
        val adapter = FakeDiscoveryAdapter()
        val manager = NsdDiscoveryManager(adapter)

        manager.startDiscovery(ownDeviceId = "self123456")
        val firstCallback = adapter.discoveryCallbacks.last()
        firstCallback.onServiceFound(RawDiscoveredService("Old Device", "_sharelish._tcp."))
        adapter.resolveRequests.last().second.onServiceResolved(
            resolvedPeer(serviceName = "Old Device", deviceId = "oldDev001")
        )
        assertEquals(1, manager.devices.value.size)

        manager.restartDiscovery(ownDeviceId = "self123456")
        assertEquals(2, adapter.startCount)
        assertEquals(1, adapter.stopCount)
        assertTrue(manager.devices.value.isEmpty())

        // Late callback from old discovery generation is ignored
        firstCallback.onServiceFound(RawDiscoveredService("Stale Device", "_sharelish._tcp."))
        assertEquals(1, adapter.resolveRequests.size)

        manager.dispose()
        assertEquals(NsdDiscoveryState.Inactive, manager.state.value)
        assertFalse(adapter.multicastHeld)
    }

    @Test
    fun `serviceLost while resolving clears slot and advances resolve queue`() = runTest {
        val adapter = FakeDiscoveryAdapter()
        val manager = NsdDiscoveryManager(adapter)

        manager.startDiscovery(ownDeviceId = "self123456")
        val callback = adapter.discoveryCallbacks.last()

        callback.onServiceFound(RawDiscoveredService("Peer One", "_sharelish._tcp."))
        callback.onServiceFound(RawDiscoveredService("Peer Two", "_sharelish._tcp."))

        // Only Peer One is resolving initially
        assertEquals(1, adapter.resolveRequests.size)
        assertEquals("Peer One", adapter.resolveRequests[0].first.serviceName)

        // Peer One disappears mid-resolve before any callback returns
        callback.onServiceLost(RawDiscoveredService("Peer One", "_sharelish._tcp."))

        // Queue must immediately advance to Peer Two
        assertEquals(2, adapter.resolveRequests.size)
        assertEquals("Peer Two", adapter.resolveRequests[1].first.serviceName)

        // Late resolution of Peer One must be ignored, Peer Two must be accepted
        adapter.resolveRequests[0].second.onServiceResolved(
            resolvedPeer(serviceName = "Peer One", deviceId = "peerA001")
        )
        adapter.resolveRequests[1].second.onServiceResolved(
            resolvedPeer(serviceName = "Peer Two", deviceId = "peerB002")
        )

        assertEquals(1, manager.devices.value.size)
        assertEquals("peerB002", manager.devices.value.first().deviceId)
    }

    @Test
    fun `retries once on FAILURE_ALREADY_ACTIVE then stops on second failure`() = runTest {
        val adapter = FakeDiscoveryAdapter()
        val manager = NsdDiscoveryManager(adapter)

        manager.startDiscovery(ownDeviceId = "self123456")
        val callback = adapter.discoveryCallbacks.last()

        callback.onServiceFound(RawDiscoveredService("Busy Peer", "_sharelish._tcp."))
        assertEquals(1, adapter.resolveRequests.size)

        // First FAILURE_ALREADY_ACTIVE triggers a single retry
        adapter.resolveRequests[0].second.onResolveFailed(
            "Busy Peer",
            NsdManager.FAILURE_ALREADY_ACTIVE
        )
        assertEquals(2, adapter.resolveRequests.size)
        assertEquals("Busy Peer", adapter.resolveRequests[1].first.serviceName)

        // Second FAILURE_ALREADY_ACTIVE does NOT loop infinitely
        adapter.resolveRequests[1].second.onResolveFailed(
            "Busy Peer",
            NsdManager.FAILURE_ALREADY_ACTIVE
        )
        assertEquals(2, adapter.resolveRequests.size)

        // Next peer still resolves normally after retry is exhausted
        callback.onServiceFound(RawDiscoveredService("Next Peer", "_sharelish._tcp."))
        assertEquals(3, adapter.resolveRequests.size)
        assertEquals("Next Peer", adapter.resolveRequests[2].first.serviceName)
    }
}

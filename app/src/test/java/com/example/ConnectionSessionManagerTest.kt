package com.example

import com.example.core.network.tcp.ConnectionSessionManager
import com.example.core.network.tcp.ConnectionState
import com.example.core.network.tcp.IncomingConnectionRequest
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionSessionManagerTest {

    @Test
    fun `ignores stale updates from previous generation token`() = runTest {
        val manager = ConnectionSessionManager()

        val gen1 = manager.beginSession(
            peerDeviceId = "peer1",
            initialState = ConnectionState.Connecting("Peer 1", "peer1")
        )
        val gen2 = manager.beginSession(
            peerDeviceId = "peer2",
            initialState = ConnectionState.Connecting("Peer 2", "peer2")
        )

        val updated = manager.updateStateIfCurrent(
            gen1,
            ConnectionState.Cancelled("Peer 1")
        )
        assertFalse(updated)
        assertEquals(
            ConnectionState.Connecting("Peer 2", "peer2"),
            manager.connectionState.value
        )

        val updatedCurrent = manager.updateStateIfCurrent(
            gen2,
            ConnectionState.Cancelled("Peer 2")
        )
        assertTrue(updatedCurrent)
        assertEquals(ConnectionState.Cancelled("Peer 2"), manager.connectionState.value)
    }

    @Test
    fun `detects duplicate active sessions and resolves incoming approval request`() = runTest {
        val manager = ConnectionSessionManager()
        val gen = manager.beginSession(
            peerDeviceId = "peerA",
            initialState = ConnectionState.Connecting("HP A", "peerA")
        )

        assertTrue(manager.hasActiveSessionForPeer("peerA"))
        assertFalse(manager.hasActiveSessionForPeer("peerB"))
        assertTrue(manager.isSessionBusy())

        val req = IncomingConnectionRequest(
            requestId = "req1",
            sessionId = "sess1",
            senderDeviceId = "peerA",
            senderDisplayName = "HP A",
            protocolVersion = 1,
            requestedAtMillis = 1000L,
            expiresAtMillis = 31000L
        )
        val deferred = manager.registerIncomingApproval(gen, req)
        assertNotNull(deferred)
        assertEquals(req, manager.incomingRequest.value)

        // Wrong session ID must not resolve pending consent.
        assertFalse(manager.respondToIncomingRequest("wrong_id", true))
        assertNotNull(manager.incomingRequest.value)

        assertTrue(manager.respondToIncomingRequest("sess1", true))
        assertTrue(deferred!!.await())
        assertNull(manager.incomingRequest.value)

        manager.dispose()
        assertEquals(ConnectionState.Idle, manager.connectionState.value)
    }

    @Test
    fun `rate limits repeated connection attempts within time window`() = runTest {
        var now = 10_000L
        val manager = ConnectionSessionManager(
            rateLimitWindowMs = 5_000L,
            maxAttemptsPerWindow = 2,
            clock = { now }
        )

        assertFalse(manager.isRateLimited("spammer"))
        now += 1_000L
        assertFalse(manager.isRateLimited("spammer"))
        now += 1_000L
        assertTrue(manager.isRateLimited("spammer"))

        // Advance past window -> allowed again.
        now += 6_000L
        assertFalse(manager.isRateLimited("spammer"))
    }
}

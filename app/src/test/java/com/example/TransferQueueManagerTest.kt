package com.example

import com.example.core.queue.InMemoryTransferQueueStore
import com.example.core.queue.SingleActiveJobPolicy
import com.example.core.queue.TransferQueueCodec
import com.example.core.queue.TransferQueueDirection
import com.example.core.queue.TransferQueueItem
import com.example.core.queue.TransferQueueJobType
import com.example.core.queue.TransferQueueManager
import com.example.core.queue.TransferQueueStateMachine
import com.example.core.queue.TransferQueueStatus
import java.util.Base64
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferQueueManagerTest {

    private fun job(
        id: String,
        name: String = "Job_$id",
        peerId: String = "peer_A",
        createdAt: Long = 1_000L,
        totalBytes: Long = 1_000L,
        isResumable: Boolean = false,
        sourceRef: String = "content://tree/$id"
    ) = TransferQueueItem(
        transferId = id,
        jobName = name,
        type = TransferQueueJobType.FOLDER,
        direction = TransferQueueDirection.SEND,
        totalItems = 5,
        totalSizeBytes = totalBytes,
        createdAtMillis = createdAt,
        peerDeviceId = peerId,
        peerDisplayName = "Perangkat $peerId",
        sourceRef = sourceRef,
        isResumable = isResumable
    )

    // 01. Single-active scheduler returns FIFO next job and blocks parallel claiming
    @Test
    fun `01 single active scheduler enforces FIFO and blocks concurrent active jobs`() = runBlocking {
        val manager = TransferQueueManager(InMemoryTransferQueueStore(), SingleActiveJobPolicy())
        manager.enqueue(job("j1", createdAt = 100L))
        manager.enqueue(job("j2", createdAt = 200L))
        manager.enqueue(job("j3", createdAt = 300L))

        val claimed1 = manager.tryClaimNextForExecution()
        assertNotNull(claimed1)
        assertEquals("j1", claimed1?.transferId)
        assertEquals(TransferQueueStatus.PREPARING, claimed1?.status)

        // While j1 is active, claiming again MUST return null (no parallel TLS sockets)
        assertNull(manager.tryClaimNextForExecution())

        manager.transitionStatus("j1", TransferQueueStatus.TRANSFERRING)
        assertNull(manager.nextRunnable())

        manager.transitionStatus("j1", TransferQueueStatus.COMPLETED)
        val claimed2 = manager.tryClaimNextForExecution()
        assertEquals("j2", claimed2?.transferId)
    }

    // 02. Strict state machine rejects illegal transitions
    @Test
    fun `02 state machine rejects illegal transitions`() {
        assertTrue(TransferQueueStateMachine.canTransition(TransferQueueStatus.QUEUED, TransferQueueStatus.PREPARING))
        assertTrue(TransferQueueStateMachine.canTransition(TransferQueueStatus.TRANSFERRING, TransferQueueStatus.VERIFYING))
        assertTrue(TransferQueueStateMachine.canTransition(TransferQueueStatus.VERIFYING, TransferQueueStatus.COMPLETED))
        assertFalse(TransferQueueStateMachine.canTransition(TransferQueueStatus.QUEUED, TransferQueueStatus.COMPLETED))
        assertFalse(TransferQueueStateMachine.canTransition(TransferQueueStatus.COMPLETED, TransferQueueStatus.QUEUED))
        assertFalse(TransferQueueStateMachine.canTransition(TransferQueueStatus.COMPLETED, TransferQueueStatus.FAILED))
    }

    // 03. Progress strictly capped at <= 99% until COMPLETED
    @Test
    fun `03 progress percent never reaches 100 until status is COMPLETED`() {
        val activeFullBytes = job("p1", totalBytes = 100L).copy(
            status = TransferQueueStatus.TRANSFERRING,
            completedItems = 5,
            verifiedBytes = 100L
        )
        assertEquals(99, activeFullBytes.progressPercent)

        val verifyingFullBytes = activeFullBytes.copy(status = TransferQueueStatus.VERIFYING)
        assertEquals(99, verifyingFullBytes.progressPercent)

        val completed = activeFullBytes.copy(status = TransferQueueStatus.COMPLETED)
        assertEquals(100, completed.progressPercent)
    }

    // 04. Pause-after-current-file, resume, cancel, retry, delete active guard, clearCompleted
    @Test
    fun `04 queue actions pause resume cancel retry delete and clear completed work accurately`() = runBlocking {
        val manager = TransferQueueManager(InMemoryTransferQueueStore())
        manager.enqueue(job("a1", createdAt = 10L))
        manager.enqueue(job("a2", createdAt = 20L))

        // Active job pause sets flag instead of corrupting mid-file
        manager.tryClaimNextForExecution()
        manager.transitionStatus("a1", TransferQueueStatus.TRANSFERRING)
        manager.requestPauseAfterCurrentFile("a1")
        assertTrue(manager.isPauseRequested("a1"))
        assertFalse(manager.removeJob("a1")) // active job cannot be deleted

        // Queued job pauses immediately and resumes back to QUEUED
        manager.requestPauseAfterCurrentFile("a2")
        assertEquals(TransferQueueStatus.PAUSED, manager.items.value.first { it.transferId == "a2" }.status)
        manager.resumeJob("a2")
        assertEquals(TransferQueueStatus.QUEUED, manager.items.value.first { it.transferId == "a2" }.status)

        // Fail & retry a1
        manager.transitionStatus("a1", TransferQueueStatus.FAILED, errorMessage = "Jaringan hilang")
        manager.retryJob("a1")
        assertEquals(TransferQueueStatus.QUEUED, manager.items.value.first { it.transferId == "a1" }.status)

        // Complete a1 and clearCompleted removes only completed
        manager.transitionStatus("a1", TransferQueueStatus.PREPARING)
        manager.transitionStatus("a1", TransferQueueStatus.TRANSFERRING)
        manager.transitionStatus("a1", TransferQueueStatus.COMPLETED)
        assertEquals(1, manager.clearCompleted())
        assertEquals(1, manager.items.value.size)
        assertEquals("a2", manager.items.value.first().transferId)
    }

    // 05. Codec roundtrip preserves data & SHA-256 trailer detects corruption
    @Test
    fun `05 codec roundtrips and rejects tampered or corrupted snapshot`() = runBlocking {
        val items = listOf(job("c1", name = "Foto Liburan 🏖️", totalBytes = 42_000L))
        val encoded = TransferQueueCodec.encodeToBase64(items)
        val decoded = TransferQueueCodec.decodeFromBase64(encoded)
        assertNotNull(decoded)
        assertEquals(1, decoded?.size)
        assertEquals("Foto Liburan 🏖️", decoded?.first()?.jobName)

        // Flip a single byte -> SHA-256 verification MUST fail and return null
        val raw = Base64.getDecoder().decode(encoded)
        raw[raw.size / 2] = (raw[raw.size / 2].toInt() xor 0xFF).toByte()
        val tampered = Base64.getEncoder().encodeToString(raw)
        assertNull(TransferQueueCodec.decodeFromBase64(tampered))

        // Store quarantines corruption honestly
        val store = InMemoryTransferQueueStore(initialEncoded = tampered)
        val manager = TransferQueueManager(store)
        manager.ensureLoaded()
        assertTrue(manager.corruptionRecovered.value)
        assertTrue(manager.items.value.isEmpty())
    }

    // 06. Startup recovery after process death NEVER marks interrupted jobs COMPLETED
    @Test
    fun `06 startup recovery marks interrupted jobs resumable or failed never completed`() = runBlocking {
        val store = InMemoryTransferQueueStore()
        val initial = TransferQueueManager(store)
        initial.enqueue(job("r_yes", isResumable = true, createdAt = 1L))
        initial.enqueue(job("r_no", isResumable = false, createdAt = 2L))
        initial.transitionStatus("r_yes", TransferQueueStatus.PREPARING)
        initial.transitionStatus("r_yes", TransferQueueStatus.TRANSFERRING)
        initial.transitionStatus("r_no", TransferQueueStatus.PREPARING)
        initial.transitionStatus("r_no", TransferQueueStatus.TRANSFERRING)
        initial.transitionStatus("r_no", TransferQueueStatus.VERIFYING)

        // Simulate fresh process creating a new manager against the same durable store
        val restarted = TransferQueueManager(store)
        val recovered = restarted.recoverInterruptedJobs()
        val yesItem = recovered.first { it.transferId == "r_yes" }
        val noItem = recovered.first { it.transferId == "r_no" }
        assertEquals(TransferQueueStatus.RESUMABLE, yesItem.status)
        assertEquals(TransferQueueStatus.FAILED, noItem.status)
        assertTrue(recovered.none { it.status == TransferQueueStatus.COMPLETED })
    }

    // 07. Revoking trust stops only jobs for that peer; onAllTrustRevoked stops all active/queued
    @Test
    fun `07 trust revocation stops jobs for revoked peer without affecting other peers`() = runBlocking {
        val manager = TransferQueueManager(InMemoryTransferQueueStore())
        manager.enqueue(job("p_a1", peerId = "peer_A", createdAt = 1L))
        manager.enqueue(job("p_b1", peerId = "peer_B", createdAt = 2L))
        manager.enqueue(job("p_a2", peerId = "peer_A", createdAt = 3L))
        manager.transitionStatus("p_a1", TransferQueueStatus.PREPARING)
        manager.transitionStatus("p_a1", TransferQueueStatus.TRANSFERRING)

        val affected = manager.onTrustRevokedForPeer("peer_A")
        assertEquals(2, affected.size)
        assertEquals(TransferQueueStatus.CANCELLED, manager.items.value.first { it.transferId == "p_a1" }.status)
        assertEquals(TransferQueueStatus.CANCELLED, manager.items.value.first { it.transferId == "p_a2" }.status)
        assertEquals(TransferQueueStatus.QUEUED, manager.items.value.first { it.transferId == "p_b1" }.status)

        val allAffected = manager.onAllTrustRevoked()
        assertEquals(1, allAffected.size)
        assertEquals(TransferQueueStatus.CANCELLED, manager.items.value.first { it.transferId == "p_b1" }.status)
    }

    // 08. Concurrent enqueue stress test has zero lost jobs or race conditions
    @Test
    fun `08 concurrent enqueues preserve every job without race conditions`() = runBlocking {
        val manager = TransferQueueManager(InMemoryTransferQueueStore())
        coroutineScope {
            (1..40).map { idx ->
                async {
                    manager.enqueue(job("race_$idx", createdAt = idx.toLong()))
                }
            }.awaitAll()
        }
        assertEquals(40, manager.items.value.size)
        assertEquals(40, manager.items.value.map { it.transferId }.toSet().size)
    }

    // 09. Encoded snapshot never carries sensitive terms (no private key, password, token, IP/port)
    @Test
    fun `09 persisted snapshot excludes secrets endpoints and passwords`() = runBlocking {
        val store = InMemoryTransferQueueStore()
        val manager = TransferQueueManager(store)
        manager.enqueue(job("sec1", name = "Laporan_Q4"))
        val rawText = String(Base64.getDecoder().decode(store.rawEncoded()), Charsets.ISO_8859_1).lowercase()
        assertFalse(rawText.contains("private_key"))
        assertFalse(rawText.contains("sessiontoken"))
        assertFalse(rawText.contains("password"))
        assertFalse(rawText.contains("192.168."))
        assertFalse(rawText.contains("127.0.0.1"))
    }
}

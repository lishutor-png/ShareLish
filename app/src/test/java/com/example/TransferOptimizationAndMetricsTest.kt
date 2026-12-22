package com.example

import com.example.core.network.tcp.FrameReadBuffer
import com.example.core.network.tcp.FrameWriteBuffer
import com.example.core.network.tcp.ProtocolErrorCode
import com.example.core.network.tcp.ProtocolException
import com.example.core.network.tcp.ProtocolFrame
import com.example.core.network.tcp.ProtocolMessageType
import com.example.core.network.tcp.TransferProtocol
import com.example.core.storage.FileIntegrityVerifier
import com.example.core.transfer.FileTransferEngine
import com.example.core.transfer.SequentialTransferStrategy
import com.example.core.transfer.TransferConfig
import com.example.core.transfer.TransferExecutionMode
import com.example.core.transfer.TransferFileEntry
import com.example.core.transfer.TransferFileProgress
import com.example.core.transfer.TransferFileStatus
import com.example.core.transfer.TransferPerformanceMetrics
import com.example.core.transfer.TransferPerformanceRecorder
import com.example.core.transfer.TransferProgress
import com.example.core.transfer.TransferSessionState
import com.example.core.storage.LocalDirectoryStorageTarget
import com.example.core.storage.LocalFileStreamReader
import com.example.core.transfer.DuplicateFilePolicy
import com.example.core.transfer.SelectedLocalFile
import com.example.core.transfer.TransferApprovalDecision
import com.example.core.transfer.TransferCancellationManager
import com.example.domain.model.TransferDirection
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.MessageDigest
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class TransferOptimizationAndMetricsTest {

    @Test
    fun `FrameWriteBuffer emits exact ShareLish v1 wire bytes compatible with TransferProtocol readFrame`() {
        val deviceId = "dev_sender_01"
        val sessionId = "sess_abc123"
        val requestId = "req_9876"
        val fileId = "file_001"
        val chunkIndex = 7L
        val chunkData = ByteArray(1024) { (it * 31).toByte() }

        // Reference encoding using TransferProtocol.writeFrame
        val refPayloadOut = ByteArrayOutputStream()
        val refDos = DataOutputStream(refPayloadOut)
        val fileIdBytes = fileId.toByteArray(StandardCharsets.UTF_8)
        refDos.writeInt(fileIdBytes.size)
        refDos.write(fileIdBytes)
        refDos.writeLong(chunkIndex)
        refDos.writeInt(chunkData.size)
        refDos.write(chunkData)
        refDos.flush()
        val refPayload = refPayloadOut.toByteArray()

        val refWire = ByteArrayOutputStream()
        TransferProtocol.writeFrame(
            refWire,
            ProtocolFrame(
                type = ProtocolMessageType.FILE_CHUNK,
                deviceId = deviceId,
                sessionId = sessionId,
                requestId = requestId,
                payload = refPayload
            )
        )

        // Optimized zero-copy encoding
        val fastWire = ByteArrayOutputStream()
        FrameWriteBuffer(initialCapacity = 2048).writeFileChunkFrame(
            output = fastWire,
            deviceIdBytes = deviceId.toByteArray(StandardCharsets.UTF_8),
            sessionIdBytes = sessionId.toByteArray(StandardCharsets.UTF_8),
            requestIdBytes = requestId.toByteArray(StandardCharsets.UTF_8),
            fileIdBytes = fileIdBytes,
            chunkIndex = chunkIndex,
            data = chunkData,
            dataLength = chunkData.size,
            flush = true
        )

        assertArrayEquals(refWire.toByteArray(), fastWire.toByteArray())

        // Cross-read optimized bytes with legacy TransferProtocol.readFrame
        val decoded = TransferProtocol.readFrame(ByteArrayInputStream(fastWire.toByteArray()))
        assertEquals(ProtocolMessageType.FILE_CHUNK, decoded.type)
        assertEquals(deviceId, decoded.deviceId)
        assertEquals(sessionId, decoded.sessionId)
        assertEquals(requestId, decoded.requestId)
        assertArrayEquals(refPayload, decoded.payload)
    }

    @Test
    fun `FrameReadBuffer reads mixed FILE_CHUNK and control frames without buffer corruption`() {
        val wire = ByteArrayOutputStream()
        val writer = FrameWriteBuffer(initialCapacity = 1024)
        val payload1 = ByteArray(300) { (it + 5).toByte() }
        writer.writeFileChunkFrame(
            output = wire,
            deviceIdBytes = "dev1".toByteArray(StandardCharsets.UTF_8),
            sessionIdBytes = "s1".toByteArray(StandardCharsets.UTF_8),
            requestIdBytes = "r1".toByteArray(StandardCharsets.UTF_8),
            fileIdBytes = "f1".toByteArray(StandardCharsets.UTF_8),
            chunkIndex = 0L,
            data = payload1,
            dataLength = payload1.size,
            flush = false
        )
        TransferProtocol.writeFrame(
            wire,
            ProtocolFrame(
                type = ProtocolMessageType.FILE_END,
                deviceId = "dev1",
                sessionId = "s1",
                requestId = "r1",
                payload = TransferProtocol.encodeFields("f1", "300", "abc")
            )
        )

        val reader = FrameReadBuffer(initialCapacity = 1024)
        val stream = ByteArrayInputStream(wire.toByteArray())

        val chunkFrame = reader.readNext(stream)
        assertEquals(ProtocolMessageType.FILE_CHUNK, chunkFrame.type)
        val chunkPayload = chunkFrame.copyPayload()
        assertEquals(4 + 2 + 8 + 4 + 300, chunkPayload.size)

        val endFrame = reader.readNext(stream).toProtocolFrame()
        assertEquals(ProtocolMessageType.FILE_END, endFrame.type)
        assertEquals(listOf("f1", "300", "abc"), TransferProtocol.decodeFields(endFrame.payload, 3))
    }

    @Test
    fun `FrameWriteBuffer enforces ID and payload size bounds`() {
        val writer = FrameWriteBuffer()
        val oversizedId = ByteArray(TransferProtocol.MAX_ID_BYTES + 1)
        try {
            writer.writeFileChunkFrame(
                output = ByteArrayOutputStream(),
                deviceIdBytes = oversizedId,
                sessionIdBytes = "s".toByteArray(),
                requestIdBytes = "r".toByteArray(),
                fileIdBytes = "f".toByteArray(),
                chunkIndex = 0L,
                data = ByteArray(10),
                dataLength = 10
            )
            fail("Expected ProtocolException for oversized deviceId")
        } catch (e: ProtocolException) {
            assertEquals(ProtocolErrorCode.PAYLOAD_TOO_LARGE, e.errorCode)
        }
    }

    @Test
    fun `TransferPerformanceMetrics excludes approval and prep wait from throughput calculation`() {
        val metrics = TransferPerformanceMetrics(
            transferId = "tr_01",
            executionMode = TransferExecutionMode.SEQUENTIAL,
            bufferSizeBytes = 64 * 1024,
            totalFileCount = 2,
            succeededFileCount = 2,
            skippedFileCount = 0,
            failedFileCount = 0,
            totalPayloadBytes = 10L * 1024L * 1024L, // 10 MiB
            connectionPrepMillis = 3_000L,
            manifestAndApprovalMillis = 12_000L, // Human wait time MUST NOT affect throughput
            payloadTransferMillis = 500L,          // 10 MiB / 0.5 s = 20.0 MiB/s
            sha256VerificationMillis = 50L,
            totalSessionMillis = 15_550L,
            isTlsEncrypted = true,
            tlsProtocol = "TLSv1.3"
        )

        assertEquals(20.0, metrics.averageThroughputMiBPerSec, 0.001)
        val summary = metrics.toSummaryLine()
        assertTrue(summary.contains("buf=64KiB"))
        assertTrue(summary.contains("throughput=20.00MiB/s"))
        assertTrue(summary.contains("prep=12000ms"))
        assertTrue(summary.contains("payload=500ms"))
        assertTrue(!summary.contains("192.168"))
        assertTrue(!summary.contains("token"))
    }

    @Test
    fun `overallPercent never reports 100 while any file is not yet verified completed or skipped`() {
        val verifyingProgress = TransferProgress(
            transferId = "t1",
            direction = TransferDirection.RECEIVED,
            peerName = "Peer",
            currentFileIndex = 0,
            totalFileCount = 1,
            currentFileName = "doc.pdf",
            currentFileTotalBytes = 1024L,
            currentFileBytesTransferred = 1024L,
            totalBytes = 1024L,
            totalBytesTransferred = 1024L,
            speedBytesPerSecond = 1024.0,
            estimatedSecondsRemaining = 0L,
            files = listOf(
                TransferFileProgress(
                    fileId = "f1",
                    fileName = "doc.pdf",
                    totalBytes = 1024L,
                    bytesTransferred = 1024L,
                    status = TransferFileStatus.VERIFYING
                )
            )
        )
        assertEquals(99, verifyingProgress.overallPercent)

        val verifiedProgress = verifyingProgress.copy(
            files = listOf(
                verifyingProgress.files.first().copy(status = TransferFileStatus.VERIFIED_COMPLETED)
            )
        )
        assertEquals(100, verifiedProgress.overallPercent)

        val mixedProgress = verifyingProgress.copy(
            files = listOf(
                TransferFileProgress("f1", "a.bin", 512L, 512L, TransferFileStatus.VERIFIED_COMPLETED),
                TransferFileProgress("f2", "b.bin", 512L, 512L, TransferFileStatus.TRANSFERRING)
            )
        )
        assertEquals(99, mixedProgress.overallPercent)
    }

    @Test
    fun `SequentialTransferStrategy preserves exact manifest order and identity`() {
        val entries = listOf(
            TransferFileEntry("id_z", "z.txt", 10L, "text/plain"),
            TransferFileEntry("id_a", "a.bin", 20L, "application/octet-stream"),
            TransferFileEntry("id_m", "m.pdf", 30L, "application/pdf")
        )
        val strategy = SequentialTransferStrategy()
        assertEquals(TransferExecutionMode.SEQUENTIAL, strategy.mode)
        assertEquals(entries, strategy.orderFiles(entries))
    }

    @Test
    fun `fast hex lookup in FileIntegrityVerifier matches standard SHA-256 hex output`() {
        val verifier = FileIntegrityVerifier()
        val sample = "ShareLish Stage 4A integrity check".toByteArray(StandardCharsets.UTF_8)
        val expected = MessageDigest.getInstance("SHA-256").digest(sample)
            .joinToString("") { "%02x".format(it) }
        val digest = verifier.createSha256Digest().apply { update(sample) }
        assertEquals(expected, verifier.finalizeHex(digest))

        val emptyExpected = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        assertEquals(emptyExpected, verifier.finalizeHex(verifier.createSha256Digest()))
    }

    @Test
    fun `TransferConfig clamps chunk size within safe 4 KiB to 256 KiB bounds`() {
        assertEquals(TransferConfig.MIN_CHUNK_SIZE_BYTES, TransferConfig(chunkSizeBytes = 512).boundedChunkSize)
        assertEquals(TransferConfig.DEFAULT_CHUNK_SIZE_BYTES, TransferConfig().boundedChunkSize)
        assertEquals(TransferConfig.MAX_CHUNK_SIZE_BYTES, TransferConfig(chunkSizeBytes = 2 * 1024 * 1024).boundedChunkSize)
    }

    @Test
    fun `TransferPerformanceRecorder stores and clears latest metrics`() {
        val recorder = TransferPerformanceRecorder()
        assertNull(recorder.latestMetrics.value)
        val metrics = TransferPerformanceMetrics(
            transferId = "r1",
            bufferSizeBytes = 64 * 1024,
            totalFileCount = 1,
            succeededFileCount = 1,
            skippedFileCount = 0,
            failedFileCount = 0,
            totalPayloadBytes = 1024L,
            connectionPrepMillis = 0L,
            manifestAndApprovalMillis = 10L,
            payloadTransferMillis = 5L,
            sha256VerificationMillis = 1L,
            totalSessionMillis = 16L,
            isTlsEncrypted = true,
            tlsProtocol = "TLSv1.3"
        )
        recorder.record(metrics)
        assertEquals(metrics, recorder.latestMetrics.value)
        recorder.clear()
        assertNull(recorder.latestMetrics.value)
    }

    @Test
    fun `FileTransferEngine records approval delay separately from payload transfer metrics`() = runBlocking {
        val tempDir = Files.createTempDirectory("sharelish_metrics_sep").toFile()
        try {
            val src = tempDir.resolve("sample.bin").apply {
                writeBytes(ByteArray(256 * 1024) { (it * 17).toByte() })
            }
            val dstDir = tempDir.resolve("out").apply { mkdirs() }
            val senderRecorder = TransferPerformanceRecorder()
            val receiverRecorder = TransferPerformanceRecorder()
            val senderEngine = FileTransferEngine(performanceRecorder = senderRecorder)
            val receiverEngine = FileTransferEngine(performanceRecorder = receiverRecorder)

            val server = java.net.ServerSocket(0)
            val port = server.localPort
            try {
                coroutineScope {
                    val serverJob = async(kotlinx.coroutines.Dispatchers.IO) {
                        server.accept().use { sock ->
                            val frame = TransferProtocol.readFrame(sock.getInputStream())
                            receiverEngine.receiveTransfer(
                                manifestFrame = frame,
                                input = sock.getInputStream(),
                                output = sock.getOutputStream(),
                                localDeviceId = "srv",
                                sessionId = "s1",
                                peerName = "Sender",
                                storageWriter = LocalDirectoryStorageTarget(dstDir, minFreeHeadroomBytes = 0L),
                                cancellationManager = TransferCancellationManager(),
                                onRequestApproval = {
                                    delay(120L)
                                    TransferApprovalDecision(true, DuplicateFilePolicy.OVERWRITE_EXPLICIT)
                                },
                                onStateChanged = {}
                            )
                        }
                    }
                    val clientJob = async(kotlinx.coroutines.Dispatchers.IO) {
                        java.net.Socket("127.0.0.1", port).use { sock ->
                            senderEngine.sendFiles(
                                input = sock.getInputStream(),
                                output = sock.getOutputStream(),
                                localDeviceId = "cli",
                                sessionId = "s1",
                                peerName = "Receiver",
                                selectedFiles = listOf(
                                    SelectedLocalFile("f1", src.absolutePath, src.name, src.length(), "application/octet-stream")
                                ),
                                streamReader = LocalFileStreamReader(),
                                cancellationManager = TransferCancellationManager(),
                                onStateChanged = {}
                            )
                        }
                    }
                    assertTrue(clientJob.await() is TransferSessionState.Completed)
                    assertTrue(serverJob.await() is TransferSessionState.Completed)
                }
            } finally {
                server.close()
            }

            val senderMetrics = senderRecorder.latestMetrics.value
            val receiverMetrics = receiverRecorder.latestMetrics.value
            assertNotNull(senderMetrics)
            assertNotNull(receiverMetrics)
            assertTrue("Expected manifestAndApprovalMillis >= 100ms, got ${senderMetrics!!.manifestAndApprovalMillis}", senderMetrics.manifestAndApprovalMillis >= 100L)
            assertTrue("Expected manifestAndApprovalMillis >= 100ms on receiver, got ${receiverMetrics!!.manifestAndApprovalMillis}", receiverMetrics.manifestAndApprovalMillis >= 100L)
            assertTrue("Expected payload time to stay independent of 120ms approval wait", senderMetrics.payloadTransferMillis < senderMetrics.manifestAndApprovalMillis)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}

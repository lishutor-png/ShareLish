package com.example

import com.example.core.network.tcp.ProtocolFrame
import com.example.core.network.tcp.ProtocolMessageType
import com.example.core.network.tcp.TransferProtocol
import com.example.core.storage.FileIntegrityVerifier
import com.example.core.storage.LocalDirectoryStorageTarget
import com.example.core.storage.LocalFileStreamReader
import com.example.core.transfer.DuplicateFilePolicy
import com.example.core.transfer.FileTransferEngine
import com.example.core.transfer.SelectedLocalFile
import com.example.core.transfer.TransferApprovalDecision
import com.example.core.transfer.TransferCancellationManager
import com.example.core.transfer.TransferConfig
import com.example.core.transfer.TransferErrorCode
import com.example.core.transfer.TransferFileEntry
import com.example.core.transfer.TransferFileStatus
import com.example.core.transfer.TransferManifest
import com.example.core.transfer.TransferManifestCodec
import com.example.core.transfer.TransferSessionState
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Real TCP loopback (127.0.0.1) + temp storage integration tests covering every Stage 3B requirement:
 * small, large (12 MiB OOM-safe), empty, multi-file, Unicode, duplicate, missing source,
 * storage full, cancellation, disconnect, SHA-256 mismatch, corrupted frame, and path traversal.
 */
class FileTransferLoopbackTest {

    private lateinit var tempRoot: File
    private lateinit var senderDir: File
    private lateinit var receiverDir: File
    private val verifier = FileIntegrityVerifier()

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("sharelish_3b_test").toFile()
        senderDir = File(tempRoot, "sender").apply { mkdirs() }
        receiverDir = File(tempRoot, "receiver").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        tempRoot.deleteRecursively()
    }

    private fun sha256OfFile(file: File): String {
        return FileInputStream(file).use { verifier.computeSha256(it).second }
    }

    private fun noTempFilesLeft(dir: File): Boolean {
        return dir.listFiles().orEmpty().none { it.name.startsWith(".sharelish_tmp_") }
    }

    private fun createSocketPair(): Pair<Socket, Socket> {
        ServerSocket(0).use { server ->
            val client = Socket("127.0.0.1", server.localPort)
            val accepted = server.accept()
            client.soTimeout = 10_000
            accepted.soTimeout = 10_000
            return client to accepted
        }
    }

    private suspend fun runTransferPair(
        selectedFiles: List<SelectedLocalFile>,
        duplicatePolicy: DuplicateFilePolicy = DuplicateFilePolicy.AUTO_RENAME,
        chunkSizeBytes: Int = 32 * 1024,
        receiverAvailableBytes: Long = 500L * 1024L * 1024L,
        senderCancel: TransferCancellationManager = TransferCancellationManager(),
        receiverCancel: TransferCancellationManager = TransferCancellationManager(),
        precomputedSha: Map<String, String> = emptyMap(),
        onSenderState: (TransferSessionState) -> Unit = {},
        onReceiverState: (TransferSessionState) -> Unit = {},
        engine: FileTransferEngine = FileTransferEngine(
            config = TransferConfig(
                chunkSizeBytes = chunkSizeBytes,
                progressThrottleMs = 1L,
                minFreeSpaceHeadroomBytes = 1024L
            )
        )
    ): Pair<TransferSessionState, TransferSessionState> {
        val (clientSocket, serverSocket) = createSocketPair()
        val reader = LocalFileStreamReader()
        val writer = LocalDirectoryStorageTarget(
            baseDirectory = receiverDir,
            availableBytesProvider = { receiverAvailableBytes },
            minFreeHeadroomBytes = 1024L
        )

        return try {
            kotlinx.coroutines.coroutineScope {
                val receiverDeferred = async(Dispatchers.IO) {
                    val manifestFrame = TransferProtocol.readFrame(serverSocket.getInputStream())
                    engine.receiveTransfer(
                        manifestFrame = manifestFrame,
                        input = serverSocket.getInputStream(),
                        output = serverSocket.getOutputStream(),
                        localDeviceId = "recv",
                        sessionId = "sess_1",
                        peerName = "Pengirim",
                        storageWriter = writer,
                        cancellationManager = receiverCancel,
                        onRequestApproval = {
                            TransferApprovalDecision(approved = true, duplicatePolicy = duplicatePolicy)
                        },
                        onStateChanged = onReceiverState
                    )
                }

                val senderDeferred = async(Dispatchers.IO) {
                    engine.sendFiles(
                        input = clientSocket.getInputStream(),
                        output = clientSocket.getOutputStream(),
                        localDeviceId = "send",
                        sessionId = "sess_1",
                        peerName = "Penerima",
                        selectedFiles = selectedFiles,
                        streamReader = reader,
                        cancellationManager = senderCancel,
                        onStateChanged = onSenderState,
                        precomputedShaByFileId = precomputedSha
                    )
                }

                senderDeferred.await() to receiverDeferred.await()
            }
        } finally {
            runCatching { clientSocket.close() }
            runCatching { serverSocket.close() }
        }
    }

    @Test
    fun `transfers small file, empty file, and Unicode multi-file bundle with exact SHA-256`() = runBlocking<Unit> {
        val smallFile = File(senderDir, "catatan.txt").apply {
            writeText("Halo dari ShareLish Tahap 3B!", Charsets.UTF_8)
        }
        val emptyFile = File(senderDir, "kosong.bin").apply {
            writeBytes(ByteArray(0))
        }
        val unicodeFile = File(senderDir, "Laporan Café — 日本語 📄.dat").apply {
            writeBytes("Isi Unicode — ✓✓✓".toByteArray(Charsets.UTF_8))
        }

        val selected = listOf(smallFile, emptyFile, unicodeFile).mapIndexed { idx, file ->
            SelectedLocalFile("f$idx", file.absolutePath, file.name, file.length(), "application/octet-stream")
        }

        val (senderState, receiverState) = runTransferPair(selected)

        assertTrue("Sender: $senderState", senderState is TransferSessionState.Completed)
        assertTrue("Receiver: $receiverState", receiverState is TransferSessionState.Completed)
        assertTrue(noTempFilesLeft(receiverDir))

        listOf(smallFile, emptyFile, unicodeFile).forEach { src ->
            val dest = File(receiverDir, src.name)
            assertTrue("Missing ${src.name}", dest.exists())
            assertEquals(src.length(), dest.length())
            assertEquals(sha256OfFile(src), sha256OfFile(dest))
        }
    }

    @Test
    fun `streams 12 MiB large file using small 16 KiB buffer without loading file into RAM`() = runBlocking<Unit> {
        val largeFile = File(senderDir, "video_besar.bin")
        val targetBytes = 12 * 1024 * 1024
        val rng = Random(42L)
        val chunk = ByteArray(64 * 1024)
        var written = 0
        FileOutputStream(largeFile).use { fos ->
            while (written < targetBytes) {
                rng.nextBytes(chunk)
                val toWrite = minOf(chunk.size, targetBytes - written)
                fos.write(chunk, 0, toWrite)
                written += toWrite
            }
        }

        var sawRealProgress = false
        val selected = listOf(
            SelectedLocalFile("big1", largeFile.absolutePath, largeFile.name, largeFile.length(), "application/octet-stream")
        )

        val (senderState, receiverState) = runTransferPair(
            selectedFiles = selected,
            chunkSizeBytes = 16 * 1024,
            onSenderState = { st ->
                if (st is TransferSessionState.Transferring && st.progress.totalBytesTransferred in 1 until targetBytes.toLong()) {
                    sawRealProgress = true
                }
            }
        )

        assertTrue(sawRealProgress)
        assertTrue("Sender: $senderState", senderState is TransferSessionState.Completed)
        assertTrue("Receiver: $receiverState", receiverState is TransferSessionState.Completed)

        val received = File(receiverDir, largeFile.name)
        assertEquals(largeFile.length(), received.length())
        assertEquals(sha256OfFile(largeFile), sha256OfFile(received))
        assertTrue(noTempFilesLeft(receiverDir))
    }

    @Test
    fun `handles duplicate file names according to AUTO_RENAME, SKIP, and OVERWRITE_EXPLICIT`() = runBlocking<Unit> {
        val existing = File(receiverDir, "dokumen.txt").apply { writeText("lama") }
        val newSrc = File(senderDir, "dokumen.txt").apply { writeText("konten baru") }
        val selected = listOf(
            SelectedLocalFile("d1", newSrc.absolutePath, newSrc.name, newSrc.length(), "text/plain")
        )

        // 1. AUTO_RENAME keeps existing intact and creates dokumen (1).txt
        val (s1, r1) = runTransferPair(selected, duplicatePolicy = DuplicateFilePolicy.AUTO_RENAME)
        assertTrue(s1 is TransferSessionState.Completed)
        assertTrue(r1 is TransferSessionState.Completed)
        assertEquals("lama", existing.readText())
        assertEquals("konten baru", File(receiverDir, "dokumen (1).txt").readText())

        // 2. SKIP keeps existing untouched
        val (s2, r2) = runTransferPair(selected, duplicatePolicy = DuplicateFilePolicy.SKIP)
        assertTrue(s2 is TransferSessionState.Completed)
        assertEquals(TransferFileStatus.SKIPPED, (s2 as TransferSessionState.Completed).files.first().status)
        assertTrue(r2 is TransferSessionState.Completed)
        assertEquals("lama", existing.readText())

        // 3. OVERWRITE_EXPLICIT replaces only when user explicitly selected it
        val (s3, r3) = runTransferPair(selected, duplicatePolicy = DuplicateFilePolicy.OVERWRITE_EXPLICIT)
        assertTrue(s3 is TransferSessionState.Completed)
        assertTrue(r3 is TransferSessionState.Completed)
        assertEquals("konten baru", existing.readText())
    }

    @Test
    fun `fails cleanly when source file is missing or unreadable`() = runBlocking<Unit> {
        val missing = File(senderDir, "hilang.pdf")
        val selected = listOf(
            SelectedLocalFile("m1", missing.absolutePath, missing.name, 512L, "application/pdf")
        )

        val (senderState, receiverState) = runTransferPair(selected)
        val failedSender = senderState as TransferSessionState.Failed
        assertEquals(TransferErrorCode.SOURCE_UNREADABLE, failedSender.errorCode)
        assertTrue(receiverState is TransferSessionState.Failed)
        assertTrue(noTempFilesLeft(receiverDir))
    }

    @Test
    fun `rejects transfer cleanly when receiver storage is full`() = runBlocking<Unit> {
        val file = File(senderDir, "besar.dat").apply { writeBytes(ByteArray(2048) { 7 }) }
        val selected = listOf(
            SelectedLocalFile("sf1", file.absolutePath, file.name, file.length(), "application/octet-stream")
        )

        val (senderState, receiverState) = runTransferPair(
            selectedFiles = selected,
            receiverAvailableBytes = 512L // Less than file size + headroom
        )

        assertTrue(senderState is TransferSessionState.Rejected)
        val failedReceiver = receiverState as TransferSessionState.Failed
        assertEquals(TransferErrorCode.STORAGE_FULL, failedReceiver.errorCode)
        assertFalse(File(receiverDir, file.name).exists())
        assertTrue(noTempFilesLeft(receiverDir))
    }

    @Test
    fun `cancelling transfer mid-stream stops streaming and cleans up temp file`() = runBlocking<Unit> {
        val file = File(senderDir, "batal.bin").apply {
            writeBytes(ByteArray(2 * 1024 * 1024) { (it % 251).toByte() })
        }
        val cancelMgr = TransferCancellationManager()
        val selected = listOf(
            SelectedLocalFile("c1", file.absolutePath, file.name, file.length(), "application/octet-stream")
        )

        val (senderState, receiverState) = runTransferPair(
            selectedFiles = selected,
            chunkSizeBytes = 8 * 1024,
            senderCancel = cancelMgr,
            onSenderState = { st ->
                if (st is TransferSessionState.Transferring && st.progress.totalBytesTransferred > 16 * 1024L) {
                    cancelMgr.requestCancel("Dibatalkan pengguna.")
                }
            }
        )

        assertTrue("Sender: $senderState", senderState is TransferSessionState.Cancelled)
        assertTrue("Receiver: $receiverState", receiverState is TransferSessionState.Cancelled)
        assertFalse(File(receiverDir, file.name).exists())
        assertTrue(noTempFilesLeft(receiverDir))
    }

    @Test
    fun `disconnect mid-transfer deletes incomplete temp file and never marks completed`() = runBlocking<Unit> {
        val (clientSocket, serverSocket) = createSocketPair()
        val file = File(senderDir, "putus.bin").apply { writeBytes(ByteArray(200_000) { 3 }) }
        val manifest = TransferManifest(
            transferId = "tr_dc",
            sessionId = "sess_dc",
            files = listOf(TransferFileEntry("f1", file.name, file.length(), "application/octet-stream"))
        )
        val writer = LocalDirectoryStorageTarget(receiverDir, availableBytesProvider = { 50_000_000L })
        val engine = FileTransferEngine(config = TransferConfig(minFreeSpaceHeadroomBytes = 1024L))

        val receiverDeferred = async(Dispatchers.IO) {
            val frame = TransferProtocol.readFrame(serverSocket.getInputStream())
            engine.receiveTransfer(
                manifestFrame = frame,
                input = serverSocket.getInputStream(),
                output = serverSocket.getOutputStream(),
                localDeviceId = "recv",
                sessionId = "sess_dc",
                peerName = "Pengirim",
                storageWriter = writer,
                cancellationManager = TransferCancellationManager(),
                onRequestApproval = { TransferApprovalDecision(true) },
                onStateChanged = {}
            )
        }

        val out = clientSocket.getOutputStream()
        TransferProtocol.writeFrame(
            out,
            ProtocolFrame(
                type = ProtocolMessageType.TRANSFER_MANIFEST,
                deviceId = "send",
                sessionId = "sess_dc",
                requestId = "tr_dc",
                payload = TransferManifestCodec.encode(manifest)
            )
        )
        assertEquals(ProtocolMessageType.TRANSFER_APPROVE, TransferProtocol.readFrame(clientSocket.getInputStream()).type)
        TransferProtocol.writeFrame(
            out,
            ProtocolFrame(
                type = ProtocolMessageType.FILE_START,
                deviceId = "send",
                sessionId = "sess_dc",
                requestId = "tr_dc",
                payload = TransferProtocol.encodeFields("f1", file.length().toString(), "")
            )
        )
        // Send one partial chunk then abruptly drop socket!
        val partialChunk = ByteArrayOutputStream().apply {
            DataOutputStream(this).apply {
                val idBytes = "f1".toByteArray()
                writeInt(idBytes.size); write(idBytes)
                writeLong(0L)
                writeInt(4096); write(ByteArray(4096) { 9 })
                flush()
            }
        }.toByteArray()
        TransferProtocol.writeFrame(
            out,
            ProtocolFrame(
                type = ProtocolMessageType.FILE_CHUNK,
                deviceId = "send",
                sessionId = "sess_dc",
                requestId = "tr_dc",
                payload = partialChunk
            )
        )
        clientSocket.close()

        val result = receiverDeferred.await() as TransferSessionState.Failed
        assertEquals(TransferErrorCode.DISCONNECTED, result.errorCode)
        assertFalse(File(receiverDir, file.name).exists())
        assertTrue(noTempFilesLeft(receiverDir))
        serverSocket.close()
    }

    @Test
    fun `detects SHA-256 mismatch and deletes unverified temp file`() = runBlocking<Unit> {
        val file = File(senderDir, "rusak.txt").apply { writeText("data asli") }
        val wrongHash = "a".repeat(64)
        val selected = listOf(
            SelectedLocalFile("h1", file.absolutePath, file.name, file.length(), "text/plain")
        )

        val (senderState, receiverState) = runTransferPair(
            selectedFiles = selected,
            precomputedSha = mapOf("h1" to wrongHash)
        )

        val failedSender = senderState as TransferSessionState.Failed
        val failedReceiver = receiverState as TransferSessionState.Failed
        assertEquals(TransferErrorCode.SHA256_MISMATCH, failedSender.errorCode)
        assertEquals(TransferErrorCode.SHA256_MISMATCH, failedReceiver.errorCode)
        assertFalse(File(receiverDir, file.name).exists())
        assertTrue(noTempFilesLeft(receiverDir))
    }

    @Test
    fun `blocks path traversal manifest frame on receiver without writing any file`() = runBlocking<Unit> {
        val (clientSocket, serverSocket) = createSocketPair()
        val writer = LocalDirectoryStorageTarget(receiverDir, availableBytesProvider = { 50_000_000L })
        val engine = FileTransferEngine()

        // Hand-craft malicious raw manifest bytes bypassing client sanitizer
        val maliciousPayload = ByteArrayOutputStream().apply {
            DataOutputStream(this).apply {
                fun w(s: String) { val b = s.toByteArray(); writeInt(b.size); write(b) }
                w("tr_evil"); w("sess_evil"); writeInt(1)
                w("f1"); w("../../pwned.txt"); writeLong(5L)
                w("text/plain"); w(""); w("")
                flush()
            }
        }.toByteArray()

        val receiverDeferred = async(Dispatchers.IO) {
            val frame = TransferProtocol.readFrame(serverSocket.getInputStream())
            engine.receiveTransfer(
                manifestFrame = frame,
                input = serverSocket.getInputStream(),
                output = serverSocket.getOutputStream(),
                localDeviceId = "recv",
                sessionId = "sess_evil",
                peerName = "Attacker",
                storageWriter = writer,
                cancellationManager = TransferCancellationManager(),
                onRequestApproval = { error("Should never prompt user for path traversal manifest") },
                onStateChanged = {}
            )
        }

        TransferProtocol.writeFrame(
            clientSocket.getOutputStream(),
            ProtocolFrame(
                type = ProtocolMessageType.TRANSFER_MANIFEST,
                deviceId = "evil",
                sessionId = "sess_evil",
                requestId = "tr_evil",
                payload = maliciousPayload
            )
        )

        val response = TransferProtocol.readFrame(clientSocket.getInputStream())
        assertEquals(ProtocolMessageType.TRANSFER_REJECT, response.type)
        val receiverState = receiverDeferred.await() as TransferSessionState.Failed
        assertEquals(TransferErrorCode.PATH_TRAVERSAL_BLOCKED, receiverState.errorCode)
        assertFalse(File(tempRoot.parentFile, "pwned.txt").exists())
        assertTrue(noTempFilesLeft(receiverDir))

        clientSocket.close()
        serverSocket.close()
    }

    @Test
    fun `rejects out-of-order corrupted chunk and deletes temp file`() = runBlocking<Unit> {
        val (clientSocket, serverSocket) = createSocketPair()
        val manifest = TransferManifest(
            transferId = "tr_corrupt",
            sessionId = "sess_corrupt",
            files = listOf(TransferFileEntry("f1", "uji.bin", 10L, "application/octet-stream"))
        )
        val writer = LocalDirectoryStorageTarget(receiverDir, availableBytesProvider = { 50_000_000L })
        val engine = FileTransferEngine(config = TransferConfig(minFreeSpaceHeadroomBytes = 1024L))

        val receiverDeferred = async(Dispatchers.IO) {
            val frame = TransferProtocol.readFrame(serverSocket.getInputStream())
            engine.receiveTransfer(
                manifestFrame = frame,
                input = serverSocket.getInputStream(),
                output = serverSocket.getOutputStream(),
                localDeviceId = "recv",
                sessionId = "sess_corrupt",
                peerName = "Sender",
                storageWriter = writer,
                cancellationManager = TransferCancellationManager(),
                onRequestApproval = { TransferApprovalDecision(true) },
                onStateChanged = {}
            )
        }

        val out = clientSocket.getOutputStream()
        TransferProtocol.writeFrame(
            out,
            ProtocolFrame(
                type = ProtocolMessageType.TRANSFER_MANIFEST,
                deviceId = "send",
                sessionId = "sess_corrupt",
                requestId = "tr_corrupt",
                payload = TransferManifestCodec.encode(manifest)
            )
        )
        assertEquals(ProtocolMessageType.TRANSFER_APPROVE, TransferProtocol.readFrame(clientSocket.getInputStream()).type)
        TransferProtocol.writeFrame(
            out,
            ProtocolFrame(
                type = ProtocolMessageType.FILE_START,
                deviceId = "send",
                sessionId = "sess_corrupt",
                requestId = "tr_corrupt",
                payload = TransferProtocol.encodeFields("f1", "10", "")
            )
        )
        // Send wrong chunk index (5 instead of 0)
        val badChunk = ByteArrayOutputStream().apply {
            DataOutputStream(this).apply {
                val idBytes = "f1".toByteArray()
                writeInt(idBytes.size); write(idBytes)
                writeLong(5L)
                writeInt(10); write(ByteArray(10))
                flush()
            }
        }.toByteArray()
        TransferProtocol.writeFrame(
            out,
            ProtocolFrame(
                type = ProtocolMessageType.FILE_CHUNK,
                deviceId = "send",
                sessionId = "sess_corrupt",
                requestId = "tr_corrupt",
                payload = badChunk
            )
        )

        val err = TransferProtocol.readFrame(clientSocket.getInputStream())
        assertEquals(ProtocolMessageType.FILE_ERROR, err.type)
        val receiverState = receiverDeferred.await() as TransferSessionState.Failed
        assertEquals(TransferErrorCode.PROTOCOL_ERROR, receiverState.errorCode)
        assertFalse(File(receiverDir, "uji.bin").exists())
        assertTrue(noTempFilesLeft(receiverDir))

        clientSocket.close()
        serverSocket.close()
    }
}

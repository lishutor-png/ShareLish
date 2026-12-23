package com.example

import com.example.core.common.AppDispatchers
import com.example.core.diagnostics.DebugCrashRecorder
import com.example.core.diagnostics.DiagnosticCategory
import com.example.core.diagnostics.ShareLishDiagnostics
import com.example.core.network.tcp.ActiveConnectionSession
import com.example.core.network.tcp.ConnectionSessionManager
import com.example.core.network.tcp.ConnectionState
import com.example.core.network.tcp.ProtocolFrame
import com.example.core.network.tcp.ProtocolMessageType
import com.example.core.network.tcp.SessionChannelListener
import com.example.core.network.tcp.TcpClientManager
import com.example.core.network.tcp.TcpServerManager
import com.example.core.network.tcp.TcpServerState
import com.example.core.network.tcp.TransferProtocol
import com.example.core.security.SessionAuthenticator
import com.example.core.storage.FileCommitResult
import com.example.core.storage.FileStreamWriter
import com.example.core.storage.StagedFileWriteHandle
import com.example.core.transfer.AndroidTransferServiceController
import com.example.core.transfer.DuplicateFilePolicy
import com.example.core.transfer.FileTransferEngine
import com.example.core.transfer.ShareLishTransferService
import com.example.core.transfer.TransferApprovalDecision
import com.example.core.transfer.TransferCancellationManager
import com.example.core.transfer.TransferErrorCode
import com.example.core.transfer.TransferFileEntry
import com.example.core.transfer.TransferManifest
import com.example.core.transfer.TransferManifestCodec
import com.example.core.transfer.TransferSessionState
import com.example.domain.model.StorageFolderOption
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ReceiverCrashHardeningTest {

    @Test
    fun `01 downloads storage folder uses singular Download matching MediaStore requirement`() {
        assertEquals("Download/ShareLish", StorageFolderOption.DOWNLOADS.relativeDisplayPath)
        assertEquals("Documents/ShareLish", StorageFolderOption.DOCUMENTS.relativeDisplayPath)
    }

    @Test
    fun `02 debug crash recorder sanitizes stack trace persists across instances and clears cleanly`() {
        val tempDir = Files.createTempDirectory("sharelish_crash_test").toFile()
        try {
            val crashFile = File(tempDir, DebugCrashRecorder.CRASH_FILE_NAME)
            val recorder = DebugCrashRecorder(enabled = true, crashFile = crashFile, clock = { 1_700_000_000_000L })

            val secretException = IllegalArgumentException(
                "Primary directory Downloads failed from 192.168.43.1:50505 token=SUPERSECRETKEY123 port=44444 " +
                    "sha=${"f".repeat(64)} -----BEGIN PRIVATE KEY-----MIIB-----END PRIVATE KEY-----"
            )
            recorder.saveCrashReport(
                component = "FileTransferEngine.receive",
                threadName = "DefaultDispatcher-worker-1",
                throwable = secretException
            )

            assertTrue(crashFile.exists())
            // Reload from a brand-new recorder instance simulating app restart after process death.
            val reloadedRecorder = DebugCrashRecorder(enabled = true, crashFile = crashFile)
            val saved = reloadedRecorder.loadSavedCrashReport()
            assertNotNull(saved)
            requireNotNull(saved)
            assertTrue(saved.contains("exception=java.lang.IllegalArgumentException"))
            assertTrue(saved.contains("component=FileTransferEngine.receive"))
            assertTrue(saved.contains("stack_trace:"))
            assertFalse("IP must be redacted: $saved", saved.contains("192.168.43.1"))
            assertFalse("Port must be redacted: $saved", saved.contains("50505"))
            assertFalse("Explicit port must be redacted: $saved", saved.contains("44444"))
            assertFalse("Token must be redacted: $saved", saved.contains("SUPERSECRETKEY123"))
            assertFalse("PEM must be redacted: $saved", saved.contains("MIIB"))
            assertFalse("Long hex must be redacted: $saved", saved.contains("f".repeat(24)))

            ShareLishDiagnostics.clear()
            ShareLishDiagnostics.attachCrashRecorder(reloadedRecorder)
            assertTrue(ShareLishDiagnostics.hasSavedCrash.value)
            val exported = ShareLishDiagnostics.exportReport(appVersion = "1.0.0", sdkInt = 36, deviceLabel = "Test")
            assertTrue(exported.contains("has_saved_crash=true"))
            assertTrue(exported.contains("LAST_SAVED_CRASH"))
            assertTrue(exported.contains("IllegalArgumentException"))
            assertTrue(ShareLishDiagnostics.snapshot().any { it.category == DiagnosticCategory.CRASH })

            ShareLishDiagnostics.clear()
            assertFalse(ShareLishDiagnostics.hasSavedCrash.value)
            assertNull(reloadedRecorder.loadSavedCrashReport())
            assertFalse(crashFile.exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `03 release mode debug crash recorder is strictly a no-op`() {
        val tempDir = Files.createTempDirectory("sharelish_crash_release").toFile()
        try {
            val crashFile = File(tempDir, DebugCrashRecorder.CRASH_FILE_NAME)
            val recorder = DebugCrashRecorder(enabled = false, crashFile = crashFile)
            assertEquals("", recorder.saveCrashReport("Test", "main", RuntimeException("boom")))
            assertFalse(crashFile.exists())
            assertNull(recorder.loadSavedCrashReport())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `04 receiveTransfer handles MediaStore IllegalArgumentException from openStagedFile without crashing`() =
        runBlocking {
            val manifest = TransferManifest(
                transferId = "tx_media_err",
                sessionId = "sess_1",
                files = listOf(
                    TransferFileEntry(
                        fileId = "f1",
                        fileName = "photo.jpg",
                        sizeBytes = 4L,
                        mimeType = "image/jpeg",
                        expectedSha256 = ""
                    )
                )
            )
            val manifestFrame = ProtocolFrame(
                type = ProtocolMessageType.TRANSFER_MANIFEST,
                deviceId = "sender_1",
                sessionId = "sess_1",
                requestId = manifest.transferId,
                payload = TransferManifestCodec.encode(manifest)
            )
            val incomingFrames = ByteArrayOutputStream().apply {
                TransferProtocol.writeFrame(
                    this,
                    ProtocolFrame(
                        type = ProtocolMessageType.FILE_START,
                        deviceId = "sender_1",
                        sessionId = "sess_1",
                        requestId = manifest.transferId,
                        payload = TransferProtocol.encodeFields("f1", "4", "")
                    )
                )
            }.toByteArray()

            val failingWriter = object : FileStreamWriter {
                override fun getAvailableBytes(): Long = 100L * 1024L * 1024L
                override fun fileExists(safeFileName: String): Boolean = false
                override fun storageLabel(): String = "Download/ShareLish"
                override fun openStagedFile(
                    transferId: String,
                    fileId: String,
                    rawFileName: String,
                    expectedSizeBytes: Long,
                    mimeType: String,
                    duplicatePolicy: DuplicateFilePolicy,
                    bufferSizeBytes: Int
                ): StagedFileWriteHandle {
                    throw IllegalArgumentException("Primary directory Downloads not allowed")
                }
            }

            val engine = FileTransferEngine()
            val out = ByteArrayOutputStream()
            val result = engine.receiveTransfer(
                manifestFrame = manifestFrame,
                input = ByteArrayInputStream(incomingFrames),
                output = out,
                localDeviceId = "recv_1",
                sessionId = "sess_1",
                peerName = "HP Pengirim",
                storageWriter = failingWriter,
                cancellationManager = TransferCancellationManager(),
                onRequestApproval = { TransferApprovalDecision(approved = true) },
                onStateChanged = {}
            )

            assertTrue("Expected Failed state, got $result", result is TransferSessionState.Failed)
            val failed = result as TransferSessionState.Failed
            assertEquals(TransferErrorCode.IO_ERROR, failed.errorCode)
            assertTrue(failed.message.contains("IllegalArgumentException"))
        }

    @Test
    fun `05 receiveTransfer handles runtime exception on commit and aborts staged handle`() =
        runBlocking {
            val payloadBytes = "test".toByteArray()
            val shaHex = com.example.core.storage.FileIntegrityVerifier().computeChunkSha256Hex(payloadBytes)
            val manifest = TransferManifest(
                transferId = "tx_commit_err",
                sessionId = "sess_2",
                files = listOf(
                    TransferFileEntry(
                        fileId = "f1",
                        fileName = "doc.txt",
                        sizeBytes = payloadBytes.size.toLong(),
                        mimeType = "text/plain",
                        expectedSha256 = shaHex
                    )
                )
            )
            val manifestFrame = ProtocolFrame(
                type = ProtocolMessageType.TRANSFER_MANIFEST,
                deviceId = "sender_1",
                sessionId = "sess_2",
                requestId = manifest.transferId,
                payload = TransferManifestCodec.encode(manifest)
            )
            val incomingFrames = ByteArrayOutputStream().apply {
                TransferProtocol.writeFrame(
                    this,
                    ProtocolFrame(
                        type = ProtocolMessageType.FILE_START,
                        deviceId = "sender_1",
                        sessionId = "sess_2",
                        requestId = manifest.transferId,
                        payload = TransferProtocol.encodeFields("f1", payloadBytes.size.toString(), shaHex)
                    )
                )
                val chunkPayload = ByteArrayOutputStream().also { out ->
                    val dataOut = java.io.DataOutputStream(out)
                    val idBytes = "f1".toByteArray()
                    dataOut.writeInt(idBytes.size)
                    dataOut.write(idBytes)
                    dataOut.writeLong(0L)
                    dataOut.writeInt(payloadBytes.size)
                    dataOut.write(payloadBytes)
                    dataOut.flush()
                }.toByteArray()
                TransferProtocol.writeFrame(
                    this,
                    ProtocolFrame(
                        type = ProtocolMessageType.FILE_CHUNK,
                        deviceId = "sender_1",
                        sessionId = "sess_2",
                        requestId = manifest.transferId,
                        payload = chunkPayload
                    )
                )
                TransferProtocol.writeFrame(
                    this,
                    ProtocolFrame(
                        type = ProtocolMessageType.FILE_END,
                        deviceId = "sender_1",
                        sessionId = "sess_2",
                        requestId = manifest.transferId,
                        payload = TransferProtocol.encodeFields("f1", payloadBytes.size.toString(), shaHex)
                    )
                )
            }.toByteArray()

            val aborted = AtomicBoolean(false)
            val commitFailWriter = object : FileStreamWriter {
                override fun getAvailableBytes(): Long = 100L * 1024L * 1024L
                override fun fileExists(safeFileName: String): Boolean = false
                override fun storageLabel(): String = "Download/ShareLish"
                override fun openStagedFile(
                    transferId: String,
                    fileId: String,
                    rawFileName: String,
                    expectedSizeBytes: Long,
                    mimeType: String,
                    duplicatePolicy: DuplicateFilePolicy,
                    bufferSizeBytes: Int
                ): StagedFileWriteHandle = object : StagedFileWriteHandle {
                    override val plannedDisplayName: String = "doc.txt"
                    override val tempIdentifier: String = "tmp"
                    override fun writeChunk(buffer: ByteArray, offset: Int, length: Int) = Unit
                    override fun flushAndSync() = Unit
                    override fun commit(): FileCommitResult {
                        throw IllegalStateException("MediaStore provider unavailable")
                    }
                    override fun abort() {
                        aborted.set(true)
                    }
                    override fun close() = Unit
                }
            }

            val result = FileTransferEngine().receiveTransfer(
                manifestFrame = manifestFrame,
                input = ByteArrayInputStream(incomingFrames),
                output = ByteArrayOutputStream(),
                localDeviceId = "recv_1",
                sessionId = "sess_2",
                peerName = "HP Pengirim",
                storageWriter = commitFailWriter,
                cancellationManager = TransferCancellationManager(),
                onRequestApproval = { TransferApprovalDecision(approved = true) },
                onStateChanged = {}
            )

            assertTrue("Staged handle must be aborted on commit failure", aborted.get())
            assertTrue(result is TransferSessionState.Failed)
            assertEquals(TransferErrorCode.IO_ERROR, (result as TransferSessionState.Failed).errorCode)
        }

    @Test
    fun `06 receiveTransfer tolerates malformed FILE_ERROR payload without crashing`() =
        runBlocking {
            val manifest = TransferManifest(
                transferId = "tx_bad_err",
                sessionId = "sess_3",
                files = listOf(
                    TransferFileEntry("f1", "a.bin", 10L, "application/octet-stream", "")
                )
            )
            val manifestFrame = ProtocolFrame(
                type = ProtocolMessageType.TRANSFER_MANIFEST,
                deviceId = "sender_1",
                sessionId = "sess_3",
                requestId = manifest.transferId,
                payload = TransferManifestCodec.encode(manifest)
            )
            val incomingFrames = ByteArrayOutputStream().apply {
                TransferProtocol.writeFrame(
                    this,
                    ProtocolFrame(
                        type = ProtocolMessageType.FILE_ERROR,
                        deviceId = "sender_1",
                        sessionId = "sess_3",
                        requestId = manifest.transferId,
                        payload = byteArrayOf(0, 0, 0, 1) // truncated invalid payload
                    )
                )
            }.toByteArray()

            val noopWriter = object : FileStreamWriter {
                override fun getAvailableBytes(): Long = 100L * 1024L * 1024L
                override fun fileExists(safeFileName: String): Boolean = false
                override fun storageLabel(): String = "Download/ShareLish"
                override fun openStagedFile(
                    transferId: String,
                    fileId: String,
                    rawFileName: String,
                    expectedSizeBytes: Long,
                    mimeType: String,
                    duplicatePolicy: DuplicateFilePolicy,
                    bufferSizeBytes: Int
                ): StagedFileWriteHandle = error("Should not be called")
            }

            val result = FileTransferEngine().receiveTransfer(
                manifestFrame = manifestFrame,
                input = ByteArrayInputStream(incomingFrames),
                output = ByteArrayOutputStream(),
                localDeviceId = "recv_1",
                sessionId = "sess_3",
                peerName = "HP Pengirim",
                storageWriter = noopWriter,
                cancellationManager = TransferCancellationManager(),
                onRequestApproval = { TransferApprovalDecision(approved = true) },
                onStateChanged = {}
            )

            assertTrue(result is TransferSessionState.Failed)
            assertEquals(TransferErrorCode.SOURCE_UNREADABLE, (result as TransferSessionState.Failed).errorCode)
        }

    @Test
    fun `07 TcpServerManager recovers cleanly when listener throws right after approval`() =
        runBlocking {
            val testDispatchers = object : AppDispatchers {
                override val io = Dispatchers.IO
                override val default = Dispatchers.Default
                override val main = Dispatchers.Default
            }
            val serverSessionManager = ConnectionSessionManager()
            val clientSessionManager = ConnectionSessionManager()
            val auth = SessionAuthenticator()
            val handoffCalled = AtomicBoolean(false)

            val server = TcpServerManager(
                sessionManager = serverSessionManager,
                authenticator = auth,
                dispatchers = testDispatchers,
                sessionChannelListener = object : SessionChannelListener {
                    override suspend fun onSessionEstablished(
                        socket: Socket,
                        session: ActiveConnectionSession,
                        localDeviceId: String,
                        generation: Long
                    ) {
                        handoffCalled.set(true)
                        throw IllegalStateException("Simulated receiver crash after AUTH_OK")
                    }
                }
            )
            val client = TcpClientManager(
                sessionManager = clientSessionManager,
                authenticator = auth,
                dispatchers = testDispatchers
            )

            val port = server.startServer("recv_id", "Receiver").getOrThrow()
            try {
                // Trigger connection in background, auto-approve on receiver
                val job = launch(Dispatchers.IO) {
                    client.connect(
                        hostAddress = "127.0.0.1",
                        port = port,
                        peerDeviceId = "recv_id",
                        peerDisplayName = "Receiver",
                        localDeviceId = "send_id",
                        localDisplayName = "Sender"
                    )
                }
                var approved = false
                repeat(40) {
                    val req = serverSessionManager.incomingRequest.value
                    if (req != null && !approved) {
                        approved = serverSessionManager.respondToIncomingRequest(req.sessionId, true)
                    }
                    if (handoffCalled.get()) return@repeat
                    delay(50)
                }
                assertTrue("Server should have reached onSessionEstablished", handoffCalled.get())
                delay(150)
                assertTrue("Server must remain Listening after failing session", server.serverState.value is TcpServerState.Listening)
                assertTrue(
                    "Session state should cleanly become Disconnected",
                    serverSessionManager.connectionState.value is ConnectionState.Disconnected
                )
                job.cancel()
            } finally {
                client.shutdown()
                server.shutdown()
            }
        }

    @Test
    fun `08 AndroidTransferServiceController defers stop until foreground promotion finishes`() {
        val context = RuntimeEnvironment.getApplication()
        val controller = AndroidTransferServiceController(context)

        controller.startForActiveTransfer()
        assertTrue(controller.isPendingForegroundStart())
        assertTrue(controller.isServiceActive.value)

        // Calling stopWhenIdle() before ShareLishTransferService calls startForeground()
        // must NOT prematurely clear the pending foreground handshake.
        controller.stopWhenIdle()
        assertTrue(controller.isPendingForegroundStart())
        assertTrue(controller.consumePendingStop())

        // Once the service confirms foreground promotion, stopWhenIdle() proceeds normally.
        controller.markForegroundPromoted(true)
        assertFalse(controller.isPendingForegroundStart())
        controller.stopWhenIdle()
        assertFalse(controller.isServiceActive.value)

        // Sanity-check ACTION_STOP_IF_IDLE on Robolectric service stops cleanly.
        val serviceCtrl = Robolectric.buildService(ShareLishTransferService::class.java).create()
        val service = serviceCtrl.get()
        val stopIntent = android.content.Intent(context, ShareLishTransferService::class.java).apply {
            action = ShareLishTransferService.ACTION_STOP_IF_IDLE
        }
        serviceCtrl.withIntent(stopIntent).startCommand(0, 1)
        assertTrue(shadowOf(service).isStoppedBySelf)
        serviceCtrl.destroy()
    }
}

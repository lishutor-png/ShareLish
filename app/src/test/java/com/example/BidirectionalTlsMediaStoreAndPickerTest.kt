package com.example

import android.content.ClipData
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.test.core.app.ApplicationProvider
import com.example.core.common.AppDispatchers
import com.example.core.common.AppResult
import com.example.core.common.DeviceInfoProvider
import com.example.core.diagnostics.ShareLishDiagnostics
import com.example.core.network.tcp.ConnectionSessionManager
import com.example.core.network.tcp.ConnectionState
import com.example.core.network.tcp.FrameWriteBuffer
import com.example.core.network.tcp.ProtocolFrame
import com.example.core.network.tcp.ProtocolMessageType
import com.example.core.network.tcp.TcpClientManager
import com.example.core.network.tcp.TcpServerManager
import com.example.core.network.tcp.TransferProtocol
import com.example.core.security.DeviceCertificateIdentity
import com.example.core.security.DeviceCertificateIdentityProvider
import com.example.core.security.InMemoryTrustedPeerStore
import com.example.core.security.MutualTlsTransportConfig
import com.example.core.security.PeerTrustStatus
import com.example.core.security.X509CertificateBuilder
import com.example.core.storage.AndroidShareLishStorageTarget
import com.example.core.storage.FileCommitResult
import com.example.core.storage.FileIntegrityVerifier
import com.example.core.storage.FileStreamWriter
import com.example.core.storage.MediaStorePublishException
import com.example.core.storage.StagedFileWriteHandle
import com.example.core.transfer.DuplicateFilePolicy
import com.example.core.transfer.FilePickerIntents
import com.example.core.transfer.FileTransferEngine
import com.example.core.transfer.TransferApprovalDecision
import com.example.core.transfer.TransferCancellationManager
import com.example.core.transfer.TransferErrorCode
import com.example.core.transfer.TransferFileEntry
import com.example.core.transfer.TransferManifest
import com.example.core.transfer.TransferManifestCodec
import com.example.core.transfer.TransferSessionState
import com.example.data.local.PreferencesDataSource
import com.example.data.local.StoredPreferences
import com.example.data.repository.DefaultSettingsRepository
import com.example.domain.model.FilePickerMode
import com.example.domain.model.StorageFolderOption
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = android.app.Application::class)
class BidirectionalTlsMediaStoreAndPickerTest {

    private lateinit var context: Context

    private val ioDispatchers = object : AppDispatchers {
        override val io: CoroutineDispatcher = Dispatchers.IO
        override val default: CoroutineDispatcher = Dispatchers.Default
        override val main: CoroutineDispatcher = Dispatchers.Unconfined
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        ShareLishDiagnostics.clear()
    }

    private fun fixedProvider(identity: DeviceCertificateIdentity) =
        object : DeviceCertificateIdentityProvider {
            override fun getOrCreateIdentity(deviceId: String): DeviceCertificateIdentity = identity
        }

    private suspend fun <T> awaitState(
        flow: StateFlow<T>,
        timeoutMs: Long = 6_000L,
        predicate: (T) -> Boolean
    ): T = withTimeout(timeoutMs) {
        flow.first { predicate(it) }
    }

    @Test
    fun `bidirectional mutual TLS works HP1 to HP3 then reversed HP3 to HP1 without repeated SAS`() =
        runBlocking<Unit> {
            val hp1Id = X509CertificateBuilder.generateEcIdentity("ShareLish-hp1")
            val hp3Id = X509CertificateBuilder.generateEcIdentity("ShareLish-hp3")
            val hp1Trust = InMemoryTrustedPeerStore()
            val hp3Trust = InMemoryTrustedPeerStore()

            val hp1Tls = MutualTlsTransportConfig(fixedProvider(hp1Id), hp1Trust)
            val hp3Tls = MutualTlsTransportConfig(fixedProvider(hp3Id), hp3Trust)

            // Direction 1: HP1 (client/sender) -> HP3 (server/receiver)
            val hp3ServerSessions = ConnectionSessionManager()
            val hp1ClientSessions = ConnectionSessionManager()
            val hp3Server = TcpServerManager(hp3ServerSessions, dispatchers = ioDispatchers, transportSecurity = hp3Tls)
            val hp1Client = TcpClientManager(hp1ClientSessions, dispatchers = ioDispatchers, transportSecurity = hp1Tls)

            try {
                val portHp3 = hp3Server.startServer("hp3_dev", "Oppo A58").getOrThrow()
                hp1Client.connect("127.0.0.1", portHp3, "hp3_dev", "Oppo A58", "hp1_dev", "Poco M4 Pro")

                val recvVerify = awaitState(hp3ServerSessions.connectionState) {
                    it is ConnectionState.AwaitingCodeVerification
                } as ConnectionState.AwaitingCodeVerification
                assertTrue(hp3ServerSessions.respondToVerificationCode(recvVerify.sessionId, approved = true))

                val sendVerify = awaitState(hp1ClientSessions.connectionState) {
                    it is ConnectionState.AwaitingCodeVerification
                } as ConnectionState.AwaitingCodeVerification
                assertEquals(recvVerify.verificationCode, sendVerify.verificationCode)
                assertTrue(hp1ClientSessions.respondToVerificationCode(sendVerify.sessionId, approved = true))

                awaitState(hp3ServerSessions.connectionState) { it is ConnectionState.Connected }
                awaitState(hp1ClientSessions.connectionState) { it is ConnectionState.Connected }

                assertEquals(PeerTrustStatus.TRUSTED, hp3Trust.checkTrust("hp1_dev", hp1Id.fingerprintSha256))
                assertEquals(PeerTrustStatus.TRUSTED, hp1Trust.checkTrust("hp3_dev", hp3Id.fingerprintSha256))

                hp1Client.disconnectCurrent(sendByeFrame = true)
                awaitState(hp1ClientSessions.connectionState) { it is ConnectionState.Disconnected }
                awaitState(hp3ServerSessions.connectionState) { it is ConnectionState.Disconnected }
            } finally {
                hp1Client.disconnectCurrent(sendByeFrame = false)
                hp3Server.stopServer()
            }

            // Direction 2 (REVERSED): HP3 (client/sender) -> HP1 (server/receiver)
            val hp1ServerSessions = ConnectionSessionManager()
            val hp3ClientSessions = ConnectionSessionManager()
            val hp1Server = TcpServerManager(hp1ServerSessions, dispatchers = ioDispatchers, transportSecurity = hp1Tls)
            val hp3Client = TcpClientManager(hp3ClientSessions, dispatchers = ioDispatchers, transportSecurity = hp3Tls)

            try {
                val portHp1 = hp1Server.startServer("hp1_dev", "Poco M4 Pro").getOrThrow()
                hp3Client.connect("127.0.0.1", portHp1, "hp1_dev", "Poco M4 Pro", "hp3_dev", "Oppo A58")

                // Already pinned symmetrically -> MUST skip SAS and go straight to AwaitingApproval
                val approval = awaitState(hp1ServerSessions.connectionState) {
                    it is ConnectionState.AwaitingApproval
                } as ConnectionState.AwaitingApproval
                assertTrue(hp1ServerSessions.respondToIncomingRequest(approval.sessionId, approved = true))

                val srvConn = awaitState(hp1ServerSessions.connectionState) {
                    it is ConnectionState.Connected
                } as ConnectionState.Connected
                val cliConn = awaitState(hp3ClientSessions.connectionState) {
                    it is ConnectionState.Connected
                } as ConnectionState.Connected

                assertTrue(srvConn.session.isTlsEncrypted)
                assertTrue(cliConn.session.isTlsEncrypted)
                assertEquals(srvConn.session.tlsProtocol, cliConn.session.tlsProtocol)

                val report = ShareLishDiagnostics.exportReport()
                assertTrue("Expected SRV_TLS_HANDSHAKE_OK in diagnostics", report.contains("SRV_TLS_HANDSHAKE_OK"))
                assertTrue("Expected CLI_TLS_HANDSHAKE_OK in diagnostics", report.contains("CLI_TLS_HANDSHAKE_OK"))
            } finally {
                hp3Client.disconnectCurrent(sendByeFrame = false)
                hp1Server.stopServer()
            }
        }

    @Test
    fun `sanitizePeerHostForSni and selectStrongCipherSuites enforce safe TLS params`() {
        assertNull(MutualTlsTransportConfig.sanitizePeerHostForSni("192.168.1.45"))
        assertNull(MutualTlsTransportConfig.sanitizePeerHostForSni("127.0.0.1"))
        assertNull(MutualTlsTransportConfig.sanitizePeerHostForSni("fe80::1%wlan0"))
        assertNull(MutualTlsTransportConfig.sanitizePeerHostForSni("[fe80::1%wlan0]"))
        assertNull(MutualTlsTransportConfig.sanitizePeerHostForSni("   "))
        assertEquals("sharelish.local", MutualTlsTransportConfig.sanitizePeerHostForSni("sharelish.local"))

        val supported = arrayOf(
            "TLS_AES_128_GCM_SHA256",
            "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256",
            "TLS_PSK_WITH_AES_128_GCM_SHA256",
            "TLS_EMPTY_RENEGOTIATION_INFO_SCSV",
            "TLS_RSA_WITH_RC4_128_SHA",
            "TLS_SRP_SHA_WITH_AES_128_CBC_SHA",
            "TLS_KRB5_WITH_3DES_EDE_CBC_SHA"
        )
        val defaults = arrayOf(
            "TLS_AES_128_GCM_SHA256",
            "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256",
            "TLS_EMPTY_RENEGOTIATION_INFO_SCSV"
        )
        val selected = MutualTlsTransportConfig.selectStrongCipherSuites(supported, defaults).toList()
        assertEquals(
            listOf("TLS_AES_128_GCM_SHA256", "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256"),
            selected
        )
    }

    @Test
    fun `FileTransferEngine reports MediaStorePublishException as IO_ERROR not DISCONNECTED`() =
        runBlocking<Unit> {
            val payload = "hello sharelish".toByteArray(StandardCharsets.UTF_8)
            val expectedSha = FileIntegrityVerifier().computeChunkSha256Hex(payload)
            val manifest = TransferManifest(
                transferId = "tr_pub_err",
                sessionId = "sess1",
                files = listOf(
                    TransferFileEntry(
                        fileId = "f1",
                        fileName = "photo.jpg",
                        sizeBytes = payload.size.toLong(),
                        mimeType = "image/jpeg",
                        expectedSha256 = expectedSha
                    )
                )
            )
            val manifestFrame = ProtocolFrame(
                type = ProtocolMessageType.TRANSFER_MANIFEST,
                deviceId = "hp1",
                sessionId = "sess1",
                requestId = manifest.transferId,
                payload = TransferManifestCodec.encode(manifest)
            )

            // Craft sender frames: FILE_START -> FILE_CHUNK -> FILE_END
            val incomingBytes = ByteArrayOutputStream().apply {
                TransferProtocol.writeFrame(
                    this,
                    ProtocolFrame(
                        type = ProtocolMessageType.FILE_START,
                        deviceId = "hp1",
                        sessionId = "sess1",
                        requestId = manifest.transferId,
                        payload = TransferProtocol.encodeFields("f1", payload.size.toString(), expectedSha)
                    )
                )
                FrameWriteBuffer().writeFileChunkFrame(
                    output = this,
                    deviceIdBytes = "hp1".toByteArray(StandardCharsets.UTF_8),
                    sessionIdBytes = "sess1".toByteArray(StandardCharsets.UTF_8),
                    requestIdBytes = manifest.transferId.toByteArray(StandardCharsets.UTF_8),
                    fileIdBytes = "f1".toByteArray(StandardCharsets.UTF_8),
                    chunkIndex = 0,
                    data = payload,
                    dataLength = payload.size,
                    flush = true
                )
                TransferProtocol.writeFrame(
                    this,
                    ProtocolFrame(
                        type = ProtocolMessageType.FILE_END,
                        deviceId = "hp1",
                        sessionId = "sess1",
                        requestId = manifest.transferId,
                        payload = TransferProtocol.encodeFields("f1", payload.size.toString(), expectedSha)
                    )
                )
            }.toByteArray()

            val outgoingBytes = ByteArrayOutputStream()
            val failingWriter = object : FileStreamWriter {
                override fun storageLabel(): String = "Download/ShareLish"
                override fun getAvailableBytes(): Long = 100L * 1024L * 1024L
                override fun fileExists(safeFileName: String): Boolean = false
                override fun openStagedFile(
                    transferId: String,
                    fileId: String,
                    rawFileName: String,
                    expectedSizeBytes: Long,
                    mimeType: String,
                    duplicatePolicy: DuplicateFilePolicy,
                    bufferSizeBytes: Int
                ): StagedFileWriteHandle = object : StagedFileWriteHandle {
                    override val plannedDisplayName: String = rawFileName
                    override val tempIdentifier: String = "temp://f1"
                    override fun writeChunk(buffer: ByteArray, offset: Int, length: Int) = Unit
                    override fun flushAndSync() = Unit
                    override fun commit(): FileCommitResult {
                        throw MediaStorePublishException("Gagal memublikasikan file ke Download/ShareLish.")
                    }
                    override fun abort() = Unit
                    override fun close() = Unit
                }
            }

            val engine = FileTransferEngine()
            val result = engine.receiveTransfer(
                manifestFrame = manifestFrame,
                input = ByteArrayInputStream(incomingBytes),
                output = outgoingBytes,
                localDeviceId = "hp3",
                sessionId = "sess1",
                peerName = "Poco M4 Pro",
                storageWriter = failingWriter,
                cancellationManager = TransferCancellationManager(),
                onRequestApproval = { TransferApprovalDecision(approved = true) },
                onStateChanged = {}
            )

            assertTrue("Expected Failed state, got $result", result is TransferSessionState.Failed)
            val failed = result as TransferSessionState.Failed
            assertEquals(TransferErrorCode.IO_ERROR, failed.errorCode)
            assertTrue(failed.message.contains("Download/ShareLish"))
            assertTrue(ShareLishDiagnostics.exportReport().contains("STORAGE_PUBLISH_FAILED"))
        }

    @Test
    fun `AndroidShareLishStorageTarget publishes to Download ShareLish with inferred MIME and verifies IS_PENDING`() {
        val provider = VerifyingMediaStoreProvider(context.cacheDir, forcePendingAfterUpdate = false, forceSizeMismatch = false)
        registerMediaStoreProvider(provider)

        val target = AndroidShareLishStorageTarget(
            context = context,
            folderOptionProvider = { StorageFolderOption.DOWNLOADS },
            availableBytesProvider = { 100L * 1024L * 1024L }
        )
        val payload = "jpeg-data-bytes!".toByteArray()
        val handle = target.openStagedFile(
            transferId = "tr_ms_ok",
            fileId = "f1",
            rawFileName = "sample.jpg",
            expectedSizeBytes = payload.size.toLong(),
            mimeType = "application/octet-stream",
            duplicatePolicy = DuplicateFilePolicy.AUTO_RENAME
        )
        handle.writeChunk(payload, 0, payload.size)
        val commitResult = handle.commit()

        assertTrue(commitResult is FileCommitResult.Committed)
        assertEquals("Download/ShareLish/", provider.lastInsertedValues?.getAsString(MediaStore.MediaColumns.RELATIVE_PATH))
        assertEquals("image/jpeg", provider.lastInsertedValues?.getAsString(MediaStore.MediaColumns.MIME_TYPE))
        assertEquals(1, provider.lastInsertedValues?.getAsInteger(MediaStore.MediaColumns.IS_PENDING))
        assertEquals(0, provider.lastUpdatedValues?.getAsInteger(MediaStore.MediaColumns.IS_PENDING))
        assertEquals(0, provider.deletedUris.size)
        assertTrue(ShareLishDiagnostics.exportReport().contains("MEDIASTORE_PUBLISH_OK"))
    }

    @Test
    fun `AndroidShareLishStorageTarget rejects publication if IS_PENDING stays 1 or size mismatches`() {
        val pendingProvider = VerifyingMediaStoreProvider(context.cacheDir, forcePendingAfterUpdate = true, forceSizeMismatch = false)
        registerMediaStoreProvider(pendingProvider)
        val target = AndroidShareLishStorageTarget(
            context = context,
            folderOptionProvider = { StorageFolderOption.DOWNLOADS },
            availableBytesProvider = { 100L * 1024L * 1024L }
        )
        val payload = ByteArray(12) { 0x55 }
        val h1 = target.openStagedFile("tr_ms_p", "f1", "a.bin", payload.size.toLong(), "application/octet-stream", DuplicateFilePolicy.AUTO_RENAME)
        h1.writeChunk(payload, 0, payload.size)
        val err1 = runCatching { h1.commit() }.exceptionOrNull()
        assertTrue(err1 is MediaStorePublishException)
        assertEquals(1, pendingProvider.deletedUris.size)

        val mismatchProvider = VerifyingMediaStoreProvider(context.cacheDir, forcePendingAfterUpdate = false, forceSizeMismatch = true)
        registerMediaStoreProvider(mismatchProvider)
        val h2 = target.openStagedFile("tr_ms_s", "f2", "b.bin", payload.size.toLong(), "application/octet-stream", DuplicateFilePolicy.AUTO_RENAME)
        h2.writeChunk(payload, 0, payload.size)
        val err2 = runCatching { h2.commit() }.exceptionOrNull()
        assertTrue(err2 is MediaStorePublishException)
        assertEquals(1, mismatchProvider.deletedUris.size)
    }

    @Test
    fun `FilePickerMode persists and FilePickerIntents extracts single and multi URIs cleanly`() =
        runBlocking<Unit> {
            val prefsFlow = MutableStateFlow(StoredPreferences())
            val fakePrefs = object : PreferencesDataSource {
                override val preferencesFlow: Flow<StoredPreferences> = prefsFlow
                override suspend fun setCustomDeviceName(name: String) = Unit
                override suspend fun clearCustomDeviceName() = Unit
                override suspend fun setThemeModeKey(key: String) = Unit
                override suspend fun setStorageFolderKey(key: String) = Unit
                override suspend fun setAnonymousDeviceId(id: String) = Unit
                override suspend fun setFilePickerModeKey(key: String) {
                    prefsFlow.value = prefsFlow.value.copy(filePickerModeKey = key)
                }
            }
            val repo = DefaultSettingsRepository(
                preferencesDataSource = fakePrefs,
                deviceInfoProvider = object : DeviceInfoProvider {
                    override fun getDefaultDeviceName(): String = "Test Phone"
                    override fun getAndroidSdkInt(): Int = 36
                }
            )
            assertEquals(FilePickerMode.SYSTEM_DOCUMENT_PICKER, repo.settings.first().filePickerMode)
            assertTrue(repo.updateFilePickerMode(FilePickerMode.APP_CHOOSER) is AppResult.Success)
            assertEquals(FilePickerMode.APP_CHOOSER, repo.settings.first().filePickerMode)

            val chooser = FilePickerIntents.buildFileExplorerChooserIntent("Pilih file")
            assertEquals(Intent.ACTION_CHOOSER, chooser.action)
            @Suppress("DEPRECATION")
            val targetIntent = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
            assertEquals(Intent.ACTION_GET_CONTENT, targetIntent.action)
            assertEquals("*/*", targetIntent.type)
            assertTrue(targetIntent.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false))
            assertNull(targetIntent.`package`)

            val u1 = Uri.parse("content://example.provider/doc/1")
            val u2 = Uri.parse("content://example.provider/doc/2")
            val multiIntent = Intent().apply {
                clipData = ClipData.newRawUri("files", u1).apply {
                    addItem(ClipData.Item(u2))
                    addItem(ClipData.Item(u1)) // duplicate should be deduped
                }
            }
            assertEquals(listOf(u1, u2), FilePickerIntents.extractUrisFromResult(multiIntent))

            val singleIntent = Intent().apply { data = u2 }
            assertEquals(listOf(u2), FilePickerIntents.extractUrisFromResult(singleIntent))
            assertTrue(FilePickerIntents.extractUrisFromResult(null).isEmpty())
        }

    private fun registerMediaStoreProvider(provider: VerifyingMediaStoreProvider) {
        val info = ProviderInfo().apply { authority = MediaStore.AUTHORITY }
        provider.attachInfo(context, info)
        ShadowContentResolver.registerProviderInternal(MediaStore.AUTHORITY, provider)
    }

    private class VerifyingMediaStoreProvider(
        scratchDir: File,
        private val forcePendingAfterUpdate: Boolean,
        private val forceSizeMismatch: Boolean
    ) : ContentProvider() {
        private val backingFile = File(scratchDir, "mediastore_verify_test.bin")
        var lastInsertedValues: ContentValues? = null
        var lastUpdatedValues: ContentValues? = null
        val deletedUris = mutableListOf<Uri>()

        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?
        ): Cursor? {
            if (uri.lastPathSegment?.toLongOrNull() == null) return null
            val cursor = MatrixCursor(
                arrayOf(
                    MediaStore.MediaColumns.IS_PENDING,
                    MediaStore.MediaColumns.SIZE,
                    MediaStore.MediaColumns.DATA
                )
            )
            val pendingVal = if (forcePendingAfterUpdate) 1 else (lastUpdatedValues?.getAsInteger(MediaStore.MediaColumns.IS_PENDING) ?: 1)
            val sizeVal = if (forceSizeMismatch) backingFile.length() + 99L else backingFile.length()
            cursor.addRow(arrayOf(pendingVal, sizeVal, backingFile.absolutePath))
            return cursor
        }

        override fun getType(uri: Uri): String? = lastInsertedValues?.getAsString(MediaStore.MediaColumns.MIME_TYPE)

        override fun insert(uri: Uri, values: ContentValues?): Uri {
            lastInsertedValues = values?.let { ContentValues(it) }
            backingFile.writeBytes(ByteArray(0))
            return Uri.withAppendedPath(uri, "202")
        }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
            ParcelFileDescriptor.open(
                backingFile,
                ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_TRUNCATE
            )

        override fun update(
            uri: Uri,
            values: ContentValues?,
            selection: String?,
            selectionArgs: Array<out String>?
        ): Int {
            lastUpdatedValues = values?.let { ContentValues(it) }
            return 1
        }

        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
            deletedUris.add(uri)
            return 1
        }
    }
}

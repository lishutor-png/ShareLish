package com.example

import com.example.core.queue.InMemoryTransferQueueStore
import com.example.core.queue.TransferQueueManager
import com.example.core.queue.TransferQueueStatus
import com.example.core.security.DeviceCertificateIdentity
import com.example.core.security.DeviceCertificateIdentityProvider
import com.example.core.security.InMemoryTrustedPeerStore
import com.example.core.security.MutualTlsTransportConfig
import com.example.core.security.X509CertificateBuilder
import com.example.core.storage.FileIntegrityVerifier
import com.example.core.storage.FolderFileStatus
import com.example.core.storage.FolderNode
import com.example.core.storage.FolderReconstructor
import com.example.core.storage.FolderScanResult
import com.example.core.storage.FolderScanner
import com.example.core.storage.LocalFileFolderNode
import com.example.core.transfer.DuplicateFilePolicy
import com.example.core.transfer.FolderEntryType
import com.example.core.transfer.FolderManifestCodec
import com.example.core.transfer.FolderManifestEntry
import com.example.core.transfer.FolderManifestValidationException
import com.example.core.transfer.FolderPathValidator
import com.example.core.transfer.FolderTransferEngine
import com.example.core.transfer.FolderTransferManifest
import com.example.core.transfer.FolderTransferStatus
import com.example.core.transfer.ManifestValidationErrorCode
import java.io.ByteArrayInputStream
import java.io.File
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FolderTransferAndManifestTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val verifier = FileIntegrityVerifier()

    private fun fixedProvider(identity: DeviceCertificateIdentity): DeviceCertificateIdentityProvider =
        object : DeviceCertificateIdentityProvider {
            override fun getOrCreateIdentity(deviceAlias: String): DeviceCertificateIdentity = identity
        }

    private fun shaHex(bytes: ByteArray): String =
        verifier.computeChunkSha256Hex(bytes)

    // 01. Scanning simple, nested, empty, and Unicode folder hierarchy
    @Test
    fun `01 scan preserves nested hierarchy empty directories and unicode names`() {
        val root = tempFolder.newFolder("Proyek_Foto_日本語")
        val subDocs = File(root, "Dokumen").apply { mkdirs() }
        val emptyDir = File(root, "Arsip_Kosong/Sub_Kosong").apply { mkdirs() }
        assertTrue(emptyDir.isDirectory)
        File(root, "catatan_é.txt").writeText("halo dunia")
        File(subDocs, "laporan_2026.bin").writeBytes(ByteArray(2048) { (it % 251).toByte() })

        val result = FolderScanner().scan(LocalFileFolderNode(root))
        assertTrue(result is FolderScanResult.Success)
        val summary = (result as FolderScanResult.Success).summary
        assertEquals("Proyek_Foto_日本語", summary.rootFolderName)
        assertEquals(2, summary.fileCount)
        assertEquals(3, summary.directoryCount) // Dokumen, Arsip_Kosong, Arsip_Kosong/Sub_Kosong
        assertEquals(2048L + "halo dunia".toByteArray().size, summary.totalSizeBytes)
        assertTrue(summary.entries.any { it.type == FolderEntryType.DIRECTORY && it.relativePath == "Arsip_Kosong/Sub_Kosong" })
        assertTrue(summary.entries.any { it.type == FolderEntryType.FILE && it.relativePath == "catatan_é.txt" })
        assertEquals(0, summary.unreadableCount)
    }

    // 02. Permission revoked & unreadable items & virtual/symlink skipping
    @Test
    fun `02 scan handles permission revoked unreadable items and virtual documents`() {
        val revokedRoot = FakeFolderNode(name = "Locked", isDirectory = true, isReadable = false)
        assertEquals(FolderScanResult.PermissionRevoked, FolderScanner().scan(revokedRoot))

        val root = FakeFolderNode(
            name = "Mixed",
            isDirectory = true,
            isReadable = true,
            children = listOf(
                FakeFolderNode("ok.txt", isDirectory = false, isReadable = true, sizeBytes = 42L),
                FakeFolderNode("unreadable.txt", isDirectory = false, isReadable = false, sizeBytes = 10L),
                FakeFolderNode("cloud.gdoc", isDirectory = false, isReadable = true, isVirtualOrSymlink = true)
            )
        )
        val res = FolderScanner().scan(root) as FolderScanResult.Success
        assertEquals(1, res.summary.fileCount)
        assertEquals(1, res.summary.unreadableCount)
        assertEquals(1, res.summary.skippedUnsupportedCount)
    }

    // 03. Source change detection catches modified file size/timestamp
    @Test
    fun `03 detectSourceChanges flags modified or removed files`() {
        val root = tempFolder.newFolder("SrcChanges")
        val f1 = File(root, "alpha.txt").apply { writeText("12345") }
        val f2 = File(root, "beta.txt").apply { writeText("abcde") }

        val scan = FolderScanner().scan(LocalFileFolderNode(root)) as FolderScanResult.Success
        assertTrue(FolderScanner().detectSourceChanges(LocalFileFolderNode(root), scan.summary.entries).isEmpty())

        f1.writeText("123456789")
        f2.delete()
        val changed = FolderScanner().detectSourceChanges(LocalFileFolderNode(root), scan.summary.entries)
        assertTrue(changed.contains("alpha.txt"))
        assertTrue(changed.contains("beta.txt"))
    }

    // 04. Manifest validator rejects traversal, absolute paths, duplicate, case collisions, type conflicts
    @Test
    fun `04 validator rejects traversal absolute duplicate collision and type conflict`() {
        fun checkFails(expectedCode: ManifestValidationErrorCode, entries: List<FolderManifestEntry>) {
            val manifest = FolderTransferManifest("tx_val", "Folder", entries)
            val res = FolderPathValidator.validateManifest(manifest)
            assertTrue("Expected failure $expectedCode", res.isFailure)
            val ex = res.exceptionOrNull() as FolderManifestValidationException
            assertEquals(expectedCode, ex.errorCode)
        }

        checkFails(
            ManifestValidationErrorCode.PATH_TRAVERSAL,
            listOf(FolderManifestEntry("f1", "../evil.txt", FolderEntryType.FILE, 10))
        )
        checkFails(
            ManifestValidationErrorCode.ABSOLUTE_PATH,
            listOf(FolderManifestEntry("f1", "/etc/passwd", FolderEntryType.FILE, 10))
        )
        checkFails(
            ManifestValidationErrorCode.ABSOLUTE_PATH,
            listOf(FolderManifestEntry("f1", "C:\\Windows\\cmd.exe", FolderEntryType.FILE, 10))
        )
        checkFails(
            ManifestValidationErrorCode.DUPLICATE_PATH,
            listOf(
                FolderManifestEntry("f1", "docs/a.txt", FolderEntryType.FILE, 10),
                FolderManifestEntry("f2", "docs/a.txt", FolderEntryType.FILE, 10)
            )
        )
        checkFails(
            ManifestValidationErrorCode.NORMALIZATION_COLLISION,
            listOf(
                FolderManifestEntry("f1", "Docs/A.txt", FolderEntryType.FILE, 10),
                FolderManifestEntry("f2", "docs/a.txt", FolderEntryType.FILE, 10)
            )
        )
        checkFails(
            ManifestValidationErrorCode.TYPE_CONFLICT,
            listOf(
                FolderManifestEntry("f1", "node", FolderEntryType.FILE, 10),
                FolderManifestEntry("f2", "node/child.txt", FolderEntryType.FILE, 10)
            )
        )
    }

    // 05. Manifest resource caps: depth, entry count, small files, total size, invalid fingerprint
    @Test
    fun `05 validator enforces depth entry count small file total size and hash format caps`() {
        val deepPath = (1..14).joinToString("/") { "d$it" } + "/leaf.txt"
        val deepRes = FolderPathValidator.validateManifest(
            FolderTransferManifest("tx_cap", "Root", listOf(FolderManifestEntry("f1", deepPath, FolderEntryType.FILE, 5)))
        )
        assertEquals(
            ManifestValidationErrorCode.DEPTH_EXCEEDED,
            (deepRes.exceptionOrNull() as FolderManifestValidationException).errorCode
        )

        val tooManySmall = (1..6).map { FolderManifestEntry("f$it", "small_$it.txt", FolderEntryType.FILE, 10) }
        val smallRes = FolderPathValidator.validateManifest(
            manifest = FolderTransferManifest("tx_sm", "Root", tooManySmall),
            maxSmallFiles = 5
        )
        assertEquals(
            ManifestValidationErrorCode.TOO_MANY_SMALL_FILES,
            (smallRes.exceptionOrNull() as FolderManifestValidationException).errorCode
        )

        val tooManyEntries = (1..5).map { FolderManifestEntry("f$it", "f$it.bin", FolderEntryType.FILE, 100) }
        val entRes = FolderPathValidator.validateManifest(
            manifest = FolderTransferManifest("tx_ent", "Root", tooManyEntries),
            maxEntries = 3
        )
        assertEquals(
            ManifestValidationErrorCode.TOO_MANY_ENTRIES,
            (entRes.exceptionOrNull() as FolderManifestValidationException).errorCode
        )

        val badShaRes = FolderPathValidator.validateManifest(
            FolderTransferManifest(
                "tx_sha",
                "Root",
                listOf(FolderManifestEntry("f1", "a.txt", FolderEntryType.FILE, 5, sha256Fingerprint = "not-a-hash"))
            )
        )
        assertEquals(
            ManifestValidationErrorCode.INVALID_FINGERPRINT,
            (badShaRes.exceptionOrNull() as FolderManifestValidationException).errorCode
        )
    }

    // 06. Manifest binary codec roundtrip strips local sourceRef on wire
    @Test
    fun `06 manifest codec roundtrips validly and strips local sourceRef on wire`() {
        val manifest = FolderTransferManifest(
            transferId = "fld_codec_01",
            rootFolderName = "Catatan",
            entries = listOf(
                FolderManifestEntry("d1", "Sub", FolderEntryType.DIRECTORY, sourceRef = "content://secret/dir"),
                FolderManifestEntry("f1", "Sub/halo.txt", FolderEntryType.FILE, 12, sourceRef = "content://secret/file")
            )
        )
        val encoded = FolderManifestCodec.encode(manifest, includeSourceRefs = false)
        val decoded = FolderManifestCodec.decode(encoded).getOrThrow()
        assertEquals("fld_codec_01", decoded.transferId)
        assertEquals(2, decoded.entries.size)
        assertTrue(decoded.entries.all { it.sourceRef.isEmpty() })
    }

    // 07. Receiver reconstruction preserves empty dirs, verifies SHA-256, applies conflict policies & isolates failures
    @Test
    fun `07 reconstructor handles conflicts sha mismatch rollback and preserves verified files`() {
        val destBase = tempFolder.newFolder("DestBase")
        val reconstructor = FolderReconstructor(destBase, verifier)
        val manifest = FolderTransferManifest(
            transferId = "rx_07",
            rootFolderName = "Album",
            entries = listOf(
                FolderManifestEntry("d1", "Kosong", FolderEntryType.DIRECTORY),
                FolderManifestEntry("f1", "foto.jpg", FolderEntryType.FILE, 5),
                FolderManifestEntry("f2", "rusak.bin", FolderEntryType.FILE, 4)
            )
        )

        val (rootDir, createdDirs) = reconstructor.prepareDirectoryStructure(manifest)
        assertEquals(2, createdDirs)
        assertTrue(File(rootDir, "Kosong").isDirectory)

        val payload1 = "hello".toByteArray()
        val ok1 = reconstructor.writeAndVerifyFile(
            rootDir = rootDir,
            transferId = "rx_07",
            entry = manifest.fileEntries[0],
            sourceStream = ByteArrayInputStream(payload1),
            expectedSha256Hex = shaHex(payload1),
            duplicatePolicy = DuplicateFilePolicy.AUTO_RENAME
        )
        assertEquals(FolderFileStatus.VERIFIED_COMMITTED, ok1.status)
        assertArrayEquals(payload1, File(rootDir, "foto.jpg").readBytes())

        // AUTO_RENAME keeps original and writes "foto (1).jpg"
        val payload2 = "world".toByteArray()
        val renamed = reconstructor.writeAndVerifyFile(
            rootDir = rootDir,
            transferId = "rx_07",
            entry = manifest.fileEntries[0],
            sourceStream = ByteArrayInputStream(payload2),
            expectedSha256Hex = shaHex(payload2),
            duplicatePolicy = DuplicateFilePolicy.AUTO_RENAME
        )
        assertEquals(FolderFileStatus.VERIFIED_COMMITTED, renamed.status)
        assertEquals("foto (1).jpg", renamed.savedRelativePath)
        assertArrayEquals(payload1, File(rootDir, "foto.jpg").readBytes())
        assertArrayEquals(payload2, File(rootDir, "foto (1).jpg").readBytes())

        // SKIP leaves original untouched
        val skipped = reconstructor.writeAndVerifyFile(
            rootDir = rootDir,
            transferId = "rx_07",
            entry = manifest.fileEntries[0],
            sourceStream = ByteArrayInputStream("other".toByteArray()),
            expectedSha256Hex = null,
            duplicatePolicy = DuplicateFilePolicy.SKIP
        )
        assertEquals(FolderFileStatus.SKIPPED, skipped.status)
        assertArrayEquals(payload1, File(rootDir, "foto.jpg").readBytes())

        // SHA mismatch fails cleanly, cleans staging, does NOT overwrite or delete verified foto.jpg
        val badOutcome = reconstructor.writeAndVerifyFile(
            rootDir = rootDir,
            transferId = "rx_07",
            entry = manifest.fileEntries[1],
            sourceStream = ByteArrayInputStream(byteArrayOf(1, 2, 3, 4)),
            expectedSha256Hex = "0".repeat(64),
            duplicatePolicy = DuplicateFilePolicy.OVERWRITE_EXPLICIT
        )
        assertEquals(FolderFileStatus.FAILED, badOutcome.status)
        assertFalse(File(rootDir, "rusak.bin").exists())
        assertArrayEquals(payload1, File(rootDir, "foto.jpg").readBytes())
        assertTrue(rootDir.walkTopDown().none { it.name.endsWith(".part") })

        // OVERWRITE_EXPLICIT replaces safely with new verified content
        val payload3 = "NEW!!".toByteArray()
        val overwritten = reconstructor.writeAndVerifyFile(
            rootDir = rootDir,
            transferId = "rx_07",
            entry = manifest.fileEntries[0],
            sourceStream = ByteArrayInputStream(payload3),
            expectedSha256Hex = shaHex(payload3),
            duplicatePolicy = DuplicateFilePolicy.OVERWRITE_EXPLICIT
        )
        assertEquals(FolderFileStatus.VERIFIED_COMMITTED, overwritten.status)
        assertArrayEquals(payload3, File(rootDir, "foto.jpg").readBytes())
    }

    // 08. Real mutual-TLS loopback folder transfer & resume skipping already-verified files
    @Test
    fun `08 mutual tls loopback folder transfer and resume skips already verified entries`() =
        runBlocking<Unit> {
            val serverId = X509CertificateBuilder.generateEcIdentity("ShareLish-fld-srv")
            val clientId = X509CertificateBuilder.generateEcIdentity("ShareLish-fld-cli")
            val serverTrust = InMemoryTrustedPeerStore().apply {
                trustPeer("cli_fld", "Pengirim", clientId.fingerprintSha256)
            }
            val clientTrust = InMemoryTrustedPeerStore().apply {
                trustPeer("srv_fld", "Penerima", serverId.fingerprintSha256)
            }
            val serverTls = MutualTlsTransportConfig(fixedProvider(serverId), serverTrust)
            val clientTls = MutualTlsTransportConfig(fixedProvider(clientId), clientTrust)

            val srcRoot = tempFolder.newFolder("KirimFolder")
            File(srcRoot, "KosongDir").mkdirs()
            val dataA = "Berkas A konten penuh untuk mutual TLS!".toByteArray()
            val dataB = ByteArray(100_000) { ((it * 17) % 256).toByte() }
            File(srcRoot, "a.txt").writeBytes(dataA)
            File(srcRoot, "sub").mkdirs()
            File(srcRoot, "sub/b.bin").writeBytes(dataB)

            val destBase = tempFolder.newFolder("TerimaFolder")
            val scan = FolderScanner().scan(LocalFileFolderNode(srcRoot)) as FolderScanResult.Success
            val manifest = FolderTransferManifest(
                transferId = "fld_tls_01",
                rootFolderName = scan.summary.rootFolderName,
                entries = scan.summary.entries
            )
            val queue1 = TransferQueueManager(InMemoryTransferQueueStore())
            val queue2 = TransferQueueManager(InMemoryTransferQueueStore())
            val engine = FolderTransferEngine(integrityVerifier = verifier)

            // Helper running one mutual-TLS loopback round
            suspend fun runRound(alreadyVerified: Set<String>, queue: TransferQueueManager) = run {
                val serverSocket = serverTls.createServerSocket("srv_fld", 0, 8)
                val port = serverSocket.localPort
                val rxDeferred = async(Dispatchers.IO) {
                    serverSocket.use { srv ->
                        val raw = srv.accept()
                        raw.use { sock ->
                            serverTls.verifyServerHandshake(sock, "srv_fld", 10_000)
                            engine.receiveFolder(
                                destinationBaseDir = destBase,
                                input = sock.getInputStream(),
                                output = sock.getOutputStream(),
                                deviceId = "srv_fld",
                                sessionId = "sess_1",
                                alreadyVerifiedEntryIds = alreadyVerified,
                                approveManifest = { true }
                            )
                        }
                    }
                }
                val txDeferred = async(Dispatchers.IO) {
                    val raw = Socket("127.0.0.1", port)
                    val (sslSock, _) = clientTls.wrapAndHandshakeClient(
                        rawSocket = raw,
                        hostAddress = "127.0.0.1",
                        port = port,
                        localDeviceId = "cli_fld",
                        expectedPeerDeviceId = "srv_fld",
                        handshakeTimeoutMs = 10_000
                    )
                    sslSock.use { sock ->
                        engine.sendFolder(
                            transferId = "fld_tls_01",
                            manifest = manifest,
                            openFileStream = { entry -> File(entry.sourceRef).inputStream() },
                            input = sock.getInputStream(),
                            output = sock.getOutputStream(),
                            deviceId = "cli_fld",
                            sessionId = "sess_1",
                            queueManager = queue
                        )
                    }
                }
                txDeferred.await() to rxDeferred.await()
            }

            // Round 1: full folder transfer over mutual TLS
            val (tx1, rx1) = runRound(emptySet(), queue1)
            assertEquals(FolderTransferStatus.COMPLETED, tx1.status)
            assertEquals(FolderTransferStatus.COMPLETED, rx1.status)
            assertEquals(2, rx1.completedFileCount)
            assertTrue(File(destBase, "KirimFolder/KosongDir").isDirectory)
            assertArrayEquals(dataA, File(destBase, "KirimFolder/a.txt").readBytes())
            assertArrayEquals(dataB, File(destBase, "KirimFolder/sub/b.bin").readBytes())
            assertEquals(TransferQueueStatus.COMPLETED, queue1.items.value.first().status)

            // Round 2: resume skipping a.txt (and ignoring bogus unknown entryId!)
            val firstEntryId = manifest.fileEntries.first { it.relativePath == "a.txt" }.entryId
            val (tx2, rx2) = runRound(setOf(firstEntryId, "bogus_id_not_in_manifest"), queue2)
            assertEquals(FolderTransferStatus.COMPLETED, tx2.status)
            assertEquals(FolderTransferStatus.COMPLETED, rx2.status)
            assertEquals(1, tx2.skippedFileCount)
            assertEquals(1, rx2.skippedFileCount)
            assertEquals(2, rx2.completedFileCount)
        }

    // 09. Cleanup staging removes only .part files and keeps verified files untouched
    @Test
    fun `09 cleanupStagingForTransfer removes leftover part files only`() {
        val destBase = tempFolder.newFolder("CleanBase")
        val rootDir = File(destBase, "MyFolder").apply { mkdirs() }
        val goodFile = File(rootDir, "verified.txt").apply { writeText("aman") }
        val partFile = File(rootDir, ".sharelish_tmp_tx99_f1.part").apply { writeText("partial") }
        val otherPart = File(rootDir, ".sharelish_tmp_other_f1.part").apply { writeText("keep") }

        FolderReconstructor(destBase).cleanupStagingForTransfer(rootDir, "tx99")
        assertTrue(goodFile.exists())
        assertFalse(partFile.exists())
        assertTrue(otherPart.exists())
    }

    // 10. Source change before sending is rejected cleanly without touching network streams
    @Test
    fun `10 sender rejects folder transfer when source file changes before send`() = runBlocking<Unit> {
        val srcRoot = tempFolder.newFolder("MutatedFolder")
        val f = File(srcRoot, "doc.txt").apply { writeText("awal") }
        val scan = FolderScanner().scan(LocalFileFolderNode(srcRoot)) as FolderScanResult.Success
        val manifest = FolderTransferManifest("fld_mut", scan.summary.rootFolderName, scan.summary.entries)

        // Mutate file after scan
        f.writeText("berubah menjadi lebih panjang!")
        val engine = FolderTransferEngine(integrityVerifier = verifier)
        val res = engine.sendFolder(
            transferId = "fld_mut",
            manifest = manifest,
            openFileStream = { File(it.sourceRef).inputStream() },
            input = ByteArrayInputStream(ByteArray(0)),
            output = java.io.ByteArrayOutputStream(),
            deviceId = "cli_mut",
            sessionId = "sess_mut",
            sourceRootNode = LocalFileFolderNode(srcRoot),
            cancelled = AtomicBoolean(false)
        )
        assertEquals(FolderTransferStatus.FAILED, res.status)
        assertTrue(res.changedSourcePaths.contains("doc.txt"))
    }

    private class FakeFolderNode(
        override val name: String,
        override val isDirectory: Boolean,
        override val isReadable: Boolean,
        override val isVirtualOrSymlink: Boolean = false,
        override val sizeBytes: Long = 0L,
        private val children: List<FolderNode> = emptyList()
    ) : FolderNode {
        override val referenceId: String = "fake://$name"
        override val lastModifiedMillis: Long = 1_000L
        override val mimeType: String = "application/octet-stream"
        override val canonicalKey: String = "fake://$name"
        override fun listChildren(): List<FolderNode> = children
    }
}

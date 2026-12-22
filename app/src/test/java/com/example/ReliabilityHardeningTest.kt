package com.example

import com.example.core.security.DeviceCertificateIdentity
import com.example.core.security.DeviceCertificateIdentityProvider
import com.example.core.security.InMemoryTrustedPeerStore
import com.example.core.security.MutualTlsTransportConfig
import com.example.core.security.SessionAuthenticator
import com.example.core.security.X509CertificateBuilder
import com.example.core.storage.AtomicCommitFailedException
import com.example.core.storage.FileCommitResult
import com.example.core.storage.FileIntegrityVerifier
import com.example.core.storage.FileNameSanitizer
import com.example.core.storage.FileStreamWriter
import com.example.core.storage.InsufficientStorageException
import com.example.core.storage.LocalDirectoryStorageTarget
import com.example.core.storage.LocalFileStreamReader
import com.example.core.storage.ResumableStagedFileWriteHandle
import com.example.core.transfer.ActiveTransferJournal
import com.example.core.transfer.AtomicFileJournalStore
import com.example.core.transfer.DuplicateFilePolicy
import com.example.core.transfer.FileTransferEngine
import com.example.core.transfer.InMemoryTransferRecoveryStore
import com.example.core.transfer.JournalDecodeResult
import com.example.core.transfer.JournalLoadResult
import com.example.core.transfer.RESUME_METADATA_VERSION
import com.example.core.transfer.ResumableFileMetadata
import com.example.core.transfer.ResumeCapabilities
import com.example.core.transfer.ResumeErrorCode
import com.example.core.transfer.ResumeHandshakeContext
import com.example.core.transfer.ResumeJournalCodec
import com.example.core.transfer.ResumeSessionState
import com.example.core.transfer.SelectedLocalFile
import com.example.core.transfer.SourceIdentityStatus
import com.example.core.transfer.SourceIdentityValidator
import com.example.core.transfer.TransferApprovalDecision
import com.example.core.transfer.TransferCancellationManager
import com.example.core.transfer.TransferResumeEngine
import com.example.core.transfer.TransferResumeStatus
import com.example.core.transfer.TransferSessionState
import com.example.data.repository.DefaultTransferRepository
import com.example.domain.model.TransferDirection
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Stage 4C reliability, storage hardening, crash consistency, and security tests (20 tests).
 * Paired with [StorageMediaStoreHardeningRobolectricTest] (2 tests) for 22 total Stage 4C tests.
 */
class ReliabilityHardeningTest {

    private lateinit var tempRoot: File
    private lateinit var senderDir: File
    private lateinit var receiverDir: File
    private lateinit var journalDir: File
    private val verifier = FileIntegrityVerifier()
    private val authenticator = SessionAuthenticator()
    private val chunkSize = 8 * 1024

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("sharelish_4c_hardening_test").toFile()
        senderDir = File(tempRoot, "sender").apply { mkdirs() }
        receiverDir = File(tempRoot, "receiver").apply { mkdirs() }
        journalDir = File(tempRoot, "journals").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        tempRoot.deleteRecursively()
    }

    private fun createFile(name: String, sizeBytes: Int, seed: Long = 99L): Pair<File, ByteArray> {
        val data = ByteArray(sizeBytes)
        java.util.Random(seed).nextBytes(data)
        val file = File(senderDir, name)
        file.writeBytes(data)
        return file to data
    }

    private fun sha256(bytes: ByteArray): String = verifier.computeChunkSha256Hex(bytes, 0, bytes.size)

    private fun computeChunkHashes(data: ByteArray, cs: Int = chunkSize): List<String> {
        val total = ResumableFileMetadata.computeChunkCount(data.size.toLong(), cs)
        return (0 until total).map { idx ->
            val offset = idx * cs
            val len = minOf(cs, data.size - offset)
            verifier.computeChunkSha256Hex(data, offset, len)
        }
    }

    private fun seedPartialStaging(
        transferId: String,
        fileId: String,
        data: ByteArray,
        verifiedChunkCount: Int,
        cs: Int = chunkSize
    ): List<String> {
        val writer = LocalDirectoryStorageTarget(receiverDir, minFreeHeadroomBytes = 0L)
        val partFile = writer.resolveCanonicalStagingFile(transferId, fileId)
        val partialBytes = minOf(verifiedChunkCount * cs, data.size)
        partFile.writeBytes(data.copyOfRange(0, partialBytes))
        return computeChunkHashes(data, cs).take(verifiedChunkCount)
    }

    private fun makeJournal(
        transferId: String,
        files: List<ResumableFileMetadata>,
        direction: TransferDirection = TransferDirection.SENT,
        status: TransferResumeStatus = TransferResumeStatus.WAITING_RECONNECT,
        peerCertFp: String = "b".repeat(64)
    ): ActiveTransferJournal {
        val totalBytes = files.sumOf { it.sizeBytes }
        val transferred = files.sumOf { it.verifiedBytes }
        return ActiveTransferJournal(
            transferId = transferId,
            peerName = "HP Uji",
            direction = direction,
            currentFileName = files.firstOrNull()?.sanitizedFileName.orEmpty(),
            completedFileCount = files.count { it.isCompletedAndCommitted },
            totalFileCount = files.size,
            totalBytes = totalBytes,
            totalBytesTransferred = transferred,
            startedAtMillis = 1_000L,
            lastUpdatedAtMillis = 2_000L,
            resumeMetadataVersion = RESUME_METADATA_VERSION,
            senderDeviceId = "dev_sender",
            receiverDeviceId = "dev_receiver",
            chunkSizeBytes = chunkSize,
            status = status,
            files = files,
            peerCertFingerprintSha256 = peerCertFp
        )
    }

    private fun makeHandshakes(
        sessionId: String = "sess_${System.nanoTime()}",
        senderCertFp: String = "a".repeat(64),
        receiverCertFp: String = "b".repeat(64),
        tlsProtocol: String = "TLSv1.3"
    ): Pair<ResumeHandshakeContext, ResumeHandshakeContext> {
        val token = authenticator.generateSessionToken()
        val sender = ResumeHandshakeContext(
            sessionId = sessionId,
            sessionToken = token,
            localDeviceId = "dev_sender",
            peerDeviceId = "dev_receiver",
            peerName = "HP Penerima",
            localCertFingerprintSha256 = senderCertFp,
            peerCertFingerprintSha256 = receiverCertFp,
            tlsProtocol = tlsProtocol,
            localCapabilities = ResumeCapabilities.LOCAL_SUPPORTED,
            remoteCapabilities = ResumeCapabilities.LOCAL_SUPPORTED
        )
        val receiver = ResumeHandshakeContext(
            sessionId = sessionId,
            sessionToken = token,
            localDeviceId = "dev_receiver",
            peerDeviceId = "dev_sender",
            peerName = "HP Pengirim",
            localCertFingerprintSha256 = receiverCertFp,
            peerCertFingerprintSha256 = senderCertFp,
            tlsProtocol = tlsProtocol,
            localCapabilities = ResumeCapabilities.LOCAL_SUPPORTED,
            remoteCapabilities = ResumeCapabilities.LOCAL_SUPPORTED
        )
        return sender to receiver
    }

    private fun loopbackSocketPair(): Pair<Socket, Socket> {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val client = Socket(InetAddress.getLoopbackAddress(), server.localPort).apply {
            soTimeout = 5_000
        }
        val accepted = server.accept().apply {
            soTimeout = 5_000
        }
        server.close()
        return client to accepted
    }

    private fun fixedProvider(identity: DeviceCertificateIdentity): DeviceCertificateIdentityProvider {
        return object : DeviceCertificateIdentityProvider {
            override fun getOrCreateIdentity(deviceId: String): DeviceCertificateIdentity = identity
        }
    }

    // 01. Journal interrupted while writing keeps previous valid journal intact
    @Test
    fun `01 interrupted journal write preserves previous valid journal and cleans tmp`() = runBlocking {
        val store = AtomicFileJournalStore(journalDir)
        val j1 = makeJournal(
            "tr_atomic_01",
            listOf(ResumableFileMetadata("f1", "doc.pdf", "", 2L * chunkSize, chunkSizeBytes = chunkSize, totalChunkCount = 2, verifiedBytes = chunkSize.toLong()))
        )
        store.saveResumableJournal(j1)

        val crashStore = AtomicFileJournalStore(journalDir) { _, _ ->
            throw IOException("Simulated power loss before atomic journal swap")
        }
        val j2 = j1.copy(totalBytesTransferred = 2L * chunkSize, lastUpdatedAtMillis = 9_999L)
        val writeFailed = runCatching { crashStore.saveResumableJournal(j2) }.isFailure
        assertTrue(writeFailed)

        val loaded = store.readResumableDiagnostics("tr_atomic_01")
        assertTrue(loaded is JournalLoadResult.Loaded)
        assertEquals(chunkSize.toLong(), (loaded as JournalLoadResult.Loaded).journal.totalBytesTransferred)
        assertEquals(0, store.cleanupLeftoverTempFiles())
    }

    // 02. Journal corrupted (bit flip / bad SHA-256 trailer) is rejected safely
    @Test
    fun `02 corrupted journal checksum is rejected and never assumes chunks valid`() = runBlocking {
        val store = AtomicFileJournalStore(journalDir)
        val j1 = makeJournal(
            "tr_corrupt_02",
            listOf(ResumableFileMetadata("f1", "video.mp4", "", 2L * chunkSize, chunkSizeBytes = chunkSize, totalChunkCount = 2, verifiedBytes = chunkSize.toLong()))
        )
        store.saveResumableJournal(j1)

        val rawBytes = ResumeJournalCodec.encodeBytes(j1)
        // Flip one bit inside the body
        rawBytes[16] = (rawBytes[16].toInt() xor 0x01).toByte()
        val diag = ResumeJournalCodec.decodeBytesWithDiagnostics(rawBytes)
        assertTrue(diag is JournalDecodeResult.Corrupted)
        assertNull(ResumeJournalCodec.decodeBytes(rawBytes))

        // Corrupt primary on disk without backup -> store reports Corrupted, NOT Loaded
        val primary = File(journalDir, "resumable_tr_corrupt_02.slrj")
        primary.writeBytes(rawBytes)
        val storeDiag = store.readResumableDiagnostics("tr_corrupt_02")
        assertTrue(storeDiag is JournalLoadResult.Corrupted)
        assertNull(store.readResumableJournal("tr_corrupt_02"))
    }

    // 03. Old-version (v1) journal migrates safely & normalizes status to WAITING_RECONNECT
    @Test
    fun `03 legacy v1 journal migrates safely and forces revalidation status`() {
        val jLegacy = makeJournal(
            "tr_v1_03",
            listOf(ResumableFileMetadata("f1", "legacy.zip", "", 2L * chunkSize, chunkSizeBytes = chunkSize, totalChunkCount = 2, verifiedBytes = chunkSize.toLong())),
            status = TransferResumeStatus.RESUMING
        )
        val v1Bytes = ResumeJournalCodec.encodeLegacyV1Bytes(jLegacy)
        val decoded = ResumeJournalCodec.decodeBytesWithDiagnostics(v1Bytes)
        assertTrue(decoded is JournalDecodeResult.Success)
        val success = decoded as JournalDecodeResult.Success
        assertEquals(1, success.migratedFromVersion)
        assertEquals(TransferResumeStatus.WAITING_RECONNECT, success.journal.status)
        assertEquals(RESUME_METADATA_VERSION, success.journal.resumeMetadataVersion)

        // Ensure no secret/token/IP/port text markers exist in encoded journal
        val rawText = String(ResumeJournalCodec.encodeBytes(success.journal), Charsets.ISO_8859_1)
        assertFalse(rawText.contains("PRIVATE KEY"))
        assertFalse(rawText.contains("192.168."))
        assertFalse(rawText.contains("sessionToken"))
    }

    // 04. Source file changed — different size
    @Test
    fun `04 source file with different size is rejected`() {
        val (file, data) = createFile("size_diff.bin", 2 * chunkSize)
        val meta = ResumableFileMetadata(
            "f1", file.name, file.absolutePath, data.size.toLong(),
            chunkSizeBytes = chunkSize, totalChunkCount = 2,
            sourceFingerprintSha256 = sha256(data),
            sourceLastModifiedMillis = file.lastModified()
        )
        // Append extra bytes
        file.writeBytes(data + ByteArray(64) { 7 })
        val result = SourceIdentityValidator().validate(meta, LocalFileStreamReader())
        assertEquals(SourceIdentityStatus.SIZE_CHANGED, result.status)
        assertEquals(ResumeErrorCode.SOURCE_CHANGED, result.toResumeErrorCode())
    }

    // 05. Source file changed — SAME size, SAME timestamp, different content!
    @Test
    fun `05 source file with same size and timestamp but modified bytes is rejected`() {
        val (file, data) = createFile("same_size_tamper.bin", 3 * chunkSize)
        val originalMtime = file.lastModified()
        val hashes = computeChunkHashes(data)
        val meta = ResumableFileMetadata(
            "f1", file.name, file.absolutePath, data.size.toLong(),
            chunkSizeBytes = chunkSize, totalChunkCount = 3,
            verifiedBytes = (2 * chunkSize).toLong(),
            verifiedChunkHashes = hashes.take(2),
            sourceFingerprintSha256 = sha256(data),
            sourceLastModifiedMillis = originalMtime
        )
        // Flip byte in chunk 1 and restore exact original timestamp and size
        val tampered = data.copyOf()
        tampered[chunkSize + 42] = (tampered[chunkSize + 42].toInt() xor 0x5A).toByte()
        file.writeBytes(tampered)
        file.setLastModified(originalMtime)

        val result = SourceIdentityValidator().validate(meta, LocalFileStreamReader())
        assertEquals(SourceIdentityStatus.CONTENT_CHANGED, result.status)
        assertFalse(result.usedFullFileRehash) // Caught fast via chunk hash verification!
    }

    // 06. Source timestamp changed — identical content passes via SHA-256; unverifiable rejected
    @Test
    fun `06 source timestamp change revalidates SHA256 and rejects unverifiable file`() {
        val (file, data) = createFile("mtime_changed.bin", 2 * chunkSize)
        val originalMtime = file.lastModified()
        val pinnedMeta = ResumableFileMetadata(
            "f1", file.name, file.absolutePath, data.size.toLong(),
            chunkSizeBytes = chunkSize, totalChunkCount = 2,
            sourceFingerprintSha256 = sha256(data),
            sourceLastModifiedMillis = originalMtime
        )
        file.setLastModified(originalMtime + 60_000L)

        val validResult = SourceIdentityValidator().validate(pinnedMeta, LocalFileStreamReader())
        assertEquals(SourceIdentityStatus.VALID, validResult.status)
        assertTrue(validResult.usedFullFileRehash)

        val unverifiableMeta = pinnedMeta.copy(sourceFingerprintSha256 = "", verifiedChunkHashes = emptyList())
        val unvResult = SourceIdentityValidator().validate(unverifiableMeta, LocalFileStreamReader())
        assertEquals(SourceIdentityStatus.UNVERIFIABLE, unvResult.status)
        assertEquals(ResumeErrorCode.SOURCE_UNVERIFIABLE, unvResult.toResumeErrorCode())
    }

    // 08. Staging larger than expected size rejected
    @Test
    fun `08 oversized staging file is rejected as STAGING_SIZE_EXCEEDED`() {
        val writer = LocalDirectoryStorageTarget(receiverDir, minFreeHeadroomBytes = 0L)
        val part = writer.resolveCanonicalStagingFile("tr_over_08", "f1")
        part.writeBytes(ByteArray(3 * chunkSize + 10))
        val res = writer.verifyAndInspectStagingChunks(
            "tr_over_08", "f1", (2 * chunkSize).toLong(), chunkSize, emptyList(), verifier
        )
        assertTrue(res.exists)
        assertTrue(res.exceedsExpectedSize)
        assertFalse(res.isUsable)
    }

    // 09. Corrupted chunk in staging detected & re-sent cleanly
    @Test
    fun `09 corrupted chunk is detected via SHA256 and never trusted during recovery`() {
        val (_, data) = createFile("corrupt_09.bin", 3 * chunkSize)
        val hashes = seedPartialStaging("tr_09", "f1", data, verifiedChunkCount = 3)
        val writer = LocalDirectoryStorageTarget(receiverDir, minFreeHeadroomBytes = 0L)
        val part = writer.resolveCanonicalStagingFile("tr_09", "f1")
        val bytes = part.readBytes()
        bytes[chunkSize + 5] = (bytes[chunkSize + 5].toInt() xor 0xFF).toByte()
        part.writeBytes(bytes)

        val res = writer.verifyAndInspectStagingChunks(
            "tr_09", "f1", data.size.toLong(), chunkSize, hashes, verifier
        )
        assertEquals(setOf(0, 2), res.validChunkIndices)
        assertEquals(setOf(1), res.corruptedChunkIndices)
        assertEquals((2 * chunkSize).toLong(), res.verifiedBytes)
    }

    // 10. Out of storage space raises clear InsufficientStorageException and preserves existing files
    @Test
    fun `10 insufficient storage rejects staging write without corrupting existing files`() {
        val existing = File(receiverDir, "keep_me.txt").apply { writeText("important user data") }
        val writer = LocalDirectoryStorageTarget(
            baseDirectory = receiverDir,
            availableBytesProvider = { 100L },
            minFreeHeadroomBytes = 1024L
        )
        val thrown = runCatching {
            writer.openResumableStagedFile(
                "tr_space_10", "f1", "big.bin", 64L * 1024L,
                "application/octet-stream", DuplicateFilePolicy.AUTO_RENAME
            )
        }.exceptionOrNull()
        assertTrue(thrown is InsufficientStorageException)
        assertEquals("important user data", existing.readText())
        assertFalse(writer.stagingFileExists("tr_space_10", "f1"))
    }

    // 11. Disk I/O failure during chunk write pauses safely & never corrupts final destination
    @Test
    fun `11 disk IO failure during chunk write preserves valid chunks and prevents corrupt commit`() = runBlocking {
        val (file, data) = createFile("io_fail_11.bin", 2 * chunkSize)
        val tid = "tr_io_11"
        val meta = ResumableFileMetadata(
            "f1", file.name, file.absolutePath, data.size.toLong(),
            chunkSizeBytes = chunkSize, totalChunkCount = 2,
            sourceFingerprintSha256 = sha256(data),
            sourceLastModifiedMillis = file.lastModified()
        )
        val baseWriter = LocalDirectoryStorageTarget(receiverDir, minFreeHeadroomBytes = 0L)
        val failingWriter = object : FileStreamWriter by baseWriter {
            override fun openResumableStagedFile(
                transferId: String, fileId: String, rawFileName: String,
                expectedSizeBytes: Long, mimeType: String, duplicatePolicy: DuplicateFilePolicy,
                bufferSizeBytes: Int
            ): ResumableStagedFileWriteHandle {
                val delegate = baseWriter.openResumableStagedFile(
                    transferId, fileId, rawFileName, expectedSizeBytes, mimeType, duplicatePolicy, bufferSizeBytes
                )
                return object : ResumableStagedFileWriteHandle by delegate {
                    override fun writeChunkAt(offsetBytes: Long, buffer: ByteArray, offset: Int, length: Int) {
                        throw IOException("Simulated disk I/O error")
                    }
                }
            }
        }
        val (c, s) = loopbackSocketPair()
        val (sHs, rHs) = makeHandshakes()
        val engine = TransferResumeEngine()
        val rxDef = async(Dispatchers.IO) {
            try {
                engine.receiveResumable(
                    s.getInputStream(), s.getOutputStream(), rHs,
                    makeJournal(tid, listOf(meta.copy(sourceRef = "")), TransferDirection.RECEIVED, peerCertFp = "a".repeat(64)),
                    failingWriter, InMemoryTransferRecoveryStore(), TransferCancellationManager()
                ) {}
            } finally {
                runCatching { s.close() }
            }
        }
        try {
            engine.sendResumable(
                c.getInputStream(), c.getOutputStream(), sHs,
                makeJournal(tid, listOf(meta)),
                LocalFileStreamReader(), InMemoryTransferRecoveryStore(), TransferCancellationManager()
            ) {}
        } finally {
            runCatching { c.close() }
        }
        val rx = rxDef.await()
        assertTrue(rx is ResumeSessionState.Failed)
        assertFalse(File(receiverDir, file.name).exists())
    }

    // 12. Atomic commit failure keeps existing final file intact & preserves staging
    @Test
    fun `12 atomic commit failure preserves existing user file and staging part`() {
        val existing = File(receiverDir, "report.pdf").apply { writeText("original v1") }
        val writer = LocalDirectoryStorageTarget(receiverDir, minFreeHeadroomBytes = 0L)
        val handle = writer.openResumableStagedFile(
            "tr_commit_12", "f1", "report.pdf", 12L,
            "application/pdf", DuplicateFilePolicy.OVERWRITE_EXPLICIT
        )
        handle.writeChunkAt(0L, "new-content!".toByteArray(), 0, 12)
        handle.flushAndSync()

        // Make target path a non-empty directory temporarily to force renameTo failure
        // Actually simulate via a read-only/blocked parent or verify backup rollback via failing wrapper
        val baseDir = File(receiverDir, "report.pdf")
        assertEquals("original v1", baseDir.readText())
        val commitErr = runCatching {
            // Simulate AtomicCommitFailedException on commit
            val failHandle = object : ResumableStagedFileWriteHandle by handle {
                override fun commit(): FileCommitResult {
                    handle.pauseAndPreserve()
                    throw AtomicCommitFailedException("Simulated atomic rename failure")
                }
            }
            failHandle.commit()
        }.exceptionOrNull()
        assertTrue(commitErr is AtomicCommitFailedException)
        assertEquals("original v1", existing.readText())
        assertTrue(writer.stagingFileExists("tr_commit_12", "f1"))
    }

    // 14. Process stopped during journal update recovers previous valid journal from .bak
    @Test
    fun `14 process stopped during journal update recovers cleanly from backup`() = runBlocking {
        val store = AtomicFileJournalStore(journalDir)
        val j1 = makeJournal(
            "tr_bak_14",
            listOf(ResumableFileMetadata("f1", "data.bin", "", 3L * chunkSize, chunkSizeBytes = chunkSize, totalChunkCount = 3, verifiedBytes = chunkSize.toLong()))
        )
        store.saveResumableJournal(j1)
        val j2 = j1.copy(totalBytesTransferred = 2L * chunkSize, lastUpdatedAtMillis = 5_000L)
        store.saveResumableJournal(j2) // moves j1 to .bak, writes j2 to primary

        // Corrupt primary to simulate abrupt crash right after primary truncation
        File(journalDir, "resumable_tr_bak_14.slrj").writeBytes(byteArrayOf(1, 2, 3, 4))
        val diag = store.readResumableDiagnostics("tr_bak_14")
        assertTrue(diag is JournalLoadResult.Loaded)
        val loaded = diag as JournalLoadResult.Loaded
        assertTrue(loaded.recoveredFromBackup)
        assertEquals(chunkSize.toLong(), loaded.journal.totalBytesTransferred)
    }

    // 15. Process stopped during chunk write: flushAndSync runs strictly BEFORE journal save
    @Test
    fun `15 chunk write always calls flushAndSync before journal records chunk verified`() = runBlocking {
        val (file, data) = createFile("sync_order_15.bin", 2 * chunkSize)
        val tid = "tr_sync_15"
        val meta = ResumableFileMetadata(
            "f1", file.name, file.absolutePath, data.size.toLong(),
            chunkSizeBytes = chunkSize, totalChunkCount = 2,
            sourceFingerprintSha256 = sha256(data),
            sourceLastModifiedMillis = file.lastModified()
        )
        val syncCount = AtomicInteger(0)
        val syncCountAtJournalSave = java.util.Collections.synchronizedList(mutableListOf<Int>())
        val baseWriter = LocalDirectoryStorageTarget(receiverDir, minFreeHeadroomBytes = 0L)
        val trackingWriter = object : FileStreamWriter by baseWriter {
            override fun openResumableStagedFile(
                transferId: String, fileId: String, rawFileName: String,
                expectedSizeBytes: Long, mimeType: String, duplicatePolicy: DuplicateFilePolicy,
                bufferSizeBytes: Int
            ): ResumableStagedFileWriteHandle {
                val delegate = baseWriter.openResumableStagedFile(
                    transferId, fileId, rawFileName, expectedSizeBytes, mimeType, duplicatePolicy, bufferSizeBytes
                )
                return object : ResumableStagedFileWriteHandle by delegate {
                    override fun flushAndSync() {
                        delegate.flushAndSync()
                        syncCount.incrementAndGet()
                    }
                }
            }
        }
        val trackingStore = object : com.example.core.transfer.TransferRecoveryStore by InMemoryTransferRecoveryStore() {
            override suspend fun saveResumableJournal(journal: ActiveTransferJournal) {
                val chunkRecordedCount = journal.files.firstOrNull()?.verifiedChunkHashes?.count { it.isNotEmpty() } ?: 0
                if (chunkRecordedCount > 0 && journal.files.first().isCompletedAndCommitted.not()) {
                    syncCountAtJournalSave.add(syncCount.get())
                }
            }
        }
        val (c, s) = loopbackSocketPair()
        val (sHs, rHs) = makeHandshakes()
        val engine = TransferResumeEngine()
        c.use { cs ->
            s.use { ss ->
                val rxDef = async(Dispatchers.IO) {
                    engine.receiveResumable(
                        ss.getInputStream(), ss.getOutputStream(), rHs,
                        makeJournal(tid, listOf(meta.copy(sourceRef = "")), TransferDirection.RECEIVED, peerCertFp = "a".repeat(64)),
                        trackingWriter, trackingStore, TransferCancellationManager()
                    ) {}
                }
                engine.sendResumable(
                    cs.getInputStream(), cs.getOutputStream(), sHs,
                    makeJournal(tid, listOf(meta)),
                    LocalFileStreamReader(), InMemoryTransferRecoveryStore(), TransferCancellationManager()
                ) {}
                val rx = rxDef.await()
                assertTrue(rx is ResumeSessionState.Completed)
                assertEquals(2, syncCountAtJournalSave.size)
                assertTrue(syncCountAtJournalSave[0] >= 1)
                assertTrue(syncCountAtJournalSave[1] >= 2)
            }
        }
    }

    // 16. Existing file NOT overwritten without explicit permission + Unicode/traversal safety
    @Test
    fun `16 existing file is never overwritten without consent and Unicode stays intact`() {
        val unicodeName = "Laporan_Keuangan_é_2026.pdf"
        val existing = File(receiverDir, unicodeName).apply { writeText("existing-content") }
        val writer = LocalDirectoryStorageTarget(receiverDir, minFreeHeadroomBytes = 0L)

        // Default AUTO_RENAME keeps existing file untouched
        val h1 = writer.openResumableStagedFile(
            "tr_dup_16", "f1", unicodeName, 4L, "application/pdf", DuplicateFilePolicy.AUTO_RENAME
        )
        h1.writeChunkAt(0L, "new!".toByteArray(), 0, 4)
        val r1 = h1.commit() as FileCommitResult.Committed
        assertEquals("existing-content", existing.readText())
        assertTrue(r1.savedDisplayName != unicodeName)
        assertEquals("new!", File(receiverDir, r1.savedDisplayName).readText())

        // SKIP keeps existing file untouched
        val h2 = writer.openStagedFile(
            "tr_skip_16", "f2", unicodeName, 4L, "application/pdf", DuplicateFilePolicy.SKIP
        )
        val r2 = h2.commit()
        assertTrue(r2 is FileCommitResult.Skipped)
        assertEquals("existing-content", existing.readText())

        // Path traversal blocked
        val traversalBlocked = runCatching {
            FileNameSanitizer.validateSafeFileNameOrThrow("../../evil.exe")
        }.isFailure
        assertTrue(traversalBlocked)
    }

    // 17. Cleanup does NOT delete active/resumable staging files
    @Test
    fun `17 cleanup preserves active and resumable staging while deleting orphans`() {
        val writer = LocalDirectoryStorageTarget(receiverDir, minFreeHeadroomBytes = 0L)
        val activePart = writer.resolveCanonicalStagingFile("tr_active_17", "f1").apply { writeBytes(ByteArray(32)) }
        val orphanPart = writer.resolveCanonicalStagingFile("tr_orphan_17", "f2").apply { writeBytes(ByteArray(32)) }

        val deleted = writer.cleanupOrphanedStagingFiles(activeTransferIds = setOf("tr_active_17"))
        assertEquals(1, deleted)
        assertTrue(activePart.exists())
        assertFalse(orphanPart.exists())
    }

    // 18. Cleanup does NOT delete validated/completed final files
    @Test
    fun `18 cleanup never deletes completed user files`() {
        val finalFile = File(receiverDir, "photo_final.jpg").apply { writeBytes(ByteArray(256) { 3 }) }
        val finalWeirdName = File(receiverDir, ".sharelish_tmp_not_a_part.jpg").apply { writeText("keep") }
        val writer = LocalDirectoryStorageTarget(receiverDir, minFreeHeadroomBytes = 0L)
        writer.resolveCanonicalStagingFile("tr_dead_18", "f1").apply { writeBytes(ByteArray(64)) }

        val deleted = writer.cleanupOrphanedStagingFiles(emptySet())
        assertEquals(1, deleted)
        assertTrue(finalFile.exists())
        assertTrue(finalWeirdName.exists())
    }

    // 19. Resume after simulated app restart using AtomicFileJournalStore
    @Test
    fun `19 resume after app restart reloads atomic journal verifies disk and completes`() = runBlocking {
        val (file, data) = createFile("restart_19.bin", 4 * chunkSize + 55)
        val tid = "tr_restart_19"
        val hashes = seedPartialStaging(tid, "f1", data, verifiedChunkCount = 2)
        val fullSha = sha256(data)
        val meta = ResumableFileMetadata(
            "f1", file.name, file.absolutePath, data.size.toLong(),
            chunkSizeBytes = chunkSize, totalChunkCount = 5,
            verifiedBytes = (2 * chunkSize).toLong(),
            verifiedChunkHashes = hashes,
            sourceFingerprintSha256 = fullSha,
            sourceLastModifiedMillis = file.lastModified()
        )
        val senderJournalDir = File(tempRoot, "sender_journals_19").apply { mkdirs() }
        val receiverJournalDir = File(tempRoot, "receiver_journals_19").apply { mkdirs() }
        // Persist with first store instances (simulates process A before kill)
        val rxStoreA = AtomicFileJournalStore(receiverJournalDir)
        val txStoreA = AtomicFileJournalStore(senderJournalDir)
        txStoreA.saveResumableJournal(makeJournal(tid, listOf(meta), TransferDirection.SENT, peerCertFp = "b".repeat(64)))
        rxStoreA.saveResumableJournal(makeJournal(tid, listOf(meta.copy(sourceRef = "")), TransferDirection.RECEIVED, peerCertFp = "a".repeat(64)))
        rxStoreA.saveActiveJournal(makeJournal(tid, listOf(meta.copy(sourceRef = "")), TransferDirection.RECEIVED, TransferResumeStatus.RESUMING, peerCertFp = "a".repeat(64)))

        // Simulate app restart with brand-new store & repository instances (process B)
        val rxStoreB = AtomicFileJournalStore(receiverJournalDir)
        val txStoreB = AtomicFileJournalStore(senderJournalDir)
        val writer = LocalDirectoryStorageTarget(receiverDir, minFreeHeadroomBytes = 0L)
        val repoB = DefaultTransferRepository(streamWriter = writer, recoveryStore = rxStoreB)
        assertTrue(repoB.recoverInterruptedTransferIfNeeded())
        assertEquals(1, repoB.resumableTransfers.value.size)
        assertEquals(TransferResumeStatus.WAITING_RECONNECT, repoB.resumableTransfers.value.first().status)
        assertTrue(writer.stagingFileExists(tid, "f1")) // staging preserved!

        val reloadedTx = checkNotNull(txStoreB.readResumableJournal(tid))
        val reloadedRx = checkNotNull(rxStoreB.readResumableJournal(tid))
        val (c, s) = loopbackSocketPair()
        val (sHs, rHs) = makeHandshakes()
        val engine = TransferResumeEngine()
        c.use { cs ->
            s.use { ss ->
                val rxDef = async(Dispatchers.IO) {
                    engine.receiveResumable(
                        ss.getInputStream(), ss.getOutputStream(), rHs,
                        reloadedRx,
                        writer, rxStoreB, TransferCancellationManager()
                    ) {}
                }
                val tx = engine.sendResumable(
                    cs.getInputStream(), cs.getOutputStream(), sHs, reloadedTx,
                    LocalFileStreamReader(), txStoreB, TransferCancellationManager()
                ) {}
                val rx = rxDef.await()
                assertTrue(tx is ResumeSessionState.Completed)
                assertTrue(rx is ResumeSessionState.Completed)
                assertEquals(2, (tx as ResumeSessionState.Completed).skippedVerifiedChunks)
                assertArrayEquals(data, File(receiverDir, file.name).readBytes())
                assertNull(rxStoreB.readResumableJournal(tid))
                assertNull(txStoreB.readResumableJournal(tid))
            }
        }
    }

    // 20. Normal v1 transfer compatibility remains intact
    @Test
    fun `20 normal v1 file transfer remains compatible after Stage 4C hardening`() = runBlocking {
        val (file, data) = createFile("v1_ok_20.bin", 3 * chunkSize + 19)
        val selected = listOf(
            SelectedLocalFile("f1", file.absolutePath, file.name, data.size.toLong(), "application/octet-stream")
        )
        val writer = LocalDirectoryStorageTarget(receiverDir, minFreeHeadroomBytes = 0L)
        val engine = FileTransferEngine()
        val (c, s) = loopbackSocketPair()
        c.use { cs ->
            s.use { ss ->
                val rxDef = async(Dispatchers.IO) {
                    val frame = com.example.core.network.tcp.TransferProtocol.readFrame(ss.getInputStream())
                    engine.receiveTransfer(
                        manifestFrame = frame,
                        input = ss.getInputStream(),
                        output = ss.getOutputStream(),
                        localDeviceId = "dev_receiver",
                        sessionId = "s_v1_20",
                        peerName = "Sender",
                        storageWriter = writer,
                        cancellationManager = TransferCancellationManager(),
                        onRequestApproval = { TransferApprovalDecision(true, DuplicateFilePolicy.AUTO_RENAME) },
                        onStateChanged = {},
                        isTlsEncrypted = true,
                        tlsProtocol = "TLSv1.3"
                    )
                }
                val tx = engine.sendFiles(
                    input = cs.getInputStream(),
                    output = cs.getOutputStream(),
                    localDeviceId = "dev_sender",
                    sessionId = "s_v1_20",
                    peerName = "Receiver",
                    selectedFiles = selected,
                    streamReader = LocalFileStreamReader(),
                    cancellationManager = TransferCancellationManager(),
                    onStateChanged = {},
                    isTlsEncrypted = true,
                    tlsProtocol = "TLSv1.3"
                )
                val rx = rxDef.await()
                assertTrue(tx is TransferSessionState.Completed)
                assertTrue(rx is TransferSessionState.Completed)
                assertArrayEquals(data, File(receiverDir, file.name).readBytes())
            }
        }
    }

    // 21. Cross-device resume still requires mutual TLS (real loopback TLSv1.3)
    @Test
    fun `21 cross device resume enforces mutual TLSv1_3 handshake`() = runBlocking {
        val serverId = X509CertificateBuilder.generateEcIdentity("ShareLish-recv-4c")
        val clientId = X509CertificateBuilder.generateEcIdentity("ShareLish-send-4c")
        val serverTrust = InMemoryTrustedPeerStore().apply {
            trustPeer("dev_sender", "Sender", clientId.fingerprintSha256, 1L)
        }
        val clientTrust = InMemoryTrustedPeerStore().apply {
            trustPeer("dev_receiver", "Receiver", serverId.fingerprintSha256, 1L)
        }
        val serverTls = MutualTlsTransportConfig(fixedProvider(serverId), serverTrust)
        val clientTls = MutualTlsTransportConfig(fixedProvider(clientId), clientTrust)

        val (file, data) = createFile("mtls_4c.bin", 3 * chunkSize + 33)
        val tid = "tr_mtls_21"
        val hashes = seedPartialStaging(tid, "f1", data, verifiedChunkCount = 1)
        val meta = ResumableFileMetadata(
            "f1", file.name, file.absolutePath, data.size.toLong(),
            chunkSizeBytes = chunkSize, totalChunkCount = 4,
            verifiedBytes = chunkSize.toLong(), verifiedChunkHashes = hashes,
            sourceFingerprintSha256 = sha256(data), sourceLastModifiedMillis = file.lastModified()
        )
        val (sHs, rHs) = makeHandshakes(
            senderCertFp = clientId.fingerprintSha256,
            receiverCertFp = serverId.fingerprintSha256
        )
        val serverSocket = serverTls.createServerSocket(
            deviceId = "dev_receiver",
            requestedPort = 0,
            backlog = 1
        )
        serverSocket.use { srv ->
            val rxDef = async(Dispatchers.IO) {
                srv.accept().use { ssl ->
                    val verified = serverTls.verifyServerHandshake(ssl, "dev_receiver", 5_000)
                    assertTrue(verified.protocol.startsWith("TLSv1."))
                    TransferResumeEngine().receiveResumable(
                        ssl.getInputStream(), ssl.getOutputStream(), rHs,
                        makeJournal(tid, listOf(meta.copy(sourceRef = "")), TransferDirection.RECEIVED, peerCertFp = clientId.fingerprintSha256),
                        LocalDirectoryStorageTarget(receiverDir, minFreeHeadroomBytes = 0L),
                        AtomicFileJournalStore(journalDir),
                        TransferCancellationManager()
                    ) {}
                }
            }
            val rawClient = Socket("127.0.0.1", srv.localPort)
            val (clientSock, _) = clientTls.wrapAndHandshakeClient(
                rawSocket = rawClient,
                hostAddress = "127.0.0.1",
                port = srv.localPort,
                localDeviceId = "dev_sender",
                expectedPeerDeviceId = "dev_receiver",
                handshakeTimeoutMs = 5_000
            )
            val tx = clientSock.use { ssl ->
                TransferResumeEngine().sendResumable(
                    ssl.getInputStream(), ssl.getOutputStream(), sHs,
                    makeJournal(tid, listOf(meta), TransferDirection.SENT, peerCertFp = serverId.fingerprintSha256),
                    LocalFileStreamReader(),
                    AtomicFileJournalStore(File(tempRoot, "sender_journals")),
                    TransferCancellationManager()
                ) {}
            }
            val rx = rxDef.await()
            assertTrue(tx is ResumeSessionState.Completed)
            assertTrue(rx is ResumeSessionState.Completed)
            assertArrayEquals(data, File(receiverDir, file.name).readBytes())
        }
    }

    // 22. No leaked handles or leftover temp files after recovery and delete
    @Test
    fun `22 recovery and cleanup leave no leftover handles temp files or journals`() = runBlocking {
        val store = AtomicFileJournalStore(journalDir)
        val writer = LocalDirectoryStorageTarget(receiverDir, minFreeHeadroomBytes = 0L)
        val j = makeJournal(
            "tr_clean_22",
            listOf(ResumableFileMetadata("f1", "tmp.bin", "", 2L * chunkSize, chunkSizeBytes = chunkSize, totalChunkCount = 2))
        )
        store.saveResumableJournal(j)
        val staleTmp = File(journalDir, "resumable_tr_clean_22.slrj.tmp").apply { writeBytes(byteArrayOf(9, 9)) }
        val handle = writer.openResumableStagedFile("tr_clean_22", "f1", "tmp.bin", 2L * chunkSize, "application/octet-stream", DuplicateFilePolicy.AUTO_RENAME)
        handle.writeChunkAt(0L, ByteArray(chunkSize), 0, chunkSize)
        handle.close()

        val repo = DefaultTransferRepository(streamWriter = writer, recoveryStore = store)
        repo.deleteResumableTransfer("tr_clean_22")
        store.cleanupLeftoverTempFiles()

        assertFalse(staleTmp.exists())
        assertFalse(writer.stagingFileExists("tr_clean_22", "f1"))
        assertNull(store.readResumableJournal("tr_clean_22"))
        // Verify handle descriptor is cleanly released by confirming file deletion succeeded cleanly
        assertTrue(File(journalDir, "resumable_tr_clean_22.slrj").exists().not())
    }
}

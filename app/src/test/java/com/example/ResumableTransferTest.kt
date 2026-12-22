package com.example

import com.example.core.network.tcp.ProtocolFrame
import com.example.core.network.tcp.ProtocolMessageType
import com.example.core.network.tcp.TransferProtocol
import com.example.core.security.DeviceCertificateIdentity
import com.example.core.security.DeviceCertificateIdentityProvider
import com.example.core.security.InMemoryTrustedPeerStore
import com.example.core.security.MutualTlsTransportConfig
import com.example.core.security.SessionAuthenticator
import com.example.core.security.X509CertificateBuilder
import com.example.core.storage.FileIntegrityVerifier
import com.example.core.storage.LocalDirectoryStorageTarget
import com.example.core.storage.LocalFileStreamReader
import com.example.core.transfer.ActiveTransferJournal
import com.example.core.transfer.DuplicateFilePolicy
import com.example.core.transfer.FileTransferEngine
import com.example.core.transfer.InMemoryTransferRecoveryStore
import com.example.core.transfer.RESUME_METADATA_VERSION
import com.example.core.transfer.ResumableFileMetadata
import com.example.core.transfer.ResumeAuthProofPayload
import com.example.core.transfer.ResumeCapabilities
import com.example.core.transfer.ResumeErrorCode
import com.example.core.transfer.ResumeHandshakeContext
import com.example.core.transfer.ResumeJournalCodec
import com.example.core.transfer.ResumeProtocolCodec
import com.example.core.transfer.ResumeReplayGuard
import com.example.core.transfer.ResumeSessionState
import com.example.core.transfer.SelectedLocalFile
import com.example.core.transfer.TransferApprovalDecision
import com.example.core.transfer.TransferCancellationManager
import com.example.core.transfer.TransferConfig
import com.example.core.transfer.TransferResumeEngine
import com.example.core.transfer.TransferResumeStatus
import com.example.core.transfer.TransferSessionState
import com.example.data.repository.DefaultTransferRepository
import com.example.domain.model.TransferDirection
import com.example.domain.model.TransferState
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.firstOrNull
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
 * Stage 4B comprehensive test suite (20 tests) verifying chunk-based resumable transfers,
 * fresh mutual-TLS resume handshakes, replay/auth/cert-change guards, staging & source validation,
 * atomic commit + final SHA-256 verification, and wire protocol v1 backwards compatibility.
 */
class ResumableTransferTest {

    private lateinit var tempRoot: File
    private lateinit var senderDir: File
    private lateinit var receiverDir: File
    private val verifier = FileIntegrityVerifier()
    private val authenticator = SessionAuthenticator()
    private val chunkSize = 8 * 1024 // 8 KiB chunks for crisp partial-boundary testing

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("sharelish_4b_resume_test").toFile()
        senderDir = File(tempRoot, "sender").apply { mkdirs() }
        receiverDir = File(tempRoot, "receiver").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        tempRoot.deleteRecursively()
    }

    private fun createDeterministicFile(name: String, sizeBytes: Int, seed: Long = 42L): Pair<File, ByteArray> {
        val data = ByteArray(sizeBytes)
        java.util.Random(seed).nextBytes(data)
        val file = File(senderDir, name)
        file.writeBytes(data)
        return file to data
    }

    private fun sha256(bytes: ByteArray): String = verifier.computeChunkSha256Hex(bytes, 0, bytes.size)

    private fun computeChunkHashes(data: ByteArray, cs: Int = chunkSize): List<String> {
        val totalChunks = ResumableFileMetadata.computeChunkCount(data.size.toLong(), cs)
        return (0 until totalChunks).map { idx ->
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

    private fun makeHandshakes(
        sessionId: String = "sess_${System.nanoTime()}",
        sessionToken: String = authenticator.generateSessionToken(),
        senderCertFp: String = "a".repeat(64),
        receiverCertFp: String = "b".repeat(64),
        tlsProtocol: String = "TLSv1.3",
        senderCaps: ResumeCapabilities = ResumeCapabilities.LOCAL_SUPPORTED,
        receiverCaps: ResumeCapabilities = ResumeCapabilities.LOCAL_SUPPORTED
    ): Pair<ResumeHandshakeContext, ResumeHandshakeContext> {
        val sender = ResumeHandshakeContext(
            sessionId = sessionId,
            sessionToken = sessionToken,
            localDeviceId = "dev_sender",
            peerDeviceId = "dev_receiver",
            peerName = "HP Penerima",
            localCertFingerprintSha256 = senderCertFp,
            peerCertFingerprintSha256 = receiverCertFp,
            tlsProtocol = tlsProtocol,
            localCapabilities = senderCaps,
            remoteCapabilities = receiverCaps
        )
        val receiver = ResumeHandshakeContext(
            sessionId = sessionId,
            sessionToken = sessionToken,
            localDeviceId = "dev_receiver",
            peerDeviceId = "dev_sender",
            peerName = "HP Pengirim",
            localCertFingerprintSha256 = receiverCertFp,
            peerCertFingerprintSha256 = senderCertFp,
            tlsProtocol = tlsProtocol,
            localCapabilities = receiverCaps,
            remoteCapabilities = senderCaps
        )
        return sender to receiver
    }

    private fun makeJournal(
        transferId: String,
        files: List<ResumableFileMetadata>,
        direction: TransferDirection = TransferDirection.SENT,
        peerCertFp: String = "",
        cs: Int = chunkSize
    ): ActiveTransferJournal {
        val totalBytes = files.sumOf { it.sizeBytes }
        val verified = files.sumOf { it.verifiedBytes }
        return ActiveTransferJournal(
            transferId = transferId,
            peerName = "HP Penerima",
            direction = direction,
            currentFileName = files.firstOrNull { !it.isCompletedAndCommitted }?.sanitizedFileName.orEmpty(),
            completedFileCount = files.count { it.isCompletedAndCommitted },
            totalFileCount = files.size,
            totalBytes = totalBytes,
            totalBytesTransferred = verified,
            startedAtMillis = 1_000L,
            lastUpdatedAtMillis = 2_000L,
            resumeMetadataVersion = RESUME_METADATA_VERSION,
            senderDeviceId = "dev_sender",
            receiverDeviceId = "dev_receiver",
            chunkSizeBytes = cs,
            status = TransferResumeStatus.WAITING_RECONNECT,
            files = files,
            peerCertFingerprintSha256 = peerCertFp
        )
    }

    private fun loopbackSocketPair(): Pair<Socket, Socket> {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { ss ->
            var serverSocket: Socket? = null
            val acceptThread = Thread { serverSocket = ss.accept() }.apply { start() }
            val clientSocket = Socket("127.0.0.1", ss.localPort)
            acceptThread.join(3_000L)
            return clientSocket to checkNotNull(serverSocket)
        }
    }

    private fun fixedProvider(identity: DeviceCertificateIdentity) = object : DeviceCertificateIdentityProvider {
        override fun getOrCreateIdentity(deviceId: String): DeviceCertificateIdentity = identity
    }

    // 1. Simple resume
    @Test
    fun `01 simple resume completes remaining chunks and matches SHA-256`() = runBlocking {
        val (file, data) = createDeterministicFile("sample.bin", 6 * chunkSize + 513)
        val tid = "tr_01"
        val verifiedHashes = seedPartialStaging(tid, "f1", data, verifiedChunkCount = 3)
        val meta = ResumableFileMetadata(
            fileId = "f1",
            sanitizedFileName = file.name,
            sourceRef = file.absolutePath,
            sizeBytes = data.size.toLong(),
            chunkSizeBytes = chunkSize,
            totalChunkCount = ResumableFileMetadata.computeChunkCount(data.size.toLong(), chunkSize),
            verifiedBytes = (3 * chunkSize).toLong(),
            verifiedChunkHashes = verifiedHashes,
            sourceFingerprintSha256 = sha256(data),
            sourceLastModifiedMillis = file.lastModified()
        )
        val senderJournal = makeJournal(tid, listOf(meta))
        val receiverJournal = makeJournal(tid, listOf(meta.copy(sourceRef = "")), TransferDirection.RECEIVED)
        val (senderHs, receiverHs) = makeHandshakes()
        val (cSock, sSock) = loopbackSocketPair()
        val engine = TransferResumeEngine()
        val writer = LocalDirectoryStorageTarget(receiverDir, minFreeHeadroomBytes = 0L)
        val senderStore = InMemoryTransferRecoveryStore().apply { saveResumableJournal(senderJournal) }
        val receiverStore = InMemoryTransferRecoveryStore().apply { saveResumableJournal(receiverJournal) }

        cSock.use { cs ->
            sSock.use { ss ->
                val rxDeferred = async(Dispatchers.IO) {
                    engine.receiveResumable(
                        ss.getInputStream(), ss.getOutputStream(), receiverHs, receiverJournal,
                        writer, receiverStore, TransferCancellationManager()
                    ) {}
                }
                val tx = engine.sendResumable(
                    cs.getInputStream(), cs.getOutputStream(), senderHs, senderJournal,
                    LocalFileStreamReader(), senderStore, TransferCancellationManager()
                ) {}
                val rx = rxDeferred.await()

                assertTrue(tx is ResumeSessionState.Completed)
                assertTrue(rx is ResumeSessionState.Completed)
                assertEquals(3, (tx as ResumeSessionState.Completed).skippedVerifiedChunks)
                assertEquals(4, tx.resentChunks)
                assertArrayEquals(data, File(receiverDir, "sample.bin").readBytes())
                assertNull(receiverStore.readResumableJournal(tid))
            }
        }
    }

    // 2. Resume after TCP disconnect
    @Test
    fun `02 resume after TCP disconnect preserves verified chunks and finishes on reconnect`() = runBlocking {
        val (file, data) = createDeterministicFile("tcp_drop.bin", 5 * chunkSize)
        val tid = "tr_02"
        val meta = ResumableFileMetadata(
            fileId = "f1",
            sanitizedFileName = file.name,
            sourceRef = file.absolutePath,
            sizeBytes = data.size.toLong(),
            chunkSizeBytes = chunkSize,
            totalChunkCount = 5,
            sourceFingerprintSha256 = sha256(data),
            sourceLastModifiedMillis = file.lastModified()
        )
        val senderStore = InMemoryTransferRecoveryStore()
        val receiverStore = InMemoryTransferRecoveryStore()
        val writer = LocalDirectoryStorageTarget(receiverDir, minFreeHeadroomBytes = 0L)
        val engine = TransferResumeEngine()

        // First TCP attempt drops after writing 2 chunks
        val (c1, s1) = loopbackSocketPair()
        val (sHs1, rHs1) = makeHandshakes(sessionId = "sess_1")
        val failOnChunk3 = AtomicBoolean(false)
        val flakyRxInput: InputStream = object : FilterInputStream(s1.getInputStream()) {
            private var bytesRead = 0
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (failOnChunk3.get() || bytesRead > (2 * chunkSize + 1500)) {
                    failOnChunk3.set(true)
                    throw IOException("Simulated TCP drop")
                }
                val n = super.read(b, off, len)
                if (n > 0) bytesRead += n
                return n
            }
        }
        val rx1Deferred = async(Dispatchers.IO) {
            try {
                engine.receiveResumable(
                    flakyRxInput, s1.getOutputStream(), rHs1,
                    makeJournal(tid, listOf(meta.copy(sourceRef = "")), TransferDirection.RECEIVED),
                    writer, receiverStore, TransferCancellationManager()
                ) {}
            } finally {
                runCatching { s1.close() }
            }
        }
        val tx1 = try {
            engine.sendResumable(
                c1.getInputStream(), c1.getOutputStream(), sHs1,
                makeJournal(tid, listOf(meta)),
                LocalFileStreamReader(), senderStore, TransferCancellationManager()
            ) {}
        } finally {
            runCatching { c1.close() }
        }
        val rx1 = rx1Deferred.await()

        assertTrue(tx1 is ResumeSessionState.Failed || rx1 is ResumeSessionState.Failed)
        val pausedRxJournal = checkNotNull(receiverStore.readResumableJournal(tid))
        assertEquals(TransferResumeStatus.WAITING_RECONNECT, pausedRxJournal.status)
        assertTrue(pausedRxJournal.verifiedBytes >= chunkSize.toLong())
        assertTrue(writer.stagingFileExists(tid, "f1"))

        // Second fresh TCP connection resumes seamlessly
        val (c2, s2) = loopbackSocketPair()
        val (sHs2, rHs2) = makeHandshakes(sessionId = "sess_2")
        val txPaused = checkNotNull(senderStore.readResumableJournal(tid)).copy(
            files = listOf(meta.copy(verifiedBytes = pausedRxJournal.verifiedBytes))
        )
        c2.use { cs ->
            s2.use { ss ->
                val rx2Deferred = async(Dispatchers.IO) {
                    engine.receiveResumable(
                        ss.getInputStream(), ss.getOutputStream(), rHs2, pausedRxJournal,
                        writer, receiverStore, TransferCancellationManager()
                    ) {}
                }
                val tx2 = engine.sendResumable(
                    cs.getInputStream(), cs.getOutputStream(), sHs2, txPaused,
                    LocalFileStreamReader(), senderStore, TransferCancellationManager()
                ) {}
                val rx2 = rx2Deferred.await()
                assertTrue(tx2 is ResumeSessionState.Completed)
                assertTrue(rx2 is ResumeSessionState.Completed)
                assertTrue((tx2 as ResumeSessionState.Completed).skippedVerifiedChunks >= 1)
                assertArrayEquals(data, File(receiverDir, file.name).readBytes())
            }
        }
    }

    // 3. Resume after TLS disconnect (real loopback mutual TLSv1.3)
    @Test
    fun `03 resume after TLS disconnect requires fresh mutual TLS session and succeeds`() = runBlocking {
        val serverIdentity = X509CertificateBuilder.generateEcIdentity("ShareLish-recv-4b")
        val clientIdentity = X509CertificateBuilder.generateEcIdentity("ShareLish-send-4b")
        val serverTrust = InMemoryTrustedPeerStore().apply {
            trustPeer("dev_sender", "Sender", clientIdentity.fingerprintSha256, 1L)
        }
        val clientTrust = InMemoryTrustedPeerStore().apply {
            trustPeer("dev_receiver", "Receiver", serverIdentity.fingerprintSha256, 1L)
        }
        val serverTls = MutualTlsTransportConfig(fixedProvider(serverIdentity), serverTrust)
        val clientTls = MutualTlsTransportConfig(fixedProvider(clientIdentity), clientTrust)

        val (file, data) = createDeterministicFile("tls_resume.bin", 4 * chunkSize + 100)
        val tid = "tr_03_tls"
        val verifiedHashes = seedPartialStaging(tid, "f1", data, verifiedChunkCount = 2)
        val meta = ResumableFileMetadata(
            fileId = "f1",
            sanitizedFileName = file.name,
            sourceRef = file.absolutePath,
            sizeBytes = data.size.toLong(),
            chunkSizeBytes = chunkSize,
            totalChunkCount = 5,
            verifiedBytes = (2 * chunkSize).toLong(),
            verifiedChunkHashes = verifiedHashes,
            sourceFingerprintSha256 = sha256(data),
            sourceLastModifiedMillis = file.lastModified()
        )
        val writer = LocalDirectoryStorageTarget(receiverDir, minFreeHeadroomBytes = 0L)
        val senderStore = InMemoryTransferRecoveryStore()
        val receiverStore = InMemoryTransferRecoveryStore()
        val engine = TransferResumeEngine()

        // Create a real mutual-TLS loopback session for the resume attempt
        val sslServer = serverTls.createServerSocket(
            deviceId = "dev_receiver",
            requestedPort = 0,
            backlog = 1
        )
        sslServer.use { ss ->
            val rxDeferred = async(Dispatchers.IO) {
                val accepted = ss.accept()
                accepted.use { s ->
                    val info = serverTls.verifyServerHandshake(s, "dev_receiver", 5_000)
                    val rxHs = ResumeHandshakeContext(
                        sessionId = "tls_sess_fresh_2",
                        sessionToken = "fresh_ephemeral_token_03",
                        localDeviceId = "dev_receiver",
                        peerDeviceId = "dev_sender",
                        peerName = "Sender",
                        localCertFingerprintSha256 = info.localFingerprintSha256,
                        peerCertFingerprintSha256 = info.peerFingerprintSha256,
                        tlsProtocol = info.protocol
                    )
                    engine.receiveResumable(
                        s.getInputStream(), s.getOutputStream(), rxHs,
                        makeJournal(tid, listOf(meta.copy(sourceRef = "")), TransferDirection.RECEIVED, clientIdentity.fingerprintSha256),
                        writer, receiverStore, TransferCancellationManager()
                    ) {}
                }
            }
            val rawClient = Socket("127.0.0.1", ss.localPort)
            val (clientSock, info) = clientTls.wrapAndHandshakeClient(
                rawSocket = rawClient,
                hostAddress = "127.0.0.1",
                port = ss.localPort,
                localDeviceId = "dev_sender",
                expectedPeerDeviceId = "dev_receiver",
                handshakeTimeoutMs = 5_000
            )
            val tx = clientSock.use { s ->
                val txHs = ResumeHandshakeContext(
                    sessionId = "tls_sess_fresh_2",
                    sessionToken = "fresh_ephemeral_token_03",
                    localDeviceId = "dev_sender",
                    peerDeviceId = "dev_receiver",
                    peerName = "Receiver",
                    localCertFingerprintSha256 = info.localFingerprintSha256,
                    peerCertFingerprintSha256 = info.peerFingerprintSha256,
                    tlsProtocol = info.protocol
                )
                engine.sendResumable(
                    s.getInputStream(), s.getOutputStream(), txHs,
                    makeJournal(tid, listOf(meta), peerCertFp = serverIdentity.fingerprintSha256),
                    LocalFileStreamReader(), senderStore, TransferCancellationManager()
                ) {}
            }
            val rx = rxDeferred.await()
            assertTrue(tx is ResumeSessionState.Completed)
            assertTrue(rx is ResumeSessionState.Completed)
            assertEquals(2, (tx as ResumeSessionState.Completed).skippedVerifiedChunks)
            assertArrayEquals(data, File(receiverDir, file.name).readBytes())
        }
    }

    // 4. Process death recovery preserves resumable journal & staging `.part`
    @Test
    fun `04 process death preserves resumable journal and part staging file`() = runBlocking {
        val store = InMemoryTransferRecoveryStore()
        val writer = LocalDirectoryStorageTarget(receiverDir, minFreeHeadroomBytes = 0L)
        val tid = "tr_04_death"
        val data = ByteArray(3 * chunkSize).also { SecureRandom().nextBytes(it) }
        val hashes = seedPartialStaging(tid, "f1", data, verifiedChunkCount = 1)
        val orphanPart = writer.resolveCanonicalStagingFile("tr_orphan_dead", "fx")
        orphanPart.writeBytes(ByteArray(128))

        val resumableJournal = makeJournal(
            tid,
            listOf(
                ResumableFileMetadata(
                    fileId = "f1",
                    sanitizedFileName = "movie.mp4",
                    sizeBytes = data.size.toLong(),
                    chunkSizeBytes = chunkSize,
                    totalChunkCount = 3,
                    verifiedBytes = chunkSize.toLong(),
                    verifiedChunkHashes = hashes
                )
            ),
            direction = TransferDirection.RECEIVED
        ).copy(status = TransferResumeStatus.RESUMING)
        store.saveActiveJournal(resumableJournal)

        val repo = DefaultTransferRepository(streamWriter = writer, recoveryStore = store)
        val recovered = repo.recoverInterruptedTransferIfNeeded()

        assertTrue(recovered)
        assertTrue(writer.stagingFileExists(tid, "f1")) // preserved!
        assertFalse(orphanPart.exists()) // unrelated orphan cleaned!
        val list = repo.resumableTransfers.value
        assertEquals(1, list.size)
        assertEquals(TransferResumeStatus.WAITING_RECONNECT, list.first().status)
        assertEquals(33, list.first().verifiedProgressPercent)
        assertEquals(TransferState.RESUMABLE, repo.transferHistory.firstOrNull()?.firstOrNull()?.state)
    }

    // 5. App restart reloads durable codec journal accurately
    @Test
    fun `05 app restart round trips durable journal via ResumeJournalCodec`() {
        val data = ByteArray(4 * chunkSize).also { SecureRandom().nextBytes(it) }
        val hashes = computeChunkHashes(data).take(2)
        val original = makeJournal(
            "tr_05_restart",
            listOf(
                ResumableFileMetadata(
                    fileId = "f1",
                    sanitizedFileName = "dokumen_penting.pdf",
                    sourceRef = "/storage/emulated/0/dokumen_penting.pdf",
                    sizeBytes = data.size.toLong(),
                    mimeType = "application/pdf",
                    chunkSizeBytes = chunkSize,
                    totalChunkCount = 4,
                    verifiedBytes = (2 * chunkSize).toLong(),
                    verifiedChunkHashes = hashes,
                    sourceFingerprintSha256 = sha256(data),
                    sourceLastModifiedMillis = 123456789L
                )
            ),
            peerCertFp = "c".repeat(64)
        )
        val encoded = ResumeJournalCodec.encodeToBase64(original)
        val decoded = ResumeJournalCodec.decodeFromBase64(encoded)

        assertNotNull(decoded)
        assertEquals(original, decoded)
        assertEquals(50, decoded!!.verifiedProgressPercent)
    }

    // 6. Multi-file resume skips completed file, resumes partial file, sends pending file
    @Test
    fun `06 multi file resume skips completed resumes partial and sends pending`() = runBlocking {
        val (f1, d1) = createDeterministicFile("done.txt", chunkSize, 1L)
        val (f2, d2) = createDeterministicFile("partial.bin", 4 * chunkSize, 2L)
        val (f3, d3) = createDeterministicFile("pending.bin", 2 * chunkSize, 3L)
        val tid = "tr_06_multi"

        // f1 already committed on receiver
        File(receiverDir, f1.name).writeBytes(d1)
        // f2 partially staged (2 of 4 chunks)
        val f2Hashes = seedPartialStaging(tid, "f2", d2, verifiedChunkCount = 2)

        val m1 = ResumableFileMetadata("f1", f1.name, f1.absolutePath, d1.size.toLong(), chunkSizeBytes = chunkSize, totalChunkCount = 1, verifiedBytes = d1.size.toLong(), verifiedChunkHashes = computeChunkHashes(d1), sourceFingerprintSha256 = sha256(d1), isCompletedAndCommitted = true, savedDisplayName = f1.name, sourceLastModifiedMillis = f1.lastModified())
        val m2 = ResumableFileMetadata("f2", f2.name, f2.absolutePath, d2.size.toLong(), chunkSizeBytes = chunkSize, totalChunkCount = 4, verifiedBytes = (2 * chunkSize).toLong(), verifiedChunkHashes = f2Hashes, sourceFingerprintSha256 = sha256(d2), sourceLastModifiedMillis = f2.lastModified())
        val m3 = ResumableFileMetadata("f3", f3.name, f3.absolutePath, d3.size.toLong(), chunkSizeBytes = chunkSize, totalChunkCount = 2, sourceFingerprintSha256 = sha256(d3), sourceLastModifiedMillis = f3.lastModified())

        val (cSock, sSock) = loopbackSocketPair()
        val (sHs, rHs) = makeHandshakes()
        val engine = TransferResumeEngine()
        val writer = LocalDirectoryStorageTarget(receiverDir, minFreeHeadroomBytes = 0L)
        cSock.use { cs ->
            sSock.use { ss ->
                val rxDeferred = async(Dispatchers.IO) {
                    engine.receiveResumable(
                        ss.getInputStream(), ss.getOutputStream(), rHs,
                        makeJournal(tid, listOf(m1.copy(sourceRef = ""), m2.copy(sourceRef = ""), m3.copy(sourceRef = "")), TransferDirection.RECEIVED),
                        writer, InMemoryTransferRecoveryStore(), TransferCancellationManager()
                    ) {}
                }
                val tx = engine.sendResumable(
                    cs.getInputStream(), cs.getOutputStream(), sHs,
                    makeJournal(tid, listOf(m1, m2, m3)),
                    LocalFileStreamReader(), InMemoryTransferRecoveryStore(), TransferCancellationManager()
                ) {}
                val rx = rxDeferred.await()

                assertTrue(tx is ResumeSessionState.Completed)
                assertTrue(rx is ResumeSessionState.Completed)
                // 1 chunk from completed f1 + 2 verified chunks from f2 = 3 skipped
                assertEquals(3, (tx as ResumeSessionState.Completed).skippedVerifiedChunks)
                // 2 remaining chunks from f2 + 2 chunks from f3 = 4 sent
                assertEquals(4, tx.resentChunks)
                assertArrayEquals(d1, File(receiverDir, f1.name).readBytes())
                assertArrayEquals(d2, File(receiverDir, f2.name).readBytes())
                assertArrayEquals(d3, File(receiverDir, f3.name).readBytes())
            }
        }
    }

    // 7. Verified chunks are NOT resent
    @Test
    fun `07 verified chunks already present on receiver are not resent`() = runBlocking {
        val (file, data) = createDeterministicFile("skip_verified.bin", 5 * chunkSize)
        val tid = "tr_07"
        val hashes = seedPartialStaging(tid, "f1", data, verifiedChunkCount = 4)
        val meta = ResumableFileMetadata(
            "f1", file.name, file.absolutePath, data.size.toLong(),
            chunkSizeBytes = chunkSize, totalChunkCount = 5,
            verifiedBytes = (4 * chunkSize).toLong(), verifiedChunkHashes = hashes,
            sourceFingerprintSha256 = sha256(data), sourceLastModifiedMillis = file.lastModified()
        )
        val (cSock, sSock) = loopbackSocketPair()
        val (sHs, rHs) = makeHandshakes()
        val engine = TransferResumeEngine()
        val writer = LocalDirectoryStorageTarget(receiverDir, minFreeHeadroomBytes = 0L)
        cSock.use { cs ->
            sSock.use { ss ->
                val rxDeferred = async(Dispatchers.IO) {
                    engine.receiveResumable(
                        ss.getInputStream(), ss.getOutputStream(), rHs,
                        makeJournal(tid, listOf(meta.copy(sourceRef = "")), TransferDirection.RECEIVED),
                        writer, InMemoryTransferRecoveryStore(), TransferCancellationManager()
                    ) {}
                }
                val tx = engine.sendResumable(
                    cs.getInputStream(), cs.getOutputStream(), sHs,
                    makeJournal(tid, listOf(meta)),
                    LocalFileStreamReader(), InMemoryTransferRecoveryStore(), TransferCancellationManager()
                ) {}
                rxDeferred.await()

                val completed = tx as ResumeSessionState.Completed
                assertEquals(4, completed.skippedVerifiedChunks)
                assertEquals(1, completed.resentChunks)
            }
        }
    }

    // 8. Corrupted chunk in `.part` is detected via SHA-256 and resent
    @Test
    fun `08 corrupted chunk in staging file is detected and resent`() = runBlocking {
        val (file, data) = createDeterministicFile("corrupt_chunk.bin", 4 * chunkSize)
        val tid = "tr_08"
        val hashes = seedPartialStaging(tid, "f1", data, verifiedChunkCount = 3)
        // Corrupt byte inside chunk index 1 on disk
        val writer = LocalDirectoryStorageTarget(receiverDir, minFreeHeadroomBytes = 0L)
        val partFile = writer.resolveCanonicalStagingFile(tid, "f1")
        val bytes = partFile.readBytes()
        bytes[chunkSize + 10] = (bytes[chunkSize + 10].toInt() xor 0xFF).toByte()
        partFile.writeBytes(bytes)

        val meta = ResumableFileMetadata(
            "f1", file.name, file.absolutePath, data.size.toLong(),
            chunkSizeBytes = chunkSize, totalChunkCount = 4,
            verifiedBytes = (3 * chunkSize).toLong(), verifiedChunkHashes = hashes,
            sourceFingerprintSha256 = sha256(data), sourceLastModifiedMillis = file.lastModified()
        )
        val (cSock, sSock) = loopbackSocketPair()
        val (sHs, rHs) = makeHandshakes()
        val engine = TransferResumeEngine()
        cSock.use { cs ->
            sSock.use { ss ->
                val rxDeferred = async(Dispatchers.IO) {
                    engine.receiveResumable(
                        ss.getInputStream(), ss.getOutputStream(), rHs,
                        makeJournal(tid, listOf(meta.copy(sourceRef = "")), TransferDirection.RECEIVED),
                        writer, InMemoryTransferRecoveryStore(), TransferCancellationManager()
                    ) {}
                }
                val tx = engine.sendResumable(
                    cs.getInputStream(), cs.getOutputStream(), sHs,
                    makeJournal(tid, listOf(meta)),
                    LocalFileStreamReader(), InMemoryTransferRecoveryStore(), TransferCancellationManager()
                ) {}
                rxDeferred.await()

                val completed = tx as ResumeSessionState.Completed
                // Chunks 0 and 2 valid (skipped = 2); corrupted chunk 1 + missing chunk 3 resent (resent = 2)
                assertEquals(2, completed.skippedVerifiedChunks)
                assertEquals(2, completed.resentChunks)
                assertArrayEquals(data, File(receiverDir, file.name).readBytes())
            }
        }
    }

    // 9. Source size changed rejects resume
    @Test
    fun `09 source file size changed rejects resume as SOURCE_CHANGED`() = runBlocking {
        val (file, data) = createDeterministicFile("changed.bin", 3 * chunkSize)
        val meta = ResumableFileMetadata(
            "f1", file.name, file.absolutePath, data.size.toLong(),
            chunkSizeBytes = chunkSize, totalChunkCount = 3,
            sourceFingerprintSha256 = sha256(data), sourceLastModifiedMillis = file.lastModified()
        )
        // Modify source file size
        file.writeBytes(data + ByteArray(64))
        val (cSock, sSock) = loopbackSocketPair()
        val (sHs, _) = makeHandshakes()
        cSock.use { cs ->
            sSock.use {
                val res = TransferResumeEngine().sendResumable(
                    cs.getInputStream(), cs.getOutputStream(), sHs,
                    makeJournal("tr_09", listOf(meta)),
                    LocalFileStreamReader(), InMemoryTransferRecoveryStore(), TransferCancellationManager()
                ) {}
                assertTrue(res is ResumeSessionState.Invalid)
                assertEquals(ResumeErrorCode.SOURCE_CHANGED, (res as ResumeSessionState.Invalid).errorCode)
            }
        }
    }

    // 10. Source file unavailable/deleted rejects resume
    @Test
    fun `10 source file deleted rejects resume as SOURCE_UNAVAILABLE`() = runBlocking {
        val (file, data) = createDeterministicFile("gone.bin", 2 * chunkSize)
        val meta = ResumableFileMetadata(
            "f1", file.name, file.absolutePath, data.size.toLong(),
            chunkSizeBytes = chunkSize, totalChunkCount = 2
        )
        file.delete()
        val (cSock, sSock) = loopbackSocketPair()
        val (sHs, _) = makeHandshakes()
        cSock.use { cs ->
            sSock.use {
                val res = TransferResumeEngine().sendResumable(
                    cs.getInputStream(), cs.getOutputStream(), sHs,
                    makeJournal("tr_10", listOf(meta)),
                    LocalFileStreamReader(), InMemoryTransferRecoveryStore(), TransferCancellationManager()
                ) {}
                assertTrue(res is ResumeSessionState.Invalid)
                assertEquals(ResumeErrorCode.SOURCE_UNAVAILABLE, (res as ResumeSessionState.Invalid).errorCode)
            }
        }
    }

    // 11. Staging file exceeding expected size is rejected
    @Test
    fun `11 staging file exceeding expected size rejects resume as STAGING_SIZE_EXCEEDED`() = runBlocking {
        val (file, data) = createDeterministicFile("oversized.bin", 2 * chunkSize)
        val tid = "tr_11"
        val writer = LocalDirectoryStorageTarget(receiverDir, minFreeHeadroomBytes = 0L)
        writer.resolveCanonicalStagingFile(tid, "f1").writeBytes(ByteArray(data.size + 1024))

        val meta = ResumableFileMetadata(
            "f1", file.name, file.absolutePath, data.size.toLong(),
            chunkSizeBytes = chunkSize, totalChunkCount = 2,
            sourceLastModifiedMillis = file.lastModified()
        )
        val (cSock, sSock) = loopbackSocketPair()
        val (sHs, rHs) = makeHandshakes()
        val engine = TransferResumeEngine()
        cSock.use { cs ->
            sSock.use { ss ->
                val rxDeferred = async(Dispatchers.IO) {
                    engine.receiveResumable(
                        ss.getInputStream(), ss.getOutputStream(), rHs,
                        makeJournal(tid, listOf(meta.copy(sourceRef = "")), TransferDirection.RECEIVED),
                        writer, InMemoryTransferRecoveryStore(), TransferCancellationManager()
                    ) {}
                }
                val tx = engine.sendResumable(
                    cs.getInputStream(), cs.getOutputStream(), sHs,
                    makeJournal(tid, listOf(meta)),
                    LocalFileStreamReader(), InMemoryTransferRecoveryStore(), TransferCancellationManager()
                ) {}
                val rx = rxDeferred.await()
                assertEquals(ResumeErrorCode.STAGING_SIZE_EXCEEDED, (rx as ResumeSessionState.Invalid).errorCode)
                assertEquals(ResumeErrorCode.STAGING_SIZE_EXCEEDED, (tx as ResumeSessionState.Invalid).errorCode)
            }
        }
    }

    // 12. Corrupted journal bytes return null safely
    @Test
    fun `12 corrupted journal payload returns null without throwing`() {
        assertNull(ResumeJournalCodec.decodeFromBase64(""))
        assertNull(ResumeJournalCodec.decodeFromBase64("not_valid_base64!!!"))
        assertNull(ResumeJournalCodec.decodeFromBase64("AAAA"))
        val valid = ResumeJournalCodec.encodeToBase64(
            makeJournal("tr_12", listOf(ResumableFileMetadata("f1", "a.bin", "", 1024, chunkSizeBytes = chunkSize, totalChunkCount = 1)))
        )
        val tampered = valid.substring(0, valid.length - 4) + "ZZZZ"
        assertNull(ResumeJournalCodec.decodeFromBase64(tampered))
    }

    // 13. Invalid resume authorization proof rejected
    @Test
    fun `13 invalid resume authorization proof is rejected as INVALID_AUTHORIZATION`() = runBlocking {
        val (_, data) = createDeterministicFile("auth_fail.bin", 2 * chunkSize)
        val tid = "tr_13"
        val meta = ResumableFileMetadata(
            "f1", "auth_fail.bin", "", data.size.toLong(),
            chunkSizeBytes = chunkSize, totalChunkCount = 2
        )
        val (sHs, rHs) = makeHandshakes()
        val (cSock, sSock) = loopbackSocketPair()
        val writer = LocalDirectoryStorageTarget(receiverDir, minFreeHeadroomBytes = 0L)
        cSock.use { cs ->
            sSock.use { ss ->
                val rxDeferred = async(Dispatchers.IO) {
                    TransferResumeEngine().receiveResumable(
                        ss.getInputStream(), ss.getOutputStream(), rHs,
                        makeJournal(tid, listOf(meta), TransferDirection.RECEIVED),
                        writer, InMemoryTransferRecoveryStore(), TransferCancellationManager()
                    ) {}
                }
                // Manually send manifest + forged auth proof
                val manifest = com.example.core.transfer.ResumeManifestPayload(
                    tid, RESUME_METADATA_VERSION, sHs.localDeviceId, sHs.peerDeviceId, chunkSize,
                    listOf(com.example.core.transfer.ResumeManifestFileItem("f1", "auth_fail.bin", data.size.toLong(), "application/octet-stream", 2, ""))
                )
                TransferProtocol.writeFrame(
                    cs.getOutputStream(),
                    ProtocolFrame(type = ProtocolMessageType.RESUME_MANIFEST, deviceId = sHs.localDeviceId, sessionId = sHs.sessionId, requestId = tid, payload = ResumeProtocolCodec.encodeResumeManifest(manifest))
                )
                val statusFrame = TransferProtocol.readFrame(cs.getInputStream())
                val status = ResumeProtocolCodec.decodeStatusResponse(statusFrame.payload)
                val forgedDigest = TransferResumeEngine().computeChunkStateDigest(mapOf("f1" to emptySet()))
                TransferProtocol.writeFrame(
                    cs.getOutputStream(),
                    ProtocolFrame(
                        type = ProtocolMessageType.RESUME_AUTH_PROOF,
                        deviceId = sHs.localDeviceId,
                        sessionId = sHs.sessionId,
                        requestId = tid,
                        payload = ResumeProtocolCodec.encodeAuthProof(
                            ResumeAuthProofPayload(tid, status.resumeNonce, forgedDigest, "FORGED_HMAC_PROOF")
                        )
                    )
                )
                val rx = rxDeferred.await()
                assertTrue(rx is ResumeSessionState.Invalid)
                assertEquals(ResumeErrorCode.INVALID_AUTHORIZATION, (rx as ResumeSessionState.Invalid).errorCode)
            }
        }
    }

    // 14. Unsupported peer rejects resume cleanly without sending resume frames
    @Test
    fun `14 unsupported peer does not negotiate resume capability`() = runBlocking {
        val (file, data) = createDeterministicFile("legacy.bin", 2 * chunkSize)
        val meta = ResumableFileMetadata(
            "f1", file.name, file.absolutePath, data.size.toLong(),
            chunkSizeBytes = chunkSize, totalChunkCount = 2, sourceLastModifiedMillis = file.lastModified()
        )
        val (sHs, _) = makeHandshakes(receiverCaps = ResumeCapabilities.LEGACY_UNSUPPORTED)
        val (cSock, sSock) = loopbackSocketPair()
        cSock.use { cs ->
            sSock.use {
                val res = TransferResumeEngine().sendResumable(
                    cs.getInputStream(), cs.getOutputStream(), sHs,
                    makeJournal("tr_14", listOf(meta)),
                    LocalFileStreamReader(), InMemoryTransferRecoveryStore(), TransferCancellationManager()
                ) {}
                assertTrue(res is ResumeSessionState.Invalid)
                assertEquals(ResumeErrorCode.UNSUPPORTED_BY_PEER, (res as ResumeSessionState.Invalid).errorCode)
            }
        }
    }

    // 15. Replayed resume request rejected by ResumeReplayGuard
    @Test
    fun `15 replayed resume request nonce is rejected by ResumeReplayGuard`() {
        val guard = ResumeReplayGuard()
        assertTrue(guard.tryConsume("tr_15", "nonce_once"))
        assertFalse(guard.tryConsume("tr_15", "nonce_once")) // replay blocked!
        assertTrue(guard.tryConsume("tr_15", "nonce_twice"))
        assertTrue(guard.tryConsume("tr_other", "nonce_once"))
    }

    // 16. Peer certificate fingerprint change rejects resume
    @Test
    fun `16 peer certificate fingerprint change rejects resume`() = runBlocking {
        val (file, data) = createDeterministicFile("cert_changed.bin", 2 * chunkSize)
        val meta = ResumableFileMetadata(
            "f1", file.name, file.absolutePath, data.size.toLong(),
            chunkSizeBytes = chunkSize, totalChunkCount = 2, sourceLastModifiedMillis = file.lastModified()
        )
        val (sHs, _) = makeHandshakes(receiverCertFp = "f".repeat(64))
        val journal = makeJournal("tr_16", listOf(meta), peerCertFp = "b".repeat(64))
        val (cSock, sSock) = loopbackSocketPair()
        cSock.use { cs ->
            sSock.use {
                val res = TransferResumeEngine().sendResumable(
                    cs.getInputStream(), cs.getOutputStream(), sHs, journal,
                    LocalFileStreamReader(), InMemoryTransferRecoveryStore(), TransferCancellationManager()
                ) {}
                assertTrue(res is ResumeSessionState.Invalid)
                assertEquals(ResumeErrorCode.PEER_CERTIFICATE_CHANGED, (res as ResumeSessionState.Invalid).errorCode)
            }
        }
    }

    // 17. Cancel during resume preserves staging until explicit user delete
    @Test
    fun `17 cancel during resume preserves staging until explicit delete`() = runBlocking {
        val (file, data) = createDeterministicFile("cancel_resume.bin", 4 * chunkSize)
        val tid = "tr_17"
        val hashes = seedPartialStaging(tid, "f1", data, verifiedChunkCount = 1)
        val meta = ResumableFileMetadata(
            "f1", file.name, file.absolutePath, data.size.toLong(),
            chunkSizeBytes = chunkSize, totalChunkCount = 4,
            verifiedBytes = chunkSize.toLong(), verifiedChunkHashes = hashes,
            sourceLastModifiedMillis = file.lastModified()
        )
        val writer = LocalDirectoryStorageTarget(receiverDir, minFreeHeadroomBytes = 0L)
        val store = InMemoryTransferRecoveryStore().apply {
            saveResumableJournal(makeJournal(tid, listOf(meta.copy(sourceRef = "")), TransferDirection.RECEIVED))
        }
        val cancelMgr = TransferCancellationManager()
        val (cSock, sSock) = loopbackSocketPair()
        val (sHs, rHs) = makeHandshakes()
        val engine = TransferResumeEngine()

        cSock.use { cs ->
            sSock.use { ss ->
                val rxDeferred = async(Dispatchers.IO) {
                    engine.receiveResumable(
                        ss.getInputStream(), ss.getOutputStream(), rHs,
                        makeJournal(tid, listOf(meta.copy(sourceRef = "")), TransferDirection.RECEIVED),
                        writer, store, TransferCancellationManager()
                    ) {}
                }
                val tx = engine.sendResumable(
                    cs.getInputStream(), cs.getOutputStream(), sHs,
                    makeJournal(tid, listOf(meta)),
                    LocalFileStreamReader(), InMemoryTransferRecoveryStore(), cancelMgr
                ) { state ->
                    if (state is ResumeSessionState.Resuming) {
                        cancelMgr.requestCancel("User cancelled")
                    }
                }
                rxDeferred.await()
                assertTrue(tx is ResumeSessionState.Cancelled)
                // Staging `.part` must still exist until user explicitly deletes it!
                assertTrue(writer.stagingFileExists(tid, "f1"))
                assertNotNull(store.readResumableJournal(tid))

                val repo = DefaultTransferRepository(streamWriter = writer, recoveryStore = store)
                repo.deleteResumableTransfer(tid)
                assertFalse(writer.stagingFileExists(tid, "f1"))
                assertNull(store.readResumableJournal(tid))
            }
        }
    }

    // 18. Final full-file SHA-256 mismatch prevents commit
    @Test
    fun `18 final full file SHA-256 mismatch aborts and prevents commit`() = runBlocking {
        val (file, data) = createDeterministicFile("bad_final_sha.bin", 2 * chunkSize)
        val tid = "tr_18"
        val wrongFinalSha = "0".repeat(64) // deliberately wrong expected full-file SHA-256
        val senderMeta = ResumableFileMetadata(
            "f1", file.name, file.absolutePath, data.size.toLong(),
            chunkSizeBytes = chunkSize, totalChunkCount = 2,
            sourceFingerprintSha256 = sha256(data),
            sourceLastModifiedMillis = file.lastModified()
        )
        val receiverMeta = senderMeta.copy(
            sourceRef = "",
            sourceFingerprintSha256 = wrongFinalSha
        )
        val writer = LocalDirectoryStorageTarget(receiverDir, minFreeHeadroomBytes = 0L)
        val (cSock, sSock) = loopbackSocketPair()
        val (sHs, rHs) = makeHandshakes()
        val engine = TransferResumeEngine()
        cSock.use { cs ->
            sSock.use { ss ->
                val rxDeferred = async(Dispatchers.IO) {
                    engine.receiveResumable(
                        ss.getInputStream(), ss.getOutputStream(), rHs,
                        makeJournal(tid, listOf(receiverMeta), TransferDirection.RECEIVED),
                        writer, InMemoryTransferRecoveryStore(), TransferCancellationManager()
                    ) {}
                }
                val tx = engine.sendResumable(
                    cs.getInputStream(), cs.getOutputStream(), sHs,
                    makeJournal(tid, listOf(senderMeta)),
                    LocalFileStreamReader(), InMemoryTransferRecoveryStore(), TransferCancellationManager()
                ) {}
                if (tx is ResumeSessionState.Invalid && rxDeferred.isActive) {
                    runCatching { cs.close() }
                }
                val rx = rxDeferred.await()

                assertEquals(ResumeErrorCode.FINAL_SHA256_MISMATCH, (rx as ResumeSessionState.Failed).errorCode)
                assertEquals(ResumeErrorCode.FINAL_SHA256_MISMATCH, (tx as ResumeSessionState.Failed).errorCode)
                assertFalse(File(receiverDir, file.name).exists()) // MUST NOT commit!
            }
        }
    }

    // 19. Atomic commit & fd.sync() after resume
    @Test
    fun `19 atomic commit removes part file and exposes exact final file after resume`() = runBlocking {
        val (file, data) = createDeterministicFile("atomic_final.bin", 3 * chunkSize + 77)
        val tid = "tr_19"
        val hashes = seedPartialStaging(tid, "f1", data, verifiedChunkCount = 1)
        val meta = ResumableFileMetadata(
            "f1", file.name, file.absolutePath, data.size.toLong(),
            chunkSizeBytes = chunkSize, totalChunkCount = 4,
            verifiedBytes = chunkSize.toLong(), verifiedChunkHashes = hashes,
            sourceFingerprintSha256 = sha256(data), sourceLastModifiedMillis = file.lastModified()
        )
        val writer = LocalDirectoryStorageTarget(receiverDir, minFreeHeadroomBytes = 0L)
        val (cSock, sSock) = loopbackSocketPair()
        val (sHs, rHs) = makeHandshakes()
        val engine = TransferResumeEngine()
        cSock.use { cs ->
            sSock.use { ss ->
                val rxDeferred = async(Dispatchers.IO) {
                    engine.receiveResumable(
                        ss.getInputStream(), ss.getOutputStream(), rHs,
                        makeJournal(tid, listOf(meta.copy(sourceRef = "")), TransferDirection.RECEIVED),
                        writer, InMemoryTransferRecoveryStore(), TransferCancellationManager()
                    ) {}
                }
                val tx = engine.sendResumable(
                    cs.getInputStream(), cs.getOutputStream(), sHs,
                    makeJournal(tid, listOf(meta)),
                    LocalFileStreamReader(), InMemoryTransferRecoveryStore(), TransferCancellationManager()
                ) {}
                rxDeferred.await()

                assertTrue(tx is ResumeSessionState.Completed)
                assertFalse(writer.stagingFileExists(tid, "f1")) // `.part` atomically renamed
                val committed = File(receiverDir, file.name)
                assertTrue(committed.isFile)
                assertArrayEquals(data, committed.readBytes())
                assertEquals(sha256(data), verifier.computeSha256(FileInputStream(committed)).second)
            }
        }
    }

    // 20. Normal v1 transfer compatibility intact
    @Test
    fun `20 normal v1 FileTransferEngine transfer remains completely compatible`() = runBlocking {
        val (file, data) = createDeterministicFile("v1_compat.bin", 3 * chunkSize + 99)
        val selected = listOf(
            SelectedLocalFile(
                fileId = "f_v1",
                uriString = file.absolutePath,
                displayName = file.name,
                sizeBytes = data.size.toLong(),
                mimeType = "application/octet-stream"
            )
        )
        val engine = FileTransferEngine(config = TransferConfig(chunkSizeBytes = chunkSize))
        val writer = LocalDirectoryStorageTarget(receiverDir, minFreeHeadroomBytes = 0L)
        val (cSock, sSock) = loopbackSocketPair()
        cSock.use { cs ->
            sSock.use { ss ->
                val rxDeferred = async(Dispatchers.IO) {
                    val manifestFrame = TransferProtocol.readFrame(ss.getInputStream())
                    engine.receiveTransfer(
                        manifestFrame = manifestFrame,
                        input = ss.getInputStream(),
                        output = ss.getOutputStream(),
                        localDeviceId = "dev_receiver",
                        sessionId = "sess_v1",
                        peerName = "Sender",
                        storageWriter = writer,
                        cancellationManager = TransferCancellationManager(),
                        onRequestApproval = { TransferApprovalDecision(true, DuplicateFilePolicy.AUTO_RENAME) },
                        onStateChanged = {}
                    )
                }
                val tx = engine.sendFiles(
                    input = cs.getInputStream(),
                    output = cs.getOutputStream(),
                    localDeviceId = "dev_sender",
                    sessionId = "sess_v1",
                    peerName = "Receiver",
                    selectedFiles = selected,
                    streamReader = LocalFileStreamReader(),
                    cancellationManager = TransferCancellationManager(),
                    onStateChanged = {}
                )
                val rx = rxDeferred.await()

                assertTrue(tx is TransferSessionState.Completed)
                assertTrue(rx is TransferSessionState.Completed)
                assertArrayEquals(data, File(receiverDir, file.name).readBytes())
            }
        }
    }
}

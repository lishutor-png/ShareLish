package com.example

import com.example.core.common.AppDispatchers
import com.example.core.network.tcp.ConnectionFailureReason
import com.example.core.network.tcp.ConnectionSessionManager
import com.example.core.network.tcp.ConnectionState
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
import com.example.core.storage.FileIntegrityVerifier
import com.example.core.storage.LocalDirectoryStorageTarget
import com.example.core.storage.LocalFileStreamReader
import com.example.core.transfer.SelectedLocalFile
import com.example.core.transfer.TransferConfig
import com.example.core.transfer.TransferSessionState
import com.example.data.repository.DefaultTransferRepository
import java.io.File
import java.io.FileInputStream
import java.net.Socket
import java.nio.file.Files
import java.util.Date
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Real mutual-TLS 1.2 / 1.3 loopback (127.0.0.1) integration tests for Stage 3C:
 * - Mutual TLS handshake succeeds & reports real negotiated TLS version
 * - First-connection SAS 6-digit verification code matches on both devices
 * - Rejecting SAS code aborts without saving trust on either device
 * - Changed certificate fingerprint triggers mandatory re-verification warning
 * - Strict untrusted peer mode rejects immediately inside TLS handshake
 * - Invalid (non-ShareLish CN) and expired X.509 certificates are rejected
 * - Plaintext client connecting to TLS server is rejected (NO plaintext fallback)
 * - Disconnect during TLS handshake fails cleanly with zero leaks
 * - Replayed session ID over TLS is rejected
 * - Full encrypted multi-file transfer streams over TLS with exact SHA-256 verification
 */
class TlsLoopbackIntegrationTest {

    private val ioDispatchers = object : AppDispatchers {
        override val io: CoroutineDispatcher = Dispatchers.IO
        override val default: CoroutineDispatcher = Dispatchers.Default
        override val main: CoroutineDispatcher = Dispatchers.Unconfined
    }

    private lateinit var tempRoot: File
    private lateinit var senderDir: File
    private lateinit var receiverDir: File
    private val verifier = FileIntegrityVerifier()

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("sharelish_3c_tls_test").toFile()
        senderDir = File(tempRoot, "sender").apply { mkdirs() }
        receiverDir = File(tempRoot, "receiver").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        tempRoot.deleteRecursively()
    }

    private fun fixedProvider(identity: DeviceCertificateIdentity) = object : DeviceCertificateIdentityProvider {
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
    fun `first connection mutual TLS displays identical SAS code, verifies both sides, pins trust, and skips code on reconnect`() =
        runBlocking<Unit> {
            val serverId = X509CertificateBuilder.generateEcIdentity("ShareLish-recv1")
            val clientId = X509CertificateBuilder.generateEcIdentity("ShareLish-send1")
            val serverTrust = InMemoryTrustedPeerStore()
            val clientTrust = InMemoryTrustedPeerStore()

            val serverTls = MutualTlsTransportConfig(fixedProvider(serverId), serverTrust)
            val clientTls = MutualTlsTransportConfig(fixedProvider(clientId), clientTrust)

            val serverSessions = ConnectionSessionManager()
            val clientSessions = ConnectionSessionManager()
            val server = TcpServerManager(
                sessionManager = serverSessions,
                dispatchers = ioDispatchers,
                transportSecurity = serverTls
            )
            val client = TcpClientManager(
                sessionManager = clientSessions,
                dispatchers = ioDispatchers,
                transportSecurity = clientTls
            )

            try {
                val port = server.startServer("recv_tls", "HP Penerima").getOrThrow()
                client.connect("127.0.0.1", port, "recv_tls", "HP Penerima", "send_tls", "HP Pengirim")

                // Receiver sees first-connection code verification
                val recvVerify = awaitState(serverSessions.connectionState) {
                    it is ConnectionState.AwaitingCodeVerification
                } as ConnectionState.AwaitingCodeVerification
                assertTrue(recvVerify.isIncoming)
                assertFalse(recvVerify.isFingerprintChanged)

                // Receiver approves code
                assertTrue(serverSessions.respondToVerificationCode(recvVerify.sessionId, approved = true))

                // Sender MUST also see the exact same 6-digit code
                val sendVerify = awaitState(clientSessions.connectionState) {
                    it is ConnectionState.AwaitingCodeVerification
                } as ConnectionState.AwaitingCodeVerification
                assertFalse(sendVerify.isIncoming)
                assertEquals(recvVerify.verificationCode, sendVerify.verificationCode)

                // Sender confirms code matches
                assertTrue(clientSessions.respondToVerificationCode(sendVerify.sessionId, approved = true))

                val srvConn = awaitState(serverSessions.connectionState) { it is ConnectionState.Connected } as ConnectionState.Connected
                val cliConn = awaitState(clientSessions.connectionState) { it is ConnectionState.Connected } as ConnectionState.Connected

                assertTrue(srvConn.session.isTlsEncrypted)
                assertTrue(cliConn.session.isTlsEncrypted)
                assertTrue(srvConn.session.tlsProtocol in listOf("TLSv1.2", "TLSv1.3"))
                assertEquals(srvConn.session.tlsProtocol, cliConn.session.tlsProtocol)
                assertEquals(PeerTrustStatus.TRUSTED, serverTrust.checkTrust("send_tls", clientId.fingerprintSha256))
                assertEquals(PeerTrustStatus.TRUSTED, clientTrust.checkTrust("recv_tls", serverId.fingerprintSha256))

                // Disconnect and reconnect -> already pinned peer skips SAS code comparison
                client.disconnectCurrent(sendByeFrame = true)
                awaitState(clientSessions.connectionState) { it is ConnectionState.Disconnected }
                awaitState(serverSessions.connectionState) { it is ConnectionState.Disconnected }

                client.connect("127.0.0.1", port, "recv_tls", "HP Penerima", "send_tls", "HP Pengirim")
                val secondApproval = awaitState(serverSessions.connectionState) {
                    it is ConnectionState.AwaitingApproval
                } as ConnectionState.AwaitingApproval
                assertTrue(secondApproval.isTlsVerified)
                assertTrue(serverSessions.respondToIncomingRequest(secondApproval.sessionId, approved = true))

                val reconnected = awaitState(clientSessions.connectionState) { it is ConnectionState.Connected } as ConnectionState.Connected
                assertTrue(reconnected.session.isTlsEncrypted)
            } finally {
                client.shutdown()
                server.shutdown()
            }
        }

    @Test
    fun `verification code mismatch rejection aborts cleanly and does NOT persist trust on either side`() =
        runBlocking<Unit> {
            val serverId = X509CertificateBuilder.generateEcIdentity("ShareLish-recvM")
            val clientId = X509CertificateBuilder.generateEcIdentity("ShareLish-sendM")
            val serverTrust = InMemoryTrustedPeerStore()
            val clientTrust = InMemoryTrustedPeerStore()

            val serverSessions = ConnectionSessionManager()
            val clientSessions = ConnectionSessionManager()
            val server = TcpServerManager(
                sessionManager = serverSessions,
                dispatchers = ioDispatchers,
                transportSecurity = MutualTlsTransportConfig(fixedProvider(serverId), serverTrust)
            )
            val client = TcpClientManager(
                sessionManager = clientSessions,
                dispatchers = ioDispatchers,
                transportSecurity = MutualTlsTransportConfig(fixedProvider(clientId), clientTrust)
            )

            try {
                val port = server.startServer("recv_m", "Penerima").getOrThrow()
                client.connect("127.0.0.1", port, "recv_m", "Penerima", "send_m", "Pengirim")

                val recvVerify = awaitState(serverSessions.connectionState) {
                    it is ConnectionState.AwaitingCodeVerification
                } as ConnectionState.AwaitingCodeVerification
                serverSessions.respondToVerificationCode(recvVerify.sessionId, approved = true)

                val sendVerify = awaitState(clientSessions.connectionState) {
                    it is ConnectionState.AwaitingCodeVerification
                } as ConnectionState.AwaitingCodeVerification
                // Sender says code does NOT match!
                clientSessions.respondToVerificationCode(sendVerify.sessionId, approved = false)

                awaitState(clientSessions.connectionState) { it is ConnectionState.Rejected }
                awaitState(serverSessions.connectionState) { it is ConnectionState.Rejected }

                // Critical security guarantee: neither side may trust the peer after mismatch!
                assertEquals(PeerTrustStatus.UNKNOWN, serverTrust.checkTrust("send_m", clientId.fingerprintSha256))
                assertEquals(PeerTrustStatus.UNKNOWN, clientTrust.checkTrust("recv_m", serverId.fingerprintSha256))
            } finally {
                client.shutdown()
                server.shutdown()
            }
        }

    @Test
    fun `changed certificate fingerprint triggers mandatory re-verification warning`() = runBlocking<Unit> {
        val serverOld = X509CertificateBuilder.generateEcIdentity("ShareLish-recvC")
        val serverRotated = X509CertificateBuilder.generateEcIdentity("ShareLish-recvC")
        val clientId = X509CertificateBuilder.generateEcIdentity("ShareLish-sendC")
        val serverTrust = InMemoryTrustedPeerStore()
        val clientTrust = InMemoryTrustedPeerStore()

        // Client previously trusted serverOld
        clientTrust.trustPeer("recv_c", "Penerima Lama", serverOld.fingerprintSha256)
        serverTrust.trustPeer("send_c", "Pengirim", clientId.fingerprintSha256)

        val serverSessions = ConnectionSessionManager()
        val clientSessions = ConnectionSessionManager()
        val server = TcpServerManager(
            sessionManager = serverSessions,
            dispatchers = ioDispatchers,
            transportSecurity = MutualTlsTransportConfig(fixedProvider(serverRotated), serverTrust)
        )
        val client = TcpClientManager(
            sessionManager = clientSessions,
            dispatchers = ioDispatchers,
            transportSecurity = MutualTlsTransportConfig(fixedProvider(clientId), clientTrust)
        )

        try {
            val port = server.startServer("recv_c", "Penerima Baru").getOrThrow()
            client.connect("127.0.0.1", port, "recv_c", "Penerima Baru", "send_c", "Pengirim")

            val approval = awaitState(serverSessions.connectionState) {
                it is ConnectionState.AwaitingApproval
            } as ConnectionState.AwaitingApproval
            serverSessions.respondToIncomingRequest(approval.sessionId, approved = true)

            // Client MUST detect fingerprint change and force re-verification!
            val clientVerify = awaitState(clientSessions.connectionState) {
                it is ConnectionState.AwaitingCodeVerification
            } as ConnectionState.AwaitingCodeVerification
            assertTrue(clientVerify.isFingerprintChanged)
            clientSessions.respondToVerificationCode(clientVerify.sessionId, approved = false)
            awaitState(clientSessions.connectionState) { it is ConnectionState.Rejected }
            // Old pin must NOT have been silently replaced!
            assertEquals(PeerTrustStatus.FINGERPRINT_CHANGED, clientTrust.checkTrust("recv_c", serverRotated.fingerprintSha256))
        } finally {
            client.shutdown()
            server.shutdown()
        }
    }

    @Test
    fun `rejects expired server certificate during TLS handshake with CERTIFICATE_EXPIRED`() = runBlocking<Unit> {
        val now = System.currentTimeMillis()
        val expiredServer = X509CertificateBuilder.generateEcIdentity(
            commonName = "ShareLish-expiredSrv",
            notBefore = Date(now - 10_000_000L),
            notAfter = Date(now - 1_000_000L)
        )
        val validClient = X509CertificateBuilder.generateEcIdentity("ShareLish-validCli")

        val server = TcpServerManager(
            sessionManager = ConnectionSessionManager(),
            dispatchers = ioDispatchers,
            transportSecurity = MutualTlsTransportConfig(fixedProvider(expiredServer), InMemoryTrustedPeerStore())
        )
        val clientSessions = ConnectionSessionManager()
        val client = TcpClientManager(
            sessionManager = clientSessions,
            dispatchers = ioDispatchers,
            transportSecurity = MutualTlsTransportConfig(fixedProvider(validClient), InMemoryTrustedPeerStore())
        )

        try {
            val port = server.startServer("srv_exp", "Expired").getOrThrow()
            client.connect("127.0.0.1", port, "srv_exp", "Expired", "cli_ok", "Valid")

            val failed = awaitState(clientSessions.connectionState) {
                it is ConnectionState.Failed
            } as ConnectionState.Failed
            assertEquals(ConnectionFailureReason.CERTIFICATE_EXPIRED, failed.reason)
        } finally {
            client.shutdown()
            server.shutdown()
        }
    }

    @Test
    fun `rejects invalid non-ShareLish peer certificate during TLS handshake`() = runBlocking<Unit> {
        val rogueServer = X509CertificateBuilder.generateEcIdentity(commonName = "UntrustedHost.local")
        val validClient = X509CertificateBuilder.generateEcIdentity("ShareLish-validCli2")

        val server = TcpServerManager(
            sessionManager = ConnectionSessionManager(),
            dispatchers = ioDispatchers,
            transportSecurity = MutualTlsTransportConfig(
                fixedProvider(rogueServer),
                InMemoryTrustedPeerStore(),
                requireShareLishPrefix = false // Server accepts itself, client strictly validates!
            )
        )
        val clientSessions = ConnectionSessionManager()
        val client = TcpClientManager(
            sessionManager = clientSessions,
            dispatchers = ioDispatchers,
            transportSecurity = MutualTlsTransportConfig(
                fixedProvider(validClient),
                InMemoryTrustedPeerStore(),
                requireShareLishPrefix = true
            )
        )

        try {
            val port = server.startServer("srv_bad", "Rogue").getOrThrow()
            client.connect("127.0.0.1", port, "srv_bad", "Rogue", "cli_ok2", "Valid")

            val failed = awaitState(clientSessions.connectionState) {
                it is ConnectionState.Failed
            } as ConnectionState.Failed
            assertEquals(ConnectionFailureReason.CERTIFICATE_INVALID, failed.reason)
        } finally {
            client.shutdown()
            server.shutdown()
        }
    }

    @Test
    fun `strict pinned mode rejects untrusted peer inside TLS handshake itself`() = runBlocking<Unit> {
        val serverId = X509CertificateBuilder.generateEcIdentity("ShareLish-srvStrict")
        val clientId = X509CertificateBuilder.generateEcIdentity("ShareLish-cliStrict")

        val server = TcpServerManager(
            sessionManager = ConnectionSessionManager(),
            dispatchers = ioDispatchers,
            transportSecurity = MutualTlsTransportConfig(fixedProvider(serverId), InMemoryTrustedPeerStore())
        )
        val clientSessions = ConnectionSessionManager()
        val client = TcpClientManager(
            sessionManager = clientSessions,
            dispatchers = ioDispatchers,
            transportSecurity = MutualTlsTransportConfig(
                identityProvider = fixedProvider(clientId),
                trustedPeerStore = InMemoryTrustedPeerStore(),
                rejectUntrustedInHandshake = true
            )
        )

        try {
            val port = server.startServer("srv_s", "StrictSrv").getOrThrow()
            client.connect("127.0.0.1", port, "srv_s", "StrictSrv", "cli_s", "StrictCli")

            val failed = awaitState(clientSessions.connectionState) {
                it is ConnectionState.Failed
            } as ConnectionState.Failed
            assertTrue(
                failed.reason == ConnectionFailureReason.UNTRUSTED_PEER ||
                    failed.reason == ConnectionFailureReason.TLS_HANDSHAKE_FAILED
            )
        } finally {
            client.shutdown()
            server.shutdown()
        }
    }

    @Test
    fun `TLS server rejects plaintext client with NO fallback`() = runBlocking<Unit> {
        val serverId = X509CertificateBuilder.generateEcIdentity("ShareLish-srvPlainReject")
        val serverSessions = ConnectionSessionManager()
        val server = TcpServerManager(
            sessionManager = serverSessions,
            dispatchers = ioDispatchers,
            transportSecurity = MutualTlsTransportConfig(fixedProvider(serverId), InMemoryTrustedPeerStore())
        )

        try {
            val port = server.startServer("srv_tls_only", "TLS Only").getOrThrow()
            Socket("127.0.0.1", port).use { plainSocket ->
                plainSocket.soTimeout = 3_000
                // Send unencrypted ShareLish HELLO frame
                TransferProtocol.writeFrame(
                    plainSocket.getOutputStream(),
                    ProtocolFrame(
                        type = ProtocolMessageType.HELLO,
                        deviceId = "plain_attacker",
                        sessionId = "plain_sess",
                        requestId = "plain_req"
                    )
                )
                // Server must NEVER respond with HELLO_ACK; must fail TLS handshake and close socket
                val readResult = runCatching { TransferProtocol.readFrame(plainSocket.getInputStream()) }
                assertTrue("Expected plaintext frame to be rejected!", readResult.isFailure)
            }
            val failed = awaitState(serverSessions.connectionState) {
                it is ConnectionState.Failed
            } as ConnectionState.Failed
            assertEquals(ConnectionFailureReason.TLS_HANDSHAKE_FAILED, failed.reason)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `abrupt disconnect during TLS handshake fails cleanly without hanging`() = runBlocking<Unit> {
        val serverId = X509CertificateBuilder.generateEcIdentity("ShareLish-srvDrop")
        val serverSessions = ConnectionSessionManager()
        val server = TcpServerManager(
            sessionManager = serverSessions,
            dispatchers = ioDispatchers,
            transportSecurity = MutualTlsTransportConfig(fixedProvider(serverId), InMemoryTrustedPeerStore())
        )

        try {
            val port = server.startServer("srv_drop", "Drop").getOrThrow()
            // Open socket, send partial garbage bytes, drop immediately
            Socket("127.0.0.1", port).use { s ->
                s.getOutputStream().write(byteArrayOf(0x16, 0x03, 0x03))
                s.getOutputStream().flush()
            }
            val failed = awaitState(serverSessions.connectionState) {
                it is ConnectionState.Failed
            } as ConnectionState.Failed
            assertEquals(ConnectionFailureReason.TLS_HANDSHAKE_FAILED, failed.reason)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `full multi-file transfer streams encrypted over mutual TLS 1_2 or 1_3 with exact SHA-256`() =
        runBlocking<Unit> {
            val serverId = X509CertificateBuilder.generateEcIdentity("ShareLish-srvFile")
            val clientId = X509CertificateBuilder.generateEcIdentity("ShareLish-cliFile")
            val serverTrust = InMemoryTrustedPeerStore()
            val clientTrust = InMemoryTrustedPeerStore()
            // Pre-pin both peers for direct encrypted transfer test
            serverTrust.trustPeer("cli_file", "Pengirim TLS", clientId.fingerprintSha256)
            clientTrust.trustPeer("srv_file", "Penerima TLS", serverId.fingerprintSha256)

            val docFile = File(senderDir, "rahasia.pdf").apply {
                writeBytes(ByteArray(512 * 1024) { ((it * 31) % 251).toByte() })
            }
            val txtFile = File(senderDir, "catatan_tls.txt").apply {
                writeText("Data rahasia terenkripsi TLS ShareLish!", Charsets.UTF_8)
            }
            val selected = listOf(docFile, txtFile).mapIndexed { i, f ->
                SelectedLocalFile("tf_$i", f.absolutePath, f.name, f.length(), "application/octet-stream")
            }

            val senderTransferRepo = DefaultTransferRepository(
                dispatchers = ioDispatchers,
                streamReader = LocalFileStreamReader(),
                fileTransferEngine = com.example.core.transfer.FileTransferEngine(
                    config = TransferConfig(chunkSizeBytes = 32 * 1024, minFreeSpaceHeadroomBytes = 1024L)
                )
            )
            val receiverTransferRepo = DefaultTransferRepository(
                dispatchers = ioDispatchers,
                streamWriter = LocalDirectoryStorageTarget(
                    baseDirectory = receiverDir,
                    availableBytesProvider = { 100L * 1024L * 1024L },
                    minFreeHeadroomBytes = 1024L
                ),
                fileTransferEngine = com.example.core.transfer.FileTransferEngine(
                    config = TransferConfig(chunkSizeBytes = 32 * 1024, minFreeSpaceHeadroomBytes = 1024L)
                )
            )

            val serverSessions = ConnectionSessionManager()
            val clientSessions = ConnectionSessionManager()
            val server = TcpServerManager(
                sessionManager = serverSessions,
                dispatchers = ioDispatchers,
                transportSecurity = MutualTlsTransportConfig(fixedProvider(serverId), serverTrust),
                sessionChannelListener = receiverTransferRepo
            )
            val client = TcpClientManager(
                sessionManager = clientSessions,
                dispatchers = ioDispatchers,
                transportSecurity = MutualTlsTransportConfig(fixedProvider(clientId), clientTrust),
                sessionChannelListener = senderTransferRepo
            )

            try {
                val port = server.startServer("srv_file", "Penerima TLS").getOrThrow()
                client.connect("127.0.0.1", port, "srv_file", "Penerima TLS", "cli_file", "Pengirim TLS")

                val incoming = awaitState(serverSessions.incomingRequest) { it != null }!!
                assertTrue(incoming.isTlsVerified)
                serverSessions.respondToIncomingRequest(incoming.sessionId, approved = true)

                val srvConn = awaitState(serverSessions.connectionState) { it is ConnectionState.Connected } as ConnectionState.Connected
                val cliConn = awaitState(clientSessions.connectionState) { it is ConnectionState.Connected } as ConnectionState.Connected
                assertTrue(srvConn.session.isTlsEncrypted)
                assertTrue(cliConn.session.isTlsEncrypted)

                // Send files through the encrypted mutual TLS socket!
                senderTransferRepo.addSelectedFiles(selected)
                kotlinx.coroutines.coroutineScope {
                    val sendJob = async(Dispatchers.IO) {
                        senderTransferRepo.startSendingSelectedFiles()
                    }

                    // Receiver explicitly approves incoming manifest
                    val offer = awaitState(receiverTransferRepo.incomingOffer) { it != null }!!
                    assertTrue(receiverTransferRepo.approveIncomingTransfer(offer.manifest.transferId))

                    sendJob.await()
                }
                awaitState(senderTransferRepo.transferState) { it is TransferSessionState.Completed }
                awaitState(receiverTransferRepo.transferState) { it is TransferSessionState.Completed }

                // Verify exact SHA-256 of both received files
                listOf(docFile, txtFile).forEach { src ->
                    val dest = File(receiverDir, src.name)
                    assertTrue(dest.exists())
                    assertEquals(src.length(), dest.length())
                    val srcSha = FileInputStream(src).use { verifier.computeSha256(it).second }
                    val dstSha = FileInputStream(dest).use { verifier.computeSha256(it).second }
                    assertEquals(srcSha, dstSha)
                }
            } finally {
                client.shutdown()
                server.shutdown()
            }
        }

    @Test
    fun `rejects replayed sessionId over mutual TLS with SESSION_REPLAY`() = runBlocking<Unit> {
        val serverId = X509CertificateBuilder.generateEcIdentity("ShareLish-srvReplay")
        val clientId = X509CertificateBuilder.generateEcIdentity("ShareLish-cliReplay")
        val serverTrust = InMemoryTrustedPeerStore().apply {
            trustPeer("cli_rp", "Pengirim", clientId.fingerprintSha256)
        }
        val clientTrust = InMemoryTrustedPeerStore().apply {
            trustPeer("srv_rp", "Penerima", serverId.fingerprintSha256)
        }

        val serverTls = MutualTlsTransportConfig(fixedProvider(serverId), serverTrust)
        val clientTls = MutualTlsTransportConfig(fixedProvider(clientId), clientTrust)
        val serverSessions = ConnectionSessionManager()
        val server = TcpServerManager(
            sessionManager = serverSessions,
            dispatchers = ioDispatchers,
            transportSecurity = serverTls
        )

        try {
            val port = server.startServer("srv_rp", "Penerima").getOrThrow()

            // First handshake consumes sessionId "replay_sess_1"
            val (s1, _) = clientTls.wrapAndHandshakeClient(
                rawSocket = Socket("127.0.0.1", port),
                hostAddress = "127.0.0.1",
                port = port,
                localDeviceId = "cli_rp",
                expectedPeerDeviceId = "srv_rp",
                handshakeTimeoutMs = 5_000
            )
            s1.use {
                val out1 = it.getOutputStream()
                val in1 = it.getInputStream()
                TransferProtocol.writeFrame(
                    out1,
                    ProtocolFrame(type = ProtocolMessageType.HELLO, deviceId = "cli_rp", sessionId = "replay_sess_1", requestId = "r1")
                )
                val ack = TransferProtocol.readFrame(in1)
                assertEquals(ProtocolMessageType.HELLO_ACK, ack.type)
                TransferProtocol.writeFrame(
                    out1,
                    ProtocolFrame(
                        type = ProtocolMessageType.SESSION_REQUEST,
                        deviceId = "cli_rp",
                        sessionId = "replay_sess_1",
                        requestId = "r1",
                        payload = TransferProtocol.encodeFields("Pengirim", "fixed_client_nonce")
                    )
                )
                val req = awaitState(serverSessions.incomingRequest) { it != null }!!
                serverSessions.respondToIncomingRequest(req.sessionId, approved = false)
                assertEquals(ProtocolMessageType.SESSION_REJECT, TransferProtocol.readFrame(in1).type)
            }

            // Second connection replaying exact same sessionId "replay_sess_1" MUST be rejected!
            val (s2, _) = clientTls.wrapAndHandshakeClient(
                rawSocket = Socket("127.0.0.1", port),
                hostAddress = "127.0.0.1",
                port = port,
                localDeviceId = "cli_rp",
                expectedPeerDeviceId = "srv_rp",
                handshakeTimeoutMs = 5_000
            )
            s2.use {
                val out2 = it.getOutputStream()
                val in2 = it.getInputStream()
                TransferProtocol.writeFrame(
                    out2,
                    ProtocolFrame(type = ProtocolMessageType.HELLO, deviceId = "cli_rp", sessionId = "replay_sess_1", requestId = "r2")
                )
                assertEquals(ProtocolMessageType.HELLO_ACK, TransferProtocol.readFrame(in2).type)
                TransferProtocol.writeFrame(
                    out2,
                    ProtocolFrame(
                        type = ProtocolMessageType.SESSION_REQUEST,
                        deviceId = "cli_rp",
                        sessionId = "replay_sess_1",
                        requestId = "r2",
                        payload = TransferProtocol.encodeFields("Pengirim", "fixed_client_nonce")
                    )
                )
                val err = TransferProtocol.readFrame(in2)
                assertEquals(ProtocolMessageType.ERROR, err.type)
                assertEquals("SESSION_REPLAY", TransferProtocol.decodeFields(err.payload, 2)[0])
            }
        } finally {
            server.shutdown()
        }
    }
}

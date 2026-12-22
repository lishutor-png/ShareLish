package com.example

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.example.core.common.AppDispatchers
import com.example.core.network.tcp.ConnectionFailureReason
import com.example.core.network.tcp.ConnectionSessionManager
import com.example.core.network.tcp.ConnectionState
import com.example.core.network.tcp.TcpClientManager
import com.example.core.network.tcp.TcpServerManager
import com.example.core.security.CertificateValidator
import com.example.core.security.DataStoreTrustedPeerStore
import com.example.core.security.DeviceCertificateIdentity
import com.example.core.security.DeviceCertificateIdentityProvider
import com.example.core.security.InMemoryTrustedPeerStore
import com.example.core.security.MutualTlsTransportConfig
import com.example.core.security.PeerTrustStatus
import com.example.core.security.StoredPeerTrustStatus
import com.example.core.security.TrustedPeerRecord
import com.example.core.security.X509CertificateBuilder
import com.example.core.storage.FileIntegrityVerifier
import com.example.core.storage.LocalDirectoryStorageTarget
import com.example.core.storage.LocalFileStreamReader
import com.example.core.transfer.DuplicateFilePolicy
import com.example.core.transfer.FileTransferEngine
import com.example.core.transfer.InMemoryTransferRecoveryStore
import com.example.core.transfer.ResumableFileMetadata
import com.example.core.transfer.ResumeHandshakeContext
import com.example.core.transfer.ResumeSessionState
import com.example.core.transfer.SelectedLocalFile
import com.example.core.transfer.TransferCancellationManager
import com.example.core.transfer.TransferConfig
import com.example.core.transfer.TransferResumeEngine
import com.example.core.transfer.TransferResumeStatus
import com.example.core.transfer.TransferSessionState
import com.example.core.transfer.ActiveTransferJournal
import com.example.core.transfer.RESUME_METADATA_VERSION
import com.example.data.repository.DefaultTransferRepository
import com.example.data.repository.DefaultTrustedPeersRepository
import com.example.domain.model.TransferDirection
import java.io.File
import java.io.FileInputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.Date
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
 * Stage 4D — Device Trust Management & Trusted Peer Security test suite (15 tests).
 *
 * Covers:
 * 01. Trusted peer registration + DataStore v2 persistence + safe legacy v1 migration (zero secrets)
 * 02. Trusted peer list ordering (NEEDS_REVERIFICATION first, then lastConnectedAtMillis desc)
 * 03. Local label rename preserves cryptographic identity, fingerprint, and first-trusted date
 * 04. Single-peer trust revocation removes entry & terminates live session
 * 05. Connection after trust revocation requires fresh SAS / fails in strict mode
 * 06. Certificate change triggers NEEDS_REVERIFICATION, exposes old & new fingerprints, requires fresh SAS
 * 07. Rejecting SAS verification terminates connection and NEVER uses old trust or trusts new cert
 * 08. Same Device ID with different certificate (reinstall / spoof) is rejected from automatic trust
 * 09. Duplicate display names with distinct Device IDs remain separate trusted entries
 * 10. Expired certificate is rejected strictly in mutual TLS handshake with zero plaintext fallback
 * 11. Clear-all trusted peers removes every record & disconnects active session
 * 12. Revocation / clear-all NEVER deletes validated transferred files or unrelated history
 * 13. Normal mutual TLS encrypted transfer works cleanly and updates lastConnectedAtMillis
 * 14. Resumable chunked transfer over fresh mutual TLS session succeeds with trusted registry active
 * 15. Revoking trust concurrently during an in-flight handshake cannot race to re-trust the peer
 */
class TrustedPeerManagementTest {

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
        tempRoot = Files.createTempDirectory("sharelish_4d_trust_test").toFile()
        senderDir = File(tempRoot, "sender").apply { mkdirs() }
        receiverDir = File(tempRoot, "receiver").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        tempRoot.deleteRecursively()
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

    private fun sha256(bytes: ByteArray): String =
        verifier.computeSha256(bytes.inputStream()).second

    // 01. Registration + DataStore v2 persistence + legacy v1 migration (zero secrets/IPs)
    @Test
    fun `01 registers trusted peer in DataStore v2, migrates legacy v1, and stores zero secrets`() =
        runBlocking<Unit> {
            val dsFile = File(tempRoot, "trusted_peers_01.preferences_pb")
            val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val ds1 = PreferenceDataStoreFactory.create(scope = scope1, produceFile = { dsFile })

            val legacyFp = "1".repeat(64)
            ds1.edit { prefs ->
                prefs[stringPreferencesKey("peer_legacy_dev")] = "$legacyFp|1700000000000|HP Lama"
            }

            val store1 = DataStoreTrustedPeerStore(ds1)
            val newFp = "a".repeat(64)
            store1.trustPeer("dev_alpha", "Pixel Kerja", newFp, trustedAtMillis = 1710000000000L)
            store1.updateLocalLabel("dev_alpha", "HP | Kantor")
            store1.updateLastConnected("dev_alpha", "Pixel Kerja Baru", timestampMillis = 1720000000000L)

            val rawPrefs = ds1.data.first().asMap()
            val alphaSerialized = rawPrefs[stringPreferencesKey("peer_dev_alpha")] as String
            assertTrue(alphaSerialized.startsWith("v2|"))
            assertFalse(alphaSerialized.contains("192.168."))
            assertFalse(alphaSerialized.contains("private", ignoreCase = true))
            assertFalse(alphaSerialized.contains("token", ignoreCase = true))
            scope1.cancel()

            val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val ds2 = PreferenceDataStoreFactory.create(scope = scope2, produceFile = { dsFile })
                val store2 = DataStoreTrustedPeerStore(ds2)

                val migrated = store2.getRecord("legacy_dev")
                assertNotNull(migrated)
                assertEquals("HP Lama", migrated!!.displayName)
                assertEquals(legacyFp, migrated.certificateFingerprintSha256)
                assertEquals(1700000000000L, migrated.trustedAtMillis)
                assertEquals(1700000000000L, migrated.lastConnectedAtMillis)
                assertEquals(StoredPeerTrustStatus.TRUSTED, migrated.status)

                val alpha = store2.getRecord("dev_alpha")
                assertNotNull(alpha)
                assertEquals("Pixel Kerja Baru", alpha!!.displayName)
                assertEquals("HP   Kantor", alpha.localLabel) // pipe stripped safely
                assertEquals(1710000000000L, alpha.trustedAtMillis)
                assertEquals(1720000000000L, alpha.lastConnectedAtMillis)
                assertEquals(PeerTrustStatus.TRUSTED, store2.checkTrust("dev_alpha", newFp))
            } finally {
                scope2.cancel()
            }
        }

    // 02. Registry list ordering places NEEDS_REVERIFICATION first, then most recently connected
    @Test
    fun `02 trusted peer registry lists NEEDS_REVERIFICATION first then newest lastConnected`() =
        runBlocking<Unit> {
            val store = InMemoryTrustedPeerStore()
            store.trustPeer("dev_old", "Lama", "1".repeat(64), trustedAtMillis = 1000L)
            store.trustPeer("dev_new", "Baru", "2".repeat(64), trustedAtMillis = 5000L)
            store.trustPeer("dev_reverify", "Ulang", "3".repeat(64), trustedAtMillis = 2000L)
            store.markFingerprintChanged("dev_reverify", "4".repeat(64), observedAtMillis = 6000L)

            val list = store.getAllRecords()
            assertEquals(listOf("dev_reverify", "dev_new", "dev_old"), list.map { it.peerDeviceId })
            assertEquals(StoredPeerTrustStatus.NEEDS_REVERIFICATION, list.first().status)
            assertEquals("3".repeat(64), list.first().certificateFingerprintSha256)
            assertEquals("4".repeat(64), list.first().pendingFingerprintSha256)
        }

    // 03. Renaming local label never alters cryptographic identity, fingerprint, or auth
    @Test
    fun `03 renaming local label preserves deviceId, fingerprint, trustedAt, and survives peer rename`() =
        runBlocking<Unit> {
            val store = InMemoryTrustedPeerStore()
            val fp = "b".repeat(64)
            store.trustPeer("dev_03", "Galaxy S24", fp, trustedAtMillis = 12345L)
            val before = store.getRecord("dev_03")!!

            val renamed = store.updateLocalLabel("dev_03", "HP Rumah Ibu")
            assertTrue(renamed)
            val afterLabel = store.getRecord("dev_03")!!
            assertEquals("HP Rumah Ibu", afterLabel.effectiveDisplayName)
            assertEquals("Galaxy S24", afterLabel.displayName)
            assertEquals(before.peerDeviceId, afterLabel.peerDeviceId)
            assertEquals(before.certificateFingerprintSha256, afterLabel.certificateFingerprintSha256)
            assertEquals(before.trustedAtMillis, afterLabel.trustedAtMillis)
            assertEquals(PeerTrustStatus.TRUSTED, store.checkTrust("dev_03", fp))

            // Remote device changes its reported name; local label must be preserved
            store.updateLastConnected("dev_03", "Galaxy S24 Ultra", timestampMillis = 99999L)
            val afterPeerRename = store.getRecord("dev_03")!!
            assertEquals("HP Rumah Ibu", afterPeerRename.localLabel)
            assertEquals("Galaxy S24 Ultra", afterPeerRename.displayName)
            assertEquals(99999L, afterPeerRename.lastConnectedAtMillis)
            assertEquals(12345L, afterPeerRename.trustedAtMillis)
        }

    // 04. Revoking trust removes entry and terminates live session for that peer
    @Test
    fun `04 revoking peer removes trust entry and immediately terminates active session`() =
        runBlocking<Unit> {
            val serverId = X509CertificateBuilder.generateEcIdentity("ShareLish-rev-srv")
            val clientId = X509CertificateBuilder.generateEcIdentity("ShareLish-rev-cli")
            val serverTrust = InMemoryTrustedPeerStore().apply {
                trustPeer("cli_04", "HP Pengirim", clientId.fingerprintSha256)
            }
            val clientTrust = InMemoryTrustedPeerStore().apply {
                trustPeer("srv_04", "HP Penerima", serverId.fingerprintSha256)
            }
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
            val serverTrustRepo = DefaultTrustedPeersRepository(serverTrust, serverSessions)

            try {
                val port = server.startServer("srv_04", "HP Penerima").getOrThrow()
                client.connect("127.0.0.1", port, "srv_04", "HP Penerima", "cli_04", "HP Pengirim")

                val incoming = awaitState(serverSessions.incomingRequest) { it != null }!!
                serverSessions.respondToIncomingRequest(incoming.sessionId, true)
                awaitState(serverSessions.connectionState) { it is ConnectionState.Connected }
                awaitState(clientSessions.connectionState) { it is ConnectionState.Connected }

                val disconnected = serverTrustRepo.revokePeer("cli_04")
                assertTrue(disconnected)
                assertNull(serverTrust.getRecord("cli_04"))
                assertEquals(PeerTrustStatus.UNKNOWN, serverTrust.checkTrust("cli_04", clientId.fingerprintSha256))
                awaitState(serverSessions.connectionState) { it is ConnectionState.Disconnected }
                awaitState(clientSessions.connectionState) { it is ConnectionState.Disconnected }
            } finally {
                client.shutdown()
                server.shutdown()
            }
        }

    // 05. Connection after trust revoked requires re-verification and is rejected in strict mode
    @Test
    fun `05 reconnecting after revocation fails in strict handshake and requires fresh SAS otherwise`() =
        runBlocking<Unit> {
            val serverId = X509CertificateBuilder.generateEcIdentity("ShareLish-rev5-srv")
            val clientId = X509CertificateBuilder.generateEcIdentity("ShareLish-rev5-cli")
            val serverTrust = InMemoryTrustedPeerStore().apply {
                trustPeer("cli_05", "HP Pengirim", clientId.fingerprintSha256)
            }
            val clientTrust = InMemoryTrustedPeerStore().apply {
                trustPeer("srv_05", "HP Penerima", serverId.fingerprintSha256)
            }
            serverTrust.revokePeer("cli_05")
            clientTrust.revokePeer("srv_05")

            // Part A: Strict mode rejects immediately inside mutual TLS handshake
            val strictServer = TcpServerManager(
                sessionManager = ConnectionSessionManager(),
                dispatchers = ioDispatchers,
                transportSecurity = MutualTlsTransportConfig(
                    fixedProvider(serverId), serverTrust, rejectUntrustedInHandshake = true
                )
            )
            val strictClientSessions = ConnectionSessionManager()
            val strictClient = TcpClientManager(
                sessionManager = strictClientSessions,
                dispatchers = ioDispatchers,
                transportSecurity = MutualTlsTransportConfig(
                    fixedProvider(clientId), clientTrust, rejectUntrustedInHandshake = true
                )
            )
            try {
                val port = strictServer.startServer("srv_05", "HP Penerima").getOrThrow()
                strictClient.connect("127.0.0.1", port, "srv_05", "HP Penerima", "cli_05", "HP Pengirim")
                val failed = awaitState(strictClientSessions.connectionState) { it is ConnectionState.Failed } as ConnectionState.Failed
                assertTrue(
                    failed.reason == ConnectionFailureReason.UNTRUSTED_PEER ||
                        failed.reason == ConnectionFailureReason.TLS_HANDSHAKE_FAILED
                )
            } finally {
                strictClient.shutdown()
                strictServer.shutdown()
            }

            // Part B: Standard interactive mode forces fresh 6-digit SAS code verification
            val srvSessions = ConnectionSessionManager()
            val cliSessions = ConnectionSessionManager()
            val srv = TcpServerManager(
                sessionManager = srvSessions,
                dispatchers = ioDispatchers,
                transportSecurity = MutualTlsTransportConfig(fixedProvider(serverId), serverTrust)
            )
            val cli = TcpClientManager(
                sessionManager = cliSessions,
                dispatchers = ioDispatchers,
                transportSecurity = MutualTlsTransportConfig(fixedProvider(clientId), clientTrust)
            )
            try {
                val port = srv.startServer("srv_05", "HP Penerima").getOrThrow()
                cli.connect("127.0.0.1", port, "srv_05", "HP Penerima", "cli_05", "HP Pengirim")
                val srvCode = awaitState(srvSessions.connectionState) {
                    it is ConnectionState.AwaitingCodeVerification
                } as ConnectionState.AwaitingCodeVerification
                assertFalse(srvCode.isFingerprintChanged)
                assertEquals(6, srvCode.verificationCode.count { it.isDigit() })
                srvSessions.respondToVerificationCode(srvCode.sessionId, false)
                awaitState(srvSessions.connectionState) { it is ConnectionState.Rejected }
                assertNull(serverTrust.getRecord("cli_05"))
            } finally {
                cli.shutdown()
                srv.shutdown()
            }
        }

    // 06. Certificate change marks NEEDS_REVERIFICATION, exposes old & new fingerprints, requires fresh SAS
    @Test
    fun `06 changed certificate marks NEEDS_REVERIFICATION, shows old and new fingerprints, and re-verifies with fresh SAS`() =
        runBlocking<Unit> {
            val serverId = X509CertificateBuilder.generateEcIdentity("ShareLish-cc-srv")
            val oldClientId = X509CertificateBuilder.generateEcIdentity("ShareLish-cc-cli-old")
            val newClientId = X509CertificateBuilder.generateEcIdentity("ShareLish-cc-cli-new")

            val serverTrust = InMemoryTrustedPeerStore().apply {
                trustPeer("cli_06", "HP Teman", oldClientId.fingerprintSha256, trustedAtMillis = 1000L)
            }
            // Reinstalled client starts with empty trust store so both sides perform fresh mutual SAS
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
                transportSecurity = MutualTlsTransportConfig(fixedProvider(newClientId), clientTrust)
            )
            try {
                val port = server.startServer("srv_06", "HP Penerima").getOrThrow()
                client.connect("127.0.0.1", port, "srv_06", "HP Penerima", "cli_06", "HP Teman")

                val srvReq = awaitState(serverSessions.incomingRequest) { it != null }!!
                assertTrue(srvReq.isFingerprintChanged)
                assertTrue(srvReq.requiresCodeVerification)
                assertEquals(oldClientId.shortFingerprint, srvReq.previousCertFingerprintShort)
                assertEquals(newClientId.shortFingerprint, srvReq.peerCertFingerprintShort)

                // Registry must immediately flag NEEDS_REVERIFICATION without replacing old pin
                val midRecord = serverTrust.getRecord("cli_06")!!
                assertEquals(StoredPeerTrustStatus.NEEDS_REVERIFICATION, midRecord.status)
                assertEquals(oldClientId.fingerprintSha256, midRecord.certificateFingerprintSha256)
                assertEquals(newClientId.fingerprintSha256, midRecord.pendingFingerprintSha256)

                // Approve fresh SAS on server, then verify client displays identical SAS and confirms
                serverSessions.respondToVerificationCode(srvReq.sessionId, true)
                val cliVerify = awaitState(clientSessions.connectionState) {
                    it is ConnectionState.AwaitingCodeVerification
                } as ConnectionState.AwaitingCodeVerification
                assertEquals(srvReq.verificationCode, cliVerify.verificationCode)
                clientSessions.respondToVerificationCode(cliVerify.sessionId, true)

                awaitState(serverSessions.connectionState) { it is ConnectionState.Connected }
                awaitState(clientSessions.connectionState) { it is ConnectionState.Connected }

                // After successful re-verification + HMAC, new fingerprint becomes TRUSTED
                val updated = serverTrust.getRecord("cli_06")!!
                assertEquals(StoredPeerTrustStatus.TRUSTED, updated.status)
                assertEquals(newClientId.fingerprintSha256, updated.certificateFingerprintSha256)
                assertNull(updated.pendingFingerprintSha256)
            } finally {
                client.shutdown()
                server.shutdown()
            }
        }

    // 07. Rejecting SAS stops connection and never trusts new cert or falls back to old trust
    @Test
    fun `07 rejecting SAS on changed cert aborts connection and keeps NEEDS_REVERIFICATION status`() =
        runBlocking<Unit> {
            val serverId = X509CertificateBuilder.generateEcIdentity("ShareLish-rej-srv")
            val oldClientId = X509CertificateBuilder.generateEcIdentity("ShareLish-rej-old")
            val attackerClientId = X509CertificateBuilder.generateEcIdentity("ShareLish-rej-new")

            val serverTrust = InMemoryTrustedPeerStore().apply {
                trustPeer("cli_07", "HP Teman", oldClientId.fingerprintSha256)
            }
            val clientTrust = InMemoryTrustedPeerStore().apply {
                trustPeer("srv_07", "HP Penerima", serverId.fingerprintSha256)
            }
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
                transportSecurity = MutualTlsTransportConfig(fixedProvider(attackerClientId), clientTrust)
            )
            try {
                val port = server.startServer("srv_07", "HP Penerima").getOrThrow()
                client.connect("127.0.0.1", port, "srv_07", "HP Penerima", "cli_07", "HP Teman")

                val srvPrompt = awaitState(serverSessions.connectionState) {
                    it is ConnectionState.AwaitingCodeVerification
                } as ConnectionState.AwaitingCodeVerification
                assertTrue(srvPrompt.isFingerprintChanged)
                assertEquals(oldClientId.shortFingerprint, srvPrompt.previousCertFingerprintShort)

                // User rejects changed cert SAS
                serverSessions.respondToVerificationCode(srvPrompt.sessionId, false)
                awaitState(serverSessions.connectionState) { it is ConnectionState.Rejected }
                awaitState(clientSessions.connectionState) { it is ConnectionState.Rejected }

                val record = serverTrust.getRecord("cli_07")!!
                assertEquals(StoredPeerTrustStatus.NEEDS_REVERIFICATION, record.status)
                assertEquals(oldClientId.fingerprintSha256, record.certificateFingerprintSha256)
                assertEquals(
                    PeerTrustStatus.FINGERPRINT_CHANGED,
                    serverTrust.checkTrust("cli_07", oldClientId.fingerprintSha256)
                )
                assertEquals(
                    PeerTrustStatus.FINGERPRINT_CHANGED,
                    serverTrust.checkTrust("cli_07", attackerClientId.fingerprintSha256)
                )
            } finally {
                client.shutdown()
                server.shutdown()
            }
        }

    // 08. Same Device ID with different certificate (app reinstall) never inherits trust
    @Test
    fun `08 same deviceId with different certificate after reinstall is flagged FINGERPRINT_CHANGED`() =
        runBlocking<Unit> {
            val store = InMemoryTrustedPeerStore()
            val install1Cert = X509CertificateBuilder.generateEcIdentity("ShareLish-reinst-1")
            val install2Cert = X509CertificateBuilder.generateEcIdentity("ShareLish-reinst-2")

            store.trustPeer("device_same", "Pixel 9", install1Cert.fingerprintSha256)
            assertEquals(PeerTrustStatus.TRUSTED, store.checkTrust("device_same", install1Cert.fingerprintSha256))
            assertEquals(
                PeerTrustStatus.FINGERPRINT_CHANGED,
                store.checkTrust("device_same", install2Cert.fingerprintSha256)
            )
            store.markFingerprintChanged("device_same", install2Cert.fingerprintSha256)
            assertEquals(
                PeerTrustStatus.FINGERPRINT_CHANGED,
                store.checkTrust("device_same", install1Cert.fingerprintSha256)
            )
        }

    // 09. Duplicate display names with distinct Device IDs stay completely separate
    @Test
    fun `09 duplicate display names with distinct deviceIds remain separate and never share trust`() =
        runBlocking<Unit> {
            val store = InMemoryTrustedPeerStore()
            val certA = X509CertificateBuilder.generateEcIdentity("ShareLish-dup-a")
            val certB = X509CertificateBuilder.generateEcIdentity("ShareLish-dup-b")

            store.trustPeer("dev_dup_1", "Samsung A55", certA.fingerprintSha256, trustedAtMillis = 100L)
            store.trustPeer("dev_dup_2", "Samsung A55", certB.fingerprintSha256, trustedAtMillis = 200L)

            assertEquals(2, store.getAllRecords().size)
            assertEquals(PeerTrustStatus.TRUSTED, store.checkTrust("dev_dup_1", certA.fingerprintSha256))
            assertEquals(PeerTrustStatus.FINGERPRINT_CHANGED, store.checkTrust("dev_dup_1", certB.fingerprintSha256))
            assertEquals(PeerTrustStatus.TRUSTED, store.checkTrust("dev_dup_2", certB.fingerprintSha256))
            assertEquals(PeerTrustStatus.FINGERPRINT_CHANGED, store.checkTrust("dev_dup_2", certA.fingerprintSha256))

            // Revoking one must NOT affect the other device sharing the same name
            store.revokePeer("dev_dup_1")
            assertEquals(PeerTrustStatus.UNKNOWN, store.checkTrust("dev_dup_1", certA.fingerprintSha256))
            assertEquals(PeerTrustStatus.TRUSTED, store.checkTrust("dev_dup_2", certB.fingerprintSha256))
        }

    // 10. Expired certificate is rejected strictly in mutual TLS handshake with zero plaintext fallback
    @Test
    fun `10 expired peer certificate is rejected strictly without plaintext fallback`() =
        runBlocking<Unit> {
            val now = System.currentTimeMillis()
            val expiredServer = X509CertificateBuilder.generateEcIdentity(
                commonName = "ShareLish-expired",
                notBefore = Date(now - 10L * 86_400_000L),
                notAfter = Date(now - 86_400_000L)
            )
            val validClient = X509CertificateBuilder.generateEcIdentity("ShareLish-valid-cli")
            val serverTrust = InMemoryTrustedPeerStore().apply {
                trustPeer("cli_10", "Valid", validClient.fingerprintSha256)
            }
            val clientTrust = InMemoryTrustedPeerStore().apply {
                trustPeer("srv_10", "Expired", expiredServer.fingerprintSha256)
            }

            assertTrue(
                CertificateValidator.validate(expiredServer.certificate, nowMillis = now)
                    is com.example.core.security.CertificateValidationResult.Expired
            )

            val server = TcpServerManager(
                sessionManager = ConnectionSessionManager(),
                dispatchers = ioDispatchers,
                transportSecurity = MutualTlsTransportConfig(fixedProvider(expiredServer), serverTrust)
            )
            val clientSessions = ConnectionSessionManager()
            val client = TcpClientManager(
                sessionManager = clientSessions,
                dispatchers = ioDispatchers,
                transportSecurity = MutualTlsTransportConfig(fixedProvider(validClient), clientTrust)
            )
            try {
                val port = server.startServer("srv_10", "Expired").getOrThrow()
                client.connect("127.0.0.1", port, "srv_10", "Expired", "cli_10", "Valid")
                val failed = awaitState(clientSessions.connectionState) {
                    it is ConnectionState.Failed
                } as ConnectionState.Failed
                assertEquals(ConnectionFailureReason.CERTIFICATE_EXPIRED, failed.reason)
            } finally {
                client.shutdown()
                server.shutdown()
            }
        }

    // 11. Clear-all removes every trusted peer and disconnects active session
    @Test
    fun `11 clearAllPeers deletes every trust entry and terminates active session`() =
        runBlocking<Unit> {
            val serverId = X509CertificateBuilder.generateEcIdentity("ShareLish-clr-srv")
            val clientId = X509CertificateBuilder.generateEcIdentity("ShareLish-clr-cli")
            val serverTrust = InMemoryTrustedPeerStore().apply {
                trustPeer("cli_11", "HP 1", clientId.fingerprintSha256)
                trustPeer("cli_other", "HP 2", "c".repeat(64))
            }
            val clientTrust = InMemoryTrustedPeerStore().apply {
                trustPeer("srv_11", "HP Penerima", serverId.fingerprintSha256)
            }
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
            val repo = DefaultTrustedPeersRepository(serverTrust, serverSessions)
            try {
                val port = server.startServer("srv_11", "HP Penerima").getOrThrow()
                client.connect("127.0.0.1", port, "srv_11", "HP Penerima", "cli_11", "HP 1")
                val req = awaitState(serverSessions.incomingRequest) { it != null }!!
                serverSessions.respondToIncomingRequest(req.sessionId, true)
                awaitState(serverSessions.connectionState) { it is ConnectionState.Connected }

                val disconnected = repo.clearAllPeers()
                assertTrue(disconnected)
                assertTrue(serverTrust.getAllRecords().isEmpty())
                awaitState(serverSessions.connectionState) { it is ConnectionState.Disconnected }
            } finally {
                client.shutdown()
                server.shutdown()
            }
        }

    // 12. Revocation & clear-all never delete validated transferred files or unrelated history
    @Test
    fun `12 revoking or clearing trust never deletes validated transferred files`() =
        runBlocking<Unit> {
            val validatedFile = File(receiverDir, "laporan_final.pdf").apply {
                writeBytes("VERIFIED-USER-DOCUMENT".toByteArray())
            }
            val expectedBytes = validatedFile.readBytes()
            val store = InMemoryTrustedPeerStore().apply {
                trustPeer("peer_12", "Laptop", "d".repeat(64))
                trustPeer("peer_12b", "Tablet", "e".repeat(64))
            }
            val repo = DefaultTrustedPeersRepository(store, ConnectionSessionManager())

            repo.revokePeer("peer_12")
            assertTrue(validatedFile.isFile)
            assertArrayEquals(expectedBytes, validatedFile.readBytes())

            repo.clearAllPeers()
            assertTrue(validatedFile.isFile)
            assertArrayEquals(expectedBytes, validatedFile.readBytes())
        }

    // 13. Normal mutual TLS transfer continues working and updates lastConnectedAtMillis
    @Test
    fun `13 normal mutual TLS file transfer succeeds and updates lastConnectedAtMillis`() =
        runBlocking<Unit> {
            val payload = ByteArray(128 * 1024 + 321) { (it * 31).toByte() }
            val src = File(senderDir, "photo_4d.jpg").apply { writeBytes(payload) }
            val expectedSha = sha256(payload)

            var nowMs = 1_700_000_000_000L
            val serverId = X509CertificateBuilder.generateEcIdentity("ShareLish-nrm-srv")
            val clientId = X509CertificateBuilder.generateEcIdentity("ShareLish-nrm-cli")
            val serverTrust = InMemoryTrustedPeerStore().apply {
                trustPeer("cli_13", "Pengirim", clientId.fingerprintSha256, trustedAtMillis = 1_000L)
            }
            val clientTrust = InMemoryTrustedPeerStore().apply {
                trustPeer("srv_13", "Penerima", serverId.fingerprintSha256, trustedAtMillis = 1_000L)
            }
            nowMs = 1_700_000_099_000L

            val rxRepo = DefaultTransferRepository(
                dispatchers = ioDispatchers,
                streamReader = LocalFileStreamReader(),
                streamWriter = LocalDirectoryStorageTarget(receiverDir, minFreeHeadroomBytes = 0L),
                fileTransferEngine = FileTransferEngine(config = TransferConfig(chunkSizeBytes = 32 * 1024))
            )
            val txRepo = DefaultTransferRepository(
                dispatchers = ioDispatchers,
                streamReader = LocalFileStreamReader(),
                streamWriter = LocalDirectoryStorageTarget(senderDir, minFreeHeadroomBytes = 0L),
                fileTransferEngine = FileTransferEngine(config = TransferConfig(chunkSizeBytes = 32 * 1024))
            )
            val serverSessions = ConnectionSessionManager()
            val clientSessions = ConnectionSessionManager()
            val server = TcpServerManager(
                sessionManager = serverSessions,
                dispatchers = ioDispatchers,
                transportSecurity = MutualTlsTransportConfig(fixedProvider(serverId), serverTrust),
                clock = { nowMs },
                sessionChannelListener = rxRepo
            )
            val client = TcpClientManager(
                sessionManager = clientSessions,
                dispatchers = ioDispatchers,
                transportSecurity = MutualTlsTransportConfig(fixedProvider(clientId), clientTrust),
                clock = { nowMs },
                sessionChannelListener = txRepo
            )
            try {
                val port = server.startServer("srv_13", "Penerima").getOrThrow()
                client.connect("127.0.0.1", port, "srv_13", "Penerima", "cli_13", "Pengirim")

                val req = awaitState(serverSessions.incomingRequest) { it != null }!!
                serverSessions.respondToIncomingRequest(req.sessionId, true)
                awaitState(serverSessions.connectionState) { it is ConnectionState.Connected }
                awaitState(clientSessions.connectionState) { it is ConnectionState.Connected }

                // Both registries must update lastConnectedAtMillis without altering trustedAtMillis
                assertEquals(1_000L, serverTrust.getRecord("cli_13")!!.trustedAtMillis)
                assertEquals(nowMs, serverTrust.getRecord("cli_13")!!.lastConnectedAtMillis)
                assertEquals(1_000L, clientTrust.getRecord("srv_13")!!.trustedAtMillis)
                assertEquals(nowMs, clientTrust.getRecord("srv_13")!!.lastConnectedAtMillis)

                txRepo.addSelectedFiles(
                    listOf(SelectedLocalFile("f1", src.absolutePath, src.name, payload.size.toLong(), "image/jpeg"))
                )
                val sendJob = async(Dispatchers.IO) { txRepo.startSendingSelectedFiles() }
                val awaiting = awaitState(rxRepo.transferState) {
                    it is TransferSessionState.AwaitingManifestApproval
                } as TransferSessionState.AwaitingManifestApproval
                assertTrue(rxRepo.approveIncomingTransfer(awaiting.manifest.transferId))
                sendJob.await()

                awaitState(rxRepo.transferState) { it is TransferSessionState.Completed }
                awaitState(txRepo.transferState) { it is TransferSessionState.Completed }

                val received = File(receiverDir, src.name)
                assertTrue(received.isFile)
                assertEquals(expectedSha, verifier.computeSha256(FileInputStream(received)).second)
            } finally {
                client.shutdown()
                server.shutdown()
            }
        }

    // 14. Resumable chunked transfer over fresh mutual TLS session succeeds with trusted registry
    @Test
    fun `14 resumable transfer over fresh mutual TLS session succeeds with Stage 4D trusted registry`() =
        runBlocking<Unit> {
            val chunkSize = 16 * 1024
            val data = ByteArray(2 * chunkSize + 512) { (it * 13).toByte() }
            val file = File(senderDir, "resume_4d.bin").apply { writeBytes(data) }
            val fullSha = sha256(data)
            val c0Hash = sha256(data.copyOfRange(0, chunkSize))

            // Seed first verified chunk on receiver staging
            val rxTarget = LocalDirectoryStorageTarget(receiverDir, minFreeHeadroomBytes = 0L)
            rxTarget.openResumableStagedFile(
                "tr_4d_res", "f1", file.name, data.size.toLong(), "application/octet-stream",
                duplicatePolicy = DuplicateFilePolicy.AUTO_RENAME
            ).use { h ->
                h.writeChunkAt(0L, data, 0, chunkSize)
                h.flushAndSync()
                h.pauseAndPreserve()
            }

            val serverId = X509CertificateBuilder.generateEcIdentity("ShareLish-r4d-srv")
            val clientId = X509CertificateBuilder.generateEcIdentity("ShareLish-r4d-cli")
            val serverTrust = InMemoryTrustedPeerStore().apply {
                trustPeer("cli_14", "Pengirim", clientId.fingerprintSha256)
            }
            val clientTrust = InMemoryTrustedPeerStore().apply {
                trustPeer("srv_14", "Penerima", serverId.fingerprintSha256)
            }
            val serverTls = MutualTlsTransportConfig(fixedProvider(serverId), serverTrust)
            val clientTls = MutualTlsTransportConfig(fixedProvider(clientId), clientTrust)

            val ss = serverTls.createServerSocket("srv_14", 0, 2)
            ss.soTimeout = 5_000
            val rawClient = Socket("127.0.0.1", ss.localPort)
            val serverDef = async(Dispatchers.IO) {
                val accepted = ss.accept().also { it.soTimeout = 5_000 }
                accepted to serverTls.verifyServerHandshake(accepted, "srv_14", 5_000)
            }
            val (cSsl, cInfo) = clientTls.wrapAndHandshakeClient(
                rawClient, "127.0.0.1", ss.localPort, "cli_14", "srv_14", 5_000
            )
            val (sSsl, sInfo) = serverDef.await()

            val token = "resume_tok_4d"
            val sHs = ResumeHandshakeContext(
                sessionId = "sid_4d", sessionToken = token,
                localDeviceId = "cli_14", peerDeviceId = "srv_14", peerName = "Penerima",
                localCertFingerprintSha256 = cInfo.localFingerprintSha256,
                peerCertFingerprintSha256 = cInfo.peerFingerprintSha256,
                tlsProtocol = cInfo.protocol
            )
            val rHs = ResumeHandshakeContext(
                sessionId = "sid_4d", sessionToken = token,
                localDeviceId = "srv_14", peerDeviceId = "cli_14", peerName = "Pengirim",
                localCertFingerprintSha256 = sInfo.localFingerprintSha256,
                peerCertFingerprintSha256 = sInfo.peerFingerprintSha256,
                tlsProtocol = sInfo.protocol
            )
            val txMeta = ResumableFileMetadata(
                "f1", file.name, file.absolutePath, data.size.toLong(),
                chunkSizeBytes = chunkSize, totalChunkCount = 3,
                verifiedBytes = chunkSize.toLong(), verifiedChunkHashes = listOf(c0Hash, "", ""),
                sourceFingerprintSha256 = fullSha, sourceLastModifiedMillis = file.lastModified()
            )
            val rxJournal = ActiveTransferJournal(
                transferId = "tr_4d_res",
                peerName = "Pengirim",
                direction = TransferDirection.RECEIVED,
                currentFileName = file.name,
                completedFileCount = 0,
                totalFileCount = 1,
                totalBytes = data.size.toLong(),
                totalBytesTransferred = chunkSize.toLong(),
                startedAtMillis = 1L,
                lastUpdatedAtMillis = 2L,
                resumeMetadataVersion = RESUME_METADATA_VERSION,
                senderDeviceId = "cli_14",
                receiverDeviceId = "srv_14",
                chunkSizeBytes = chunkSize,
                status = TransferResumeStatus.WAITING_RECONNECT,
                files = listOf(txMeta.copy(sourceRef = "")),
                peerCertFingerprintSha256 = cInfo.localFingerprintSha256
            )
            val txJournal = rxJournal.copy(
                peerName = "Penerima",
                direction = TransferDirection.SENT,
                peerCertFingerprintSha256 = sInfo.localFingerprintSha256,
                files = listOf(txMeta)
            )
            val engine = TransferResumeEngine()
            try {
                cSsl.use { cs ->
                    sSsl.use { ssConn ->
                        val rxJob = async(Dispatchers.IO) {
                            engine.receiveResumable(
                                ssConn.getInputStream(), ssConn.getOutputStream(), rHs,
                                rxJournal, rxTarget, InMemoryTransferRecoveryStore(), TransferCancellationManager()
                            ) {}
                        }
                        val txRes = engine.sendResumable(
                            cs.getInputStream(), cs.getOutputStream(), sHs,
                            txJournal, LocalFileStreamReader(), InMemoryTransferRecoveryStore(), TransferCancellationManager()
                        ) {}
                        val rxRes = rxJob.await()
                        assertTrue(txRes is ResumeSessionState.Completed)
                        assertTrue(rxRes is ResumeSessionState.Completed)
                    }
                }
                assertEquals(fullSha, sha256(File(receiverDir, file.name).readBytes()))
            } finally {
                runCatching { ss.close() }
            }
        }

    // 15. Concurrent revokePeer / clearAll cannot race with in-flight handshake trust commit
    @Test
    fun `15 revoking trust during in-flight SAS verification prevents race condition re-trust`() =
        runBlocking<Unit> {
            // Part A: Unit check on TrustSnapshotVersion race guard
            val store = InMemoryTrustedPeerStore()
            val snap = store.getTrustSnapshotVersion("race_peer")
            store.revokePeer("race_peer")
            val committedAfterRevoke = store.commitVerifiedPeer(
                peerDeviceId = "race_peer",
                displayName = "Race",
                fingerprintSha256 = "f".repeat(64),
                expectedVersion = snap
            )
            assertFalse(committedAfterRevoke)
            assertNull(store.getRecord("race_peer"))

            val snap2 = store.getTrustSnapshotVersion("race_peer_2")
            store.clearAll()
            assertFalse(
                store.commitVerifiedPeer(
                    peerDeviceId = "race_peer_2",
                    displayName = "Race2",
                    fingerprintSha256 = "f".repeat(64),
                    expectedVersion = snap2
                )
            )
            assertNull(store.getRecord("race_peer_2"))

            // Part B: Full loopback mutual TLS — revoke peer while SAS verification is awaiting user
            val serverId = X509CertificateBuilder.generateEcIdentity("ShareLish-race-srv")
            val clientId = X509CertificateBuilder.generateEcIdentity("ShareLish-race-cli")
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
            val repo = DefaultTrustedPeersRepository(serverTrust, serverSessions)
            try {
                val port = server.startServer("srv_15", "Penerima").getOrThrow()
                client.connect("127.0.0.1", port, "srv_15", "Penerima", "cli_15", "Pengirim")

                val prompt = awaitState(serverSessions.connectionState) {
                    it is ConnectionState.AwaitingCodeVerification
                } as ConnectionState.AwaitingCodeVerification

                // Trigger revocation mid-handshake right as approval races in
                repo.revokePeer("cli_15")
                serverSessions.respondToVerificationCode(prompt.sessionId, true)

                awaitState(serverSessions.connectionState) {
                    it is ConnectionState.Disconnected || it is ConnectionState.Rejected || it is ConnectionState.Failed
                }
                assertNull(serverTrust.getRecord("cli_15"))
                assertEquals(PeerTrustStatus.UNKNOWN, serverTrust.checkTrust("cli_15", clientId.fingerprintSha256))
            } finally {
                client.shutdown()
                server.shutdown()
            }
        }
}

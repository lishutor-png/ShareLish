package com.example

import android.net.nsd.NsdManager
import com.example.core.common.AppDispatchers
import com.example.core.network.nsd.LocalPortAllocator
import com.example.core.network.nsd.NsdDiscoveryAdapter
import com.example.core.network.nsd.NsdDiscoveryCallback
import com.example.core.network.nsd.NsdDiscoveryHandle
import com.example.core.network.nsd.NsdDiscoveryManager
import com.example.core.network.nsd.NsdDiscoveryState
import com.example.core.network.nsd.NsdFailureReason
import com.example.core.network.nsd.NsdPlatformAdapter
import com.example.core.network.nsd.NsdRegistrationCallback
import com.example.core.network.nsd.NsdRegistrationHandle
import com.example.core.network.nsd.NsdRegistrationState
import com.example.core.network.nsd.NsdResolveCallback
import com.example.core.network.nsd.NsdServiceConfiguration
import com.example.core.network.nsd.NsdServiceManager
import com.example.core.network.nsd.RawDiscoveredService
import com.example.core.network.nsd.ResolvedNsdService
import com.example.core.network.tcp.ConnectionSessionManager
import com.example.core.network.tcp.ConnectionState
import com.example.core.network.tcp.TcpClientManager
import com.example.core.network.tcp.TcpServerManager
import com.example.core.security.DeviceCertificateIdentity
import com.example.core.security.DeviceCertificateIdentityProvider
import com.example.core.security.InMemoryTrustedPeerStore
import com.example.core.security.MutualTlsTransportConfig
import com.example.core.security.X509CertificateBuilder
import com.example.core.storage.FileIntegrityVerifier
import com.example.core.storage.LocalDirectoryStorageTarget
import com.example.core.storage.LocalFileStreamReader
import com.example.core.transfer.NoOpTransferServiceController
import com.example.core.transfer.SelectedLocalFile
import com.example.core.transfer.TransferConfig
import com.example.core.transfer.TransferSessionState
import com.example.data.repository.DefaultTransferRepository
import java.io.File
import java.io.FileInputStream
import java.nio.file.Files
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Regression tests covering the real 3-phone testing findings:
 * 1) Sequential transfers over mutual TLS must cleanly release sockets/sessions/FGS
 *    after COMPLETED, REJECTED, CANCELLED, and FAILED — never leaving receiver stuck in BUSY.
 * 2) Cross-OEM NSD discovery/registration must retry FAILURE_ALREADY_ACTIVE after a delay,
 *    time out stalled resolves so other peers still resolve, and ignore late callbacks.
 */
class SequentialTransferAndNsdHardeningTest {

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
        tempRoot = Files.createTempDirectory("sharelish_seq_nsd_test").toFile()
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

    private suspend fun awaitNotBusy(
        manager: ConnectionSessionManager,
        timeoutMs: Long = 4_000L
    ) = withTimeout(timeoutMs) {
        while (manager.isSessionBusy()) {
            delay(20L)
        }
    }

    private suspend fun createTrustedPair(): Pair<TransferHarness, Unit> {
        val serverId = X509CertificateBuilder.generateEcIdentity("ShareLish-srvSeq")
        val clientId = X509CertificateBuilder.generateEcIdentity("ShareLish-cliSeq")
        val serverTrust = InMemoryTrustedPeerStore().apply {
            trustPeer("cli_seq", "Poco X6", clientId.fingerprintSha256)
        }
        val clientTrust = InMemoryTrustedPeerStore().apply {
            trustPeer("srv_seq", "Poco M4 Pro", serverId.fingerprintSha256)
        }
        val senderServiceCtrl = NoOpTransferServiceController()
        val receiverServiceCtrl = NoOpTransferServiceController()
        val senderRepo = DefaultTransferRepository(
            dispatchers = ioDispatchers,
            streamReader = LocalFileStreamReader(),
            fileTransferEngine = com.example.core.transfer.FileTransferEngine(
                config = TransferConfig(chunkSizeBytes = 32 * 1024, minFreeSpaceHeadroomBytes = 1024L)
            ),
            serviceController = senderServiceCtrl
        )
        val receiverRepo = DefaultTransferRepository(
            dispatchers = ioDispatchers,
            streamWriter = LocalDirectoryStorageTarget(
                baseDirectory = receiverDir,
                availableBytesProvider = { 100L * 1024L * 1024L },
                minFreeHeadroomBytes = 1024L
            ),
            fileTransferEngine = com.example.core.transfer.FileTransferEngine(
                config = TransferConfig(chunkSizeBytes = 32 * 1024, minFreeSpaceHeadroomBytes = 1024L)
            ),
            serviceController = receiverServiceCtrl
        )
        val serverSessions = ConnectionSessionManager()
        val clientSessions = ConnectionSessionManager()
        val server = TcpServerManager(
            sessionManager = serverSessions,
            dispatchers = ioDispatchers,
            transportSecurity = MutualTlsTransportConfig(fixedProvider(serverId), serverTrust),
            sessionChannelListener = receiverRepo
        )
        val client = TcpClientManager(
            sessionManager = clientSessions,
            dispatchers = ioDispatchers,
            transportSecurity = MutualTlsTransportConfig(fixedProvider(clientId), clientTrust),
            sessionChannelListener = senderRepo
        )
        return TransferHarness(
            server = server,
            client = client,
            serverSessions = serverSessions,
            clientSessions = clientSessions,
            senderRepo = senderRepo,
            receiverRepo = receiverRepo,
            senderServiceCtrl = senderServiceCtrl,
            receiverServiceCtrl = receiverServiceCtrl
        ) to Unit
    }

    private data class TransferHarness(
        val server: TcpServerManager,
        val client: TcpClientManager,
        val serverSessions: ConnectionSessionManager,
        val clientSessions: ConnectionSessionManager,
        val senderRepo: DefaultTransferRepository,
        val receiverRepo: DefaultTransferRepository,
        val senderServiceCtrl: NoOpTransferServiceController,
        val receiverServiceCtrl: NoOpTransferServiceController
    )

    private suspend fun connectTrusted(harness: TransferHarness, port: Int) {
        harness.client.connect("127.0.0.1", port, "srv_seq", "Poco M4 Pro", "cli_seq", "Poco X6")
        val incoming = awaitState(harness.serverSessions.incomingRequest) { it != null }!!
        harness.serverSessions.respondToIncomingRequest(incoming.sessionId, approved = true)
        awaitState(harness.serverSessions.connectionState) { it is ConnectionState.Connected }
        awaitState(harness.clientSessions.connectionState) { it is ConnectionState.Connected }
    }

    @Test
    fun `sequential mutual TLS transfers release BUSY state, stop FGS, preserve history, and verify SHA-256`() =
        runBlocking<Unit> {
            val (harness) = createTrustedPair()
            try {
                val port = harness.server.startServer("srv_seq", "Poco M4 Pro").getOrThrow()

                // --- Transfer 1 ---
                val img1 = File(senderDir, "foto_1.jpg").apply {
                    writeBytes(ByteArray(128 * 1024) { ((it * 17) % 251).toByte() })
                }
                connectTrusted(harness, port)
                harness.senderRepo.addSelectedFiles(
                    listOf(SelectedLocalFile("f1", img1.absolutePath, img1.name, img1.length(), "image/jpeg"))
                )
                kotlinx.coroutines.coroutineScope {
                    val sendJob = async(Dispatchers.IO) { harness.senderRepo.startSendingSelectedFiles() }
                    val offer = awaitState(harness.receiverRepo.incomingOffer) { it != null }!!
                    assertTrue(harness.receiverRepo.approveIncomingTransfer(offer.manifest.transferId))
                    sendJob.await()
                }
                awaitState(harness.senderRepo.transferState) { it is TransferSessionState.Completed }
                awaitState(harness.receiverRepo.transferState) { it is TransferSessionState.Completed }

                // Both devices MUST immediately release sessions and stop FGS without force-close.
                awaitNotBusy(harness.clientSessions)
                awaitNotBusy(harness.serverSessions)
                assertFalse(harness.senderServiceCtrl.isServiceActive.value)
                assertFalse(harness.receiverServiceCtrl.isServiceActive.value)

                val txHistory1 = harness.senderRepo.transferHistory.first()
                val rxHistory1 = harness.receiverRepo.transferHistory.first()
                assertEquals(1, txHistory1.size)
                assertEquals(1, rxHistory1.size)

                // --- Transfer 2 (must NOT fail with SERVER_BUSY) ---
                val img2 = File(senderDir, "foto_2.jpg").apply {
                    writeBytes(ByteArray(96 * 1024) { ((it * 29) % 241).toByte() })
                }
                connectTrusted(harness, port)
                harness.senderRepo.addSelectedFiles(
                    listOf(SelectedLocalFile("f2", img2.absolutePath, img2.name, img2.length(), "image/jpeg"))
                )
                kotlinx.coroutines.coroutineScope {
                    val sendJob = async(Dispatchers.IO) { harness.senderRepo.startSendingSelectedFiles() }
                    val offer = awaitState(harness.receiverRepo.incomingOffer) { it != null }!!
                    assertTrue(harness.receiverRepo.approveIncomingTransfer(offer.manifest.transferId))
                    sendJob.await()
                }
                awaitState(harness.senderRepo.transferState) { it is TransferSessionState.Completed }
                awaitState(harness.receiverRepo.transferState) { it is TransferSessionState.Completed }

                awaitNotBusy(harness.clientSessions)
                awaitNotBusy(harness.serverSessions)
                assertFalse(harness.senderServiceCtrl.isServiceActive.value)
                assertFalse(harness.receiverServiceCtrl.isServiceActive.value)

                // History from Transfer 1 MUST still be present.
                assertEquals(2, harness.senderRepo.transferHistory.first().size)
                assertEquals(2, harness.receiverRepo.transferHistory.first().size)

                // Verify both files arrived intact.
                listOf(img1, img2).forEach { src ->
                    val dst = File(receiverDir, src.name)
                    assertTrue(dst.exists())
                    val srcSha = FileInputStream(src).use { verifier.computeSha256(it).second }
                    val dstSha = FileInputStream(dst).use { verifier.computeSha256(it).second }
                    assertEquals(srcSha, dstSha)
                }
            } finally {
                harness.client.shutdown()
                harness.server.shutdown()
            }
        }

    @Test
    fun `rejected transfer releases session and allows next transfer without BUSY`() = runBlocking<Unit> {
        val (harness) = createTrustedPair()
        try {
            val port = harness.server.startServer("srv_seq", "Poco M4 Pro").getOrThrow()
            val file1 = File(senderDir, "tolak.bin").apply { writeBytes(ByteArray(4096) { 5 }) }

            connectTrusted(harness, port)
            harness.senderRepo.addSelectedFiles(
                listOf(SelectedLocalFile("r1", file1.absolutePath, file1.name, file1.length(), "application/octet-stream"))
            )
            kotlinx.coroutines.coroutineScope {
                val sendJob = async(Dispatchers.IO) { harness.senderRepo.startSendingSelectedFiles() }
                val offer = awaitState(harness.receiverRepo.incomingOffer) { it != null }!!
                assertTrue(harness.receiverRepo.rejectIncomingTransfer(offer.manifest.transferId))
                sendJob.await()
            }
            awaitState(harness.senderRepo.transferState) { it is TransferSessionState.Rejected }
            awaitState(harness.receiverRepo.transferState) { it is TransferSessionState.Rejected }
            awaitNotBusy(harness.clientSessions)
            awaitNotBusy(harness.serverSessions)
            assertFalse(harness.senderServiceCtrl.isServiceActive.value)
            assertFalse(harness.receiverServiceCtrl.isServiceActive.value)

            // Subsequent transfer connects and succeeds cleanly.
            connectTrusted(harness, port)
            kotlinx.coroutines.coroutineScope {
                val sendJob = async(Dispatchers.IO) { harness.senderRepo.startSendingSelectedFiles() }
                val offer = awaitState(harness.receiverRepo.incomingOffer) { it != null }!!
                assertTrue(harness.receiverRepo.approveIncomingTransfer(offer.manifest.transferId))
                sendJob.await()
            }
            awaitState(harness.senderRepo.transferState) { it is TransferSessionState.Completed }
            awaitNotBusy(harness.clientSessions)
            awaitNotBusy(harness.serverSessions)
        } finally {
            harness.client.shutdown()
            harness.server.shutdown()
        }
    }

    @Test
    fun `failed sender transfer releases session and allows next transfer without BUSY`() = runBlocking<Unit> {
        val (harness) = createTrustedPair()
        try {
            val port = harness.server.startServer("srv_seq", "Poco M4 Pro").getOrThrow()
            val missing = File(senderDir, "tidak_ada.pdf")

            connectTrusted(harness, port)
            harness.senderRepo.addSelectedFiles(
                listOf(SelectedLocalFile("m1", missing.absolutePath, missing.name, 512L, "application/pdf"))
            )
            kotlinx.coroutines.coroutineScope {
                val sendJob = async(Dispatchers.IO) { harness.senderRepo.startSendingSelectedFiles() }
                val offer = awaitState(harness.receiverRepo.incomingOffer) { it != null }!!
                assertTrue(harness.receiverRepo.approveIncomingTransfer(offer.manifest.transferId))
                sendJob.await()
            }
            awaitState(harness.senderRepo.transferState) { it is TransferSessionState.Failed }
            awaitNotBusy(harness.clientSessions)
            awaitNotBusy(harness.serverSessions)
            assertFalse(harness.senderServiceCtrl.isServiceActive.value)
            assertFalse(harness.receiverServiceCtrl.isServiceActive.value)

            // Follow-up valid transfer succeeds cleanly.
            harness.senderRepo.clearSelectedFiles()
            val okFile = File(senderDir, "ok.txt").apply { writeText("aman", Charsets.UTF_8) }
            connectTrusted(harness, port)
            harness.senderRepo.addSelectedFiles(
                listOf(SelectedLocalFile("ok1", okFile.absolutePath, okFile.name, okFile.length(), "text/plain"))
            )
            kotlinx.coroutines.coroutineScope {
                val sendJob = async(Dispatchers.IO) { harness.senderRepo.startSendingSelectedFiles() }
                val offer = awaitState(harness.receiverRepo.incomingOffer) { it != null }!!
                assertTrue(harness.receiverRepo.approveIncomingTransfer(offer.manifest.transferId))
                sendJob.await()
            }
            awaitState(harness.senderRepo.transferState) { it is TransferSessionState.Completed }
            awaitNotBusy(harness.clientSessions)
            awaitNotBusy(harness.serverSessions)
        } finally {
            harness.client.shutdown()
            harness.server.shutdown()
        }
    }

    // --- NSD Cross-OEM Hardening Fakes & Tests ---

    private class FakeDiscoveryHandle(val id: Int) : NsdDiscoveryHandle

    private class FakeDiscoveryAdapter : NsdDiscoveryAdapter {
        var startCount = 0
        var stopCount = 0
        var multicastHeld = false
        val discoveryCallbacks = mutableListOf<NsdDiscoveryCallback>()
        val resolveRequests = mutableListOf<Pair<RawDiscoveredService, NsdResolveCallback>>()
        val cancelledResolutions = mutableListOf<String>()

        override fun startDiscovery(
            serviceType: String,
            callback: NsdDiscoveryCallback
        ): Result<NsdDiscoveryHandle> {
            startCount++
            discoveryCallbacks.add(callback)
            return Result.success(FakeDiscoveryHandle(startCount))
        }

        override fun stopDiscovery(handle: NsdDiscoveryHandle): Result<Unit> {
            stopCount++
            return Result.success(Unit)
        }

        override fun resolveService(
            service: RawDiscoveredService,
            callback: NsdResolveCallback
        ): Result<Unit> {
            resolveRequests.add(service to callback)
            return Result.success(Unit)
        }

        override fun cancelPendingResolutions() {}

        override fun cancelResolution(serviceName: String) {
            cancelledResolutions.add(serviceName)
        }

        override fun acquireMulticastLock() {
            multicastHeld = true
        }

        override fun releaseMulticastLock() {
            multicastHeld = false
        }
    }

    private class FakeRegHandle(val id: Int) : NsdRegistrationHandle

    private class FakePlatformAdapter : NsdPlatformAdapter {
        var registerCount = 0
        var multicastHeld = false
        val callbacks = mutableListOf<NsdRegistrationCallback>()

        override fun registerService(
            config: NsdServiceConfiguration,
            callback: NsdRegistrationCallback
        ): Result<NsdRegistrationHandle> {
            registerCount++
            callbacks.add(callback)
            return Result.success(FakeRegHandle(registerCount))
        }

        override fun unregisterService(handle: NsdRegistrationHandle): Result<Unit> = Result.success(Unit)

        override fun acquireMulticastLock() {
            multicastHeld = true
        }

        override fun releaseMulticastLock() {
            multicastHeld = false
        }
    }

    @Test
    fun `NsdDiscoveryManager retries startDiscovery once on FAILURE_ALREADY_ACTIVE then fails on second`() = runTest {
        val adapter = FakeDiscoveryAdapter()
        val scheduledRetries = mutableListOf<() -> Unit>()
        val manager = NsdDiscoveryManager(
            adapter = adapter,
            busyRetryScheduler = { _, action -> scheduledRetries.add(action) }
        )

        manager.startDiscovery("self01")
        assertEquals(1, adapter.startCount)
        assertTrue(manager.state.value is NsdDiscoveryState.Discovering)

        // First FAILURE_ALREADY_ACTIVE schedules a delayed retry instead of failing immediately.
        adapter.discoveryCallbacks[0].onStartDiscoveryFailed(NsdManager.FAILURE_ALREADY_ACTIVE)
        assertTrue(manager.state.value is NsdDiscoveryState.Discovering)
        assertEquals(1, scheduledRetries.size)
        assertTrue(adapter.multicastHeld)

        // Execute scheduled retry -> calls startDiscovery a second time.
        scheduledRetries.removeAt(0).invoke()
        assertEquals(2, adapter.startCount)

        // Second FAILURE_ALREADY_ACTIVE stops retrying and reports Failed.
        adapter.discoveryCallbacks[1].onStartDiscoveryFailed(NsdManager.FAILURE_ALREADY_ACTIVE)
        val failed = manager.state.value as NsdDiscoveryState.Failed
        assertEquals(NsdManager.FAILURE_ALREADY_ACTIVE, failed.errorCode)
        assertFalse(adapter.multicastHeld)
        assertTrue(scheduledRetries.isEmpty())
    }

    @Test
    fun `NsdDiscoveryManager times out stalled resolve so second OEM peer is still discovered`() = runTest {
        val adapter = FakeDiscoveryAdapter()
        val scheduledTimeouts = mutableListOf<Pair<() -> Unit, Boolean>>()
        val manager = NsdDiscoveryManager(
            adapter = adapter,
            resolveTimeoutScheduler = { _, action ->
                val idx = scheduledTimeouts.size
                scheduledTimeouts.add(action to false)
                val cancel: () -> Unit = {
                    val current = scheduledTimeouts[idx]
                    scheduledTimeouts[idx] = current.first to true
                }
                cancel
            }
        )

        manager.startDiscovery("self01")
        val cb = adapter.discoveryCallbacks.last()
        cb.onServiceFound(RawDiscoveredService("Oppo A58 Stalled", "_sharelish._tcp."))
        cb.onServiceFound(RawDiscoveredService("Poco M4 Pro", "_sharelish._tcp."))
        assertEquals(1, adapter.resolveRequests.size)
        assertEquals("Oppo A58 Stalled", adapter.resolveRequests[0].first.serviceName)

        // Trigger timeout for first stalled peer.
        val (timeoutAction, cancelled) = scheduledTimeouts[0]
        assertFalse(cancelled)
        timeoutAction.invoke()

        // Adapter must cancel the stalled callback and advance queue to Poco M4 Pro.
        assertEquals(listOf("Oppo A58 Stalled"), adapter.cancelledResolutions)
        assertEquals(2, adapter.resolveRequests.size)
        assertEquals("Poco M4 Pro", adapter.resolveRequests[1].first.serviceName)

        adapter.resolveRequests[1].second.onServiceResolved(
            ResolvedNsdService(
                serviceName = "Poco M4 Pro",
                serviceType = "_sharelish._tcp.",
                hostAddress = "192.168.1.44",
                port = 45000,
                attributes = mapOf("v" to "1", "id" to "poco_m4", "name" to "Poco M4 Pro")
            )
        )
        assertEquals(1, manager.devices.value.size)
        assertEquals("poco_m4", manager.devices.value.first().deviceId)
        // Second peer's timeout must have been cancelled upon success.
        assertTrue(scheduledTimeouts[1].second)
    }

    @Test
    fun `NsdDiscoveryManager ignores delayed busy retry after stopDiscovery`() = runTest {
        val adapter = FakeDiscoveryAdapter()
        val scheduledRetries = mutableListOf<() -> Unit>()
        val manager = NsdDiscoveryManager(
            adapter = adapter,
            busyRetryScheduler = { _, action -> scheduledRetries.add(action) }
        )

        manager.startDiscovery("self01")
        val cb = adapter.discoveryCallbacks.last()
        cb.onServiceFound(RawDiscoveredService("Busy Peer", "_sharelish._tcp."))
        adapter.resolveRequests[0].second.onResolveFailed("Busy Peer", NsdManager.FAILURE_ALREADY_ACTIVE)
        assertEquals(1, scheduledRetries.size)

        manager.stopDiscovery()
        scheduledRetries.removeAt(0).invoke()

        // Must NOT issue another resolve after stopDiscovery.
        assertEquals(1, adapter.resolveRequests.size)
        assertEquals(NsdDiscoveryState.Inactive, manager.state.value)
    }

    @Test
    fun `NsdServiceManager retries registration once on FAILURE_ALREADY_ACTIVE and drops retry after stop`() = runTest {
        val adapter = FakePlatformAdapter()
        val scheduledRetries = mutableListOf<() -> Unit>()
        val manager = NsdServiceManager(
            platformAdapter = adapter,
            portAllocator = object : LocalPortAllocator {
                override fun allocateEphemeralPort(): Result<Int> = Result.success(47777)
            },
            busyRetryScheduler = { _, action -> scheduledRetries.add(action) }
        )

        manager.startRegistration("Oppo A58", "oppo58")
        assertEquals(1, adapter.registerCount)

        adapter.callbacks[0].onRegistrationFailed(NsdManager.FAILURE_ALREADY_ACTIVE)
        assertTrue(manager.state.value is NsdRegistrationState.Preparing)
        assertEquals(1, scheduledRetries.size)

        scheduledRetries.removeAt(0).invoke()
        assertEquals(2, adapter.registerCount)

        // Second failure gives up cleanly.
        adapter.callbacks[1].onRegistrationFailed(NsdManager.FAILURE_ALREADY_ACTIVE)
        val failed = manager.state.value as NsdRegistrationState.Failed
        assertEquals(NsdFailureReason.ALREADY_ACTIVE, failed.reason)
        assertFalse(adapter.multicastHeld)

        // New registration stopped before retry fires must drop the retry.
        manager.startRegistration("Oppo A58", "oppo58")
        adapter.callbacks[2].onRegistrationFailed(NsdManager.FAILURE_ALREADY_ACTIVE)
        assertEquals(1, scheduledRetries.size)
        manager.stopRegistration()
        scheduledRetries.removeAt(0).invoke()
        assertEquals(3, adapter.registerCount)
        assertEquals(NsdRegistrationState.Inactive, manager.state.value)
    }
}

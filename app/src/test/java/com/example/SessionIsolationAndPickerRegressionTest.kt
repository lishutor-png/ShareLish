package com.example

import com.example.core.common.AppDispatchers
import com.example.core.common.DeviceInfoProvider
import com.example.core.diagnostics.ShareLishDiagnostics
import com.example.core.network.ConnectivityStatus
import com.example.core.network.NetworkMonitor
import com.example.core.network.NetworkStatus
import com.example.core.network.nsd.DiscoveredDevice
import com.example.core.network.tcp.ActiveConnectionSession
import com.example.core.network.tcp.ConnectionSessionManager
import com.example.core.network.tcp.ConnectionState
import com.example.core.network.tcp.IncomingConnectionRequest
import com.example.core.network.tcp.SessionRole
import com.example.core.network.tcp.TcpClientManager
import com.example.core.network.tcp.TcpServerManager
import com.example.core.storage.LocalDirectoryStorageTarget
import com.example.core.storage.LocalFileStreamReader
import com.example.core.transfer.FileTransferEngine
import com.example.core.transfer.SelectedLocalFile
import com.example.core.transfer.TransferErrorCode
import com.example.core.transfer.TransferSessionState
import com.example.data.local.PreferencesDataSource
import com.example.data.local.StoredPreferences
import com.example.data.repository.DefaultConnectionRepository
import com.example.data.repository.DefaultNetworkRepository
import com.example.data.repository.DefaultSettingsRepository
import com.example.data.repository.DefaultTransferRepository
import com.example.domain.model.TransferState
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class SessionIsolationAndPickerRegressionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class TestDispatchers(dispatcher: CoroutineDispatcher) : AppDispatchers {
        override val io: CoroutineDispatcher = dispatcher
        override val default: CoroutineDispatcher = dispatcher
        override val main: CoroutineDispatcher = dispatcher
    }

    private class FakeNetworkMonitor(initial: NetworkStatus) : NetworkMonitor {
        val state = MutableStateFlow(initial)
        override fun observeNetworkStatus(): Flow<NetworkStatus> = state
        override fun getCurrentNetworkStatus(): NetworkStatus = state.value
    }

    private class FakePrefs : PreferencesDataSource {
        private val flow = MutableStateFlow(StoredPreferences(customDeviceName = "HP 1"))
        override val preferencesFlow: Flow<StoredPreferences> = flow
        override suspend fun setCustomDeviceName(name: String) = flow.update { it.copy(customDeviceName = name) }
        override suspend fun clearCustomDeviceName() = flow.update { it.copy(customDeviceName = null) }
        override suspend fun setThemeModeKey(key: String) = flow.update { it.copy(themeModeKey = key) }
        override suspend fun setStorageFolderKey(key: String) = flow.update { it.copy(storageFolderKey = key) }
        override suspend fun setAnonymousDeviceId(id: String) = flow.update { it.copy(anonymousDeviceId = id) }
    }

    private class FakeDeviceInfo : DeviceInfoProvider {
        override fun getDefaultDeviceName(): String = "HP 1"
        override fun getAndroidSdkInt(): Int = 36
    }

    private val wifiReady = NetworkStatus(
        connectivityStatus = ConnectivityStatus.CONNECTED_WIFI,
        isWifiConnected = true,
        isLocalNetworkAvailable = true,
        isValidated = true
    )

    private fun createLoopbackPair(): Pair<Socket, Socket> {
        ServerSocket(0).use { server ->
            val client = Socket("127.0.0.1", server.localPort)
            val accepted = server.accept()
            return client to accepted
        }
    }

    private fun sampleSession(
        sessionId: String,
        peerDeviceId: String,
        peerName: String,
        role: SessionRole = SessionRole.SENDER
    ) = ActiveConnectionSession(
        sessionId = sessionId,
        requestId = "req_$sessionId",
        peerDeviceId = peerDeviceId,
        peerDisplayName = peerName,
        role = role,
        protocolVersion = 1,
        sessionTokenFingerprint = "fp_$sessionId",
        connectedAtMillis = 1_000L,
        isTlsEncrypted = true,
        tlsProtocol = "TLSv1.3"
    )

    @Before
    fun setUp() {
        ShareLishDiagnostics.clear()
    }

    @Test
    fun `switching from HP 2 to HP 3 clears stale state and preserves HP 2 transfer history`() = runTest {
        val ioDispatchers = TestDispatchers(Dispatchers.IO)
        val receiveDir = tempFolder.newFolder("hp2_receive")
        val sourceFile = tempFolder.newFile("photo_hp2.txt").apply { writeText("payload hp2") }
        val senderRepo = DefaultTransferRepository(
            dispatchers = ioDispatchers,
            streamReader = LocalFileStreamReader(),
            fileTransferEngine = FileTransferEngine()
        )
        val receiverRepo = DefaultTransferRepository(
            dispatchers = ioDispatchers,
            streamWriter = LocalDirectoryStorageTarget(
                baseDirectory = receiveDir,
                availableBytesProvider = { 100L * 1024L * 1024L }
            ),
            fileTransferEngine = FileTransferEngine()
        )

        val testDispatcher = StandardTestDispatcher(testScheduler)
        val testDispatchers = TestDispatchers(testDispatcher)
        val monitor = FakeNetworkMonitor(NetworkStatus.Disconnected)
        val sessionManager = ConnectionSessionManager()
        val connectionRepo = DefaultConnectionRepository(
            sessionManager = sessionManager,
            tcpServerManager = TcpServerManager(sessionManager, dispatchers = testDispatchers),
            tcpClientManager = TcpClientManager(sessionManager, dispatchers = testDispatchers),
            networkRepository = DefaultNetworkRepository(monitor),
            settingsRepository = DefaultSettingsRepository(FakePrefs(), FakeDeviceInfo()),
            dispatchers = testDispatchers,
            onStartingNewConnection = { peerDeviceId ->
                senderRepo.clearStaleTransferStateForNewConnection(peerDeviceId)
            }
        )

        val (hp1Socket, hp2Socket) = createLoopbackPair()
        try {
            kotlinx.coroutines.withContext(Dispatchers.IO) {
                val senderSessionJob = launch {
                    senderRepo.onSessionEstablished(
                        socket = hp1Socket,
                        session = sampleSession("sess_hp2", "dev_hp2", "HP 2", SessionRole.SENDER),
                        localDeviceId = "dev_hp1",
                        generation = 1L
                    )
                }
                val receiverSessionJob = launch {
                    receiverRepo.onSessionEstablished(
                        socket = hp2Socket,
                        session = sampleSession("sess_hp2", "dev_hp1", "HP 1", SessionRole.RECEIVER),
                        localDeviceId = "dev_hp2",
                        generation = 1L
                    )
                }

                // Allow session coroutines to register active sockets before starting send
                kotlinx.coroutines.delay(100L)

                senderRepo.addSelectedFiles(
                    listOf(
                        SelectedLocalFile(
                            fileId = "f1",
                            uriString = sourceFile.absolutePath,
                            displayName = sourceFile.name,
                            sizeBytes = sourceFile.length(),
                            mimeType = "text/plain"
                        )
                    )
                )

                val sendJob = launch {
                    senderRepo.startSendingSelectedFiles()
                }

                val offer = withTimeout(5_000L) {
                    receiverRepo.incomingOffer.first { it != null }!!
                }
                assertTrue(receiverRepo.approveIncomingTransfer(offer.manifest.transferId))

                withTimeout(5_000L) {
                    sendJob.join()
                    receiverSessionJob.join()
                }
                senderSessionJob.cancel()
            }

            val completed = senderRepo.transferState.value
            assertTrue("Expected Completed for HP 2, got $completed", completed is TransferSessionState.Completed)
            assertEquals("HP 2", (completed as TransferSessionState.Completed).peerName)
            assertEquals(1, senderRepo.transferHistory.first().size)
            assertEquals(TransferState.COMPLETED, senderRepo.transferHistory.first().first().state)
            assertEquals("HP 2", senderRepo.transferHistory.first().first().peerDeviceName)

            // Queue another file left over from HP 2 context, then switch to HP 3
            senderRepo.addSelectedFiles(
                listOf(
                    SelectedLocalFile(
                        fileId = "f_stale",
                        uriString = sourceFile.absolutePath + ".stale",
                        displayName = "stale_hp2.txt",
                        sizeBytes = sourceFile.length(),
                        mimeType = "text/plain"
                    )
                )
            )
            assertEquals(1, senderRepo.selectedFiles.value.size)

            val hp3 = DiscoveredDevice(
                deviceId = "dev_hp3",
                displayName = "HP 3",
                serviceName = "HP 3",
                hostAddress = "127.0.0.1",
                port = 45001,
                protocolVersion = "1"
            )
            connectionRepo.connectToDevice(hp3)

            // Stale HP 2 Completed state & selected files must be cleared, while HP 2 history remains intact
            assertEquals(TransferSessionState.Idle, senderRepo.transferState.value)
            assertNull(senderRepo.incomingOffer.value)
            assertTrue(senderRepo.selectedFiles.value.isEmpty())
            val history = senderRepo.transferHistory.first()
            assertEquals(1, history.size)
            assertEquals("HP 2", history.first().peerDeviceName)
            assertEquals(TransferState.COMPLETED, history.first().state)
        } finally {
            runCatching { hp1Socket.close() }
            runCatching { hp2Socket.close() }
            connectionRepo.shutdown()
        }
    }

    @Test
    fun `callbacks and cleanup from old session do not mutate new session state`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val dispatchers = TestDispatchers(dispatcher)
        val manager = ConnectionSessionManager()

        // Session 1: HP 2
        val gen1 = manager.beginSession("dev_hp2", ConnectionState.Connecting("HP 2", "dev_hp2"))
        assertTrue(
            manager.updateStateIfCurrent(
                gen1,
                ConnectionState.Connected(sampleSession("sess_hp2", "dev_hp2", "HP 2"))
            )
        )

        // Session 2: HP 3 replaces HP 2
        val gen2 = manager.beginSession("dev_hp3", ConnectionState.Connecting("HP 3", "dev_hp3"))

        // Late callback from HP 2 (wrong generation) must be rejected
        assertFalse(
            manager.updateStateIfCurrent(
                gen1,
                ConnectionState.Connected(sampleSession("sess_hp2", "dev_hp2", "HP 2"))
            )
        )
        manager.finishSessionIfCurrent(gen1, ConnectionState.Disconnected("HP 2", "Sesi lama selesai."))

        // Even with current generation, mismatched peerDeviceId must be rejected
        assertFalse(
            manager.updateStateIfCurrent(
                gen2,
                ConnectionState.Connected(sampleSession("sess_hp2", "dev_hp2", "HP 2"))
            )
        )
        assertEquals(ConnectionState.Connecting("HP 3", "dev_hp3"), manager.connectionState.value)

        // Late socket close on old session in DefaultTransferRepository must not clobber gen 2
        val transferRepo = DefaultTransferRepository(dispatchers = dispatchers)
        val (s1Client, s1Server) = createLoopbackPair()
        val (s2Client, s2Server) = createLoopbackPair()
        try {
            val job1 = launch {
                transferRepo.onSessionEstablished(
                    socket = s1Client,
                    session = sampleSession("sess_hp2", "dev_hp2", "HP 2"),
                    localDeviceId = "dev_hp1",
                    generation = 1L
                )
            }
            runCurrent()

            val job2 = launch {
                transferRepo.onSessionEstablished(
                    socket = s2Client,
                    session = sampleSession("sess_hp3", "dev_hp3", "HP 3"),
                    localDeviceId = "dev_hp1",
                    generation = 2L
                )
            }
            runCurrent()

            // Cancel gen 1 session; gen 2 socket must stay open and usable
            job1.cancel()
            runCurrent()
            assertFalse(s2Client.isClosed)
            assertTrue(s2Client.isConnected)

            // Sending with closed gen 2 fails cleanly only when gen 2 itself is closed
            s2Client.close()
            job2.cancel()
        } finally {
            runCatching { s1Client.close() }
            runCatching { s1Server.close() }
            runCatching { s2Client.close() }
            runCatching { s2Server.close() }
            manager.dispose()
        }
    }

    @Test
    fun `approval and SAS verification code are strictly bound to matching peerDeviceId and sessionId`() = runTest {
        val manager = ConnectionSessionManager()

        // Incoming approval for HP 3
        val genIncoming = manager.beginSession("dev_hp3", ConnectionState.Connecting("HP 3", "dev_hp3"))
        val incomingReq = IncomingConnectionRequest(
            requestId = "req_hp3",
            sessionId = "sess_hp3",
            senderDeviceId = "dev_hp3",
            senderDisplayName = "HP 3",
            protocolVersion = 1,
            requestedAtMillis = 1_000L,
            expiresAtMillis = 31_000L,
            verificationCode = "482913",
            peerCertFingerprintShort = "AA:BB:CC:DD",
            isTlsVerified = true,
            requiresCodeVerification = true
        )
        val incomingDeferred = manager.registerIncomingApproval(genIncoming, incomingReq)
        assertNotNull(incomingDeferred)

        // Wrong sessionId from HP 2 must be rejected
        assertFalse(manager.respondToIncomingRequest("sess_hp2", true))
        assertFalse(manager.respondToVerificationCode("sess_hp2", true))
        assertNotNull(manager.incomingRequest.value)

        // Matching sessionId + active peerDeviceId succeeds
        assertTrue(manager.respondToVerificationCode("sess_hp3", true))
        assertTrue(incomingDeferred!!.await())

        // Outgoing SAS code verification for HP 3
        val genOutgoing = manager.beginSession("dev_hp3", ConnectionState.Connecting("HP 3", "dev_hp3"))
        val outgoingDeferred = manager.registerOutgoingCodeVerification(
            generation = genOutgoing,
            sessionId = "sess_out_hp3",
            peerName = "HP 3",
            peerDeviceId = "dev_hp3",
            verificationCode = "193847",
            peerCertFingerprintShort = "11:22:33:44",
            isFingerprintChanged = false,
            tlsProtocol = "TLSv1.3"
        )
        assertNotNull(outgoingDeferred)

        // Stale sessionId cannot approve HP 3's SAS verification
        assertFalse(manager.respondToVerificationCode("sess_hp2", true))
        assertFalse(manager.respondToVerificationCode("sess_hp3", true))
        assertTrue(outgoingDeferred!!.isActive)

        // Only matching sessionId approves
        assertTrue(manager.respondToVerificationCode("sess_out_hp3", true))
        assertTrue(outgoingDeferred.await())

        // Mismatched peerDeviceId in incoming request cannot be approved
        val genMismatch = manager.beginSession("dev_hp3", ConnectionState.Connecting("HP 3", "dev_hp3"))
        val spoofedReq = incomingReq.copy(sessionId = "sess_spoof", senderDeviceId = "dev_hp2")
        val spoofedDeferred = manager.registerIncomingApproval(genMismatch, spoofedReq)
        assertNotNull(spoofedDeferred)
        assertFalse(manager.respondToIncomingRequest("sess_spoof", true))
        assertFalse(manager.respondToVerificationCode("sess_spoof", true))
        assertTrue(spoofedDeferred!!.isActive)

        manager.dispose()
    }

    @Test
    fun `transient network blip during active session does not disconnect but sustained loss does`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val dispatchers = TestDispatchers(dispatcher)
        val monitor = FakeNetworkMonitor(wifiReady)
        val sessionManager = ConnectionSessionManager()
        val repo = DefaultConnectionRepository(
            sessionManager = sessionManager,
            tcpServerManager = TcpServerManager(sessionManager, dispatchers = dispatchers),
            tcpClientManager = TcpClientManager(sessionManager, dispatchers = dispatchers),
            networkRepository = DefaultNetworkRepository(monitor),
            settingsRepository = DefaultSettingsRepository(FakePrefs(), FakeDeviceInfo()),
            dispatchers = dispatchers,
            networkDropGraceMs = 500L
        )

        val gen = sessionManager.beginSession("dev_hp3", ConnectionState.Connecting("HP 3", "dev_hp3"))
        sessionManager.updateStateIfCurrent(
            gen,
            ConnectionState.Connected(sampleSession("sess_hp3", "dev_hp3", "HP 3"))
        )
        runCurrent()

        // Simulate transient blip while opening/returning from SAF file picker
        monitor.state.value = NetworkStatus.Disconnected
        runCurrent()
        advanceTimeBy(200L)
        runCurrent()

        // Wi-Fi recovers before grace period expires -> session MUST stay connected
        monitor.state.value = wifiReady
        advanceTimeBy(600L)
        runCurrent()
        assertTrue(repo.connectionState.value is ConnectionState.Connected)

        // Sustained Wi-Fi loss past grace period -> disconnects cleanly with Wi-Fi reason
        monitor.state.value = NetworkStatus.Disconnected
        advanceTimeBy(600L)
        advanceUntilIdle()
        val disconnected = repo.connectionState.value as ConnectionState.Disconnected
        assertEquals("HP 3", disconnected.peerName)
        assertEquals("Koneksi Wi-Fi terputus.", disconnected.reason)

        repo.shutdown()
    }

    @Test
    fun `sending on a closed socket fails with DISCONNECTED and never reports Completed`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val dispatchers = TestDispatchers(dispatcher)
        val transferRepo = DefaultTransferRepository(
            dispatchers = dispatchers,
            streamReader = LocalFileStreamReader(),
            fileTransferEngine = FileTransferEngine()
        )

        val tempFile: File = tempFolder.newFile("sample.txt").apply { writeText("hello sharelish") }
        val (client, server) = createLoopbackPair()
        try {
            val sessionJob = async {
                transferRepo.onSessionEstablished(
                    socket = client,
                    session = sampleSession("sess_dead", "dev_hp3", "HP 3"),
                    localDeviceId = "dev_hp1",
                    generation = 7L
                )
            }
            runCurrent()

            transferRepo.addSelectedFiles(
                listOf(
                    SelectedLocalFile(
                        fileId = "file_dead",
                        uriString = tempFile.absolutePath,
                        displayName = tempFile.name,
                        sizeBytes = tempFile.length(),
                        mimeType = "text/plain"
                    )
                )
            )

            // Close socket before user taps Send (dead socket scenario after picker/background)
            client.close()
            server.close()

            transferRepo.startSendingSelectedFiles()

            val state = transferRepo.transferState.value
            assertFalse("Closed socket must never report Completed", state is TransferSessionState.Completed)
            assertTrue("Expected Failed state, got $state", state is TransferSessionState.Failed)
            val failed = state as TransferSessionState.Failed
            assertEquals(TransferErrorCode.DISCONNECTED, failed.errorCode)
            assertTrue(failed.message.contains("HP 3"))

            val diagCodes = ShareLishDiagnostics.snapshot().map { it.code }
            assertTrue(
                "Expected SEND_ABORTED_DISCONNECTED in $diagCodes",
                diagCodes.contains("SEND_ABORTED_DISCONNECTED")
            )

            sessionJob.cancel()
        } finally {
            runCatching { client.close() }
            runCatching { server.close() }
        }
    }
}

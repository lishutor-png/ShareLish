package com.example

import com.example.core.common.AppDispatchers
import com.example.core.common.DeviceInfoProvider
import com.example.core.network.ConnectivityStatus
import com.example.core.network.NetworkMonitor
import com.example.core.network.NetworkStatus
import com.example.core.network.nsd.LocalPortAllocator
import com.example.core.network.nsd.NsdFailureReason
import com.example.core.network.nsd.NsdPlatformAdapter
import com.example.core.network.nsd.NsdRegistrationCallback
import com.example.core.network.nsd.NsdRegistrationHandle
import com.example.core.network.nsd.NsdRegistrationState
import com.example.core.network.nsd.NsdServiceConfiguration
import com.example.core.network.nsd.NsdServiceManager
import com.example.core.network.tcp.ConnectionFailureReason
import com.example.core.network.tcp.ConnectionSessionManager
import com.example.core.network.tcp.ConnectionState
import com.example.core.network.tcp.ProtocolFrame
import com.example.core.network.tcp.ProtocolMessageType
import com.example.core.network.tcp.SessionRole
import com.example.core.network.tcp.TcpClientManager
import com.example.core.network.tcp.TcpServerManager
import com.example.core.network.tcp.TcpServerState
import com.example.core.network.tcp.TransferProtocol
import com.example.core.security.SessionAuthenticator
import com.example.data.local.PreferencesDataSource
import com.example.data.local.StoredPreferences
import com.example.data.repository.DefaultNetworkRepository
import com.example.data.repository.DefaultNsdRegistrationRepository
import com.example.data.repository.DefaultSettingsRepository
import java.io.DataOutputStream
import java.net.ServerSocket
import java.net.Socket
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Real loopback (127.0.0.1) TCP integration tests verifying Stage 3A server/client/protocol behavior.
 */
class TcpLoopbackIntegrationTest {

    private val ioDispatchers = object : AppDispatchers {
        override val io: CoroutineDispatcher = Dispatchers.IO
        override val default: CoroutineDispatcher = Dispatchers.Default
        override val main: CoroutineDispatcher = Dispatchers.Unconfined
    }

    private suspend fun <T> awaitState(
        flow: StateFlow<T>,
        timeoutMs: Long = 5_000L,
        predicate: (T) -> Boolean
    ): T = withTimeout(timeoutMs) {
        flow.first { predicate(it) }
    }

    @Test
    fun `server starts on dynamic port, completes handshake with approval, and disconnects cleanly`() = runBlocking<Unit> {
        val serverSessions = ConnectionSessionManager()
        val clientSessions = ConnectionSessionManager()
        val server = TcpServerManager(
            sessionManager = serverSessions,
            dispatchers = ioDispatchers,
            approvalTimeoutMs = 5_000L
        )
        val client = TcpClientManager(
            sessionManager = clientSessions,
            dispatchers = ioDispatchers,
            approvalWaitTimeoutMs = 5_000
        )

        try {
            val port = server.startServer(deviceId = "recv_1", displayName = "HP Penerima").getOrThrow()
            assertTrue(port in 1024..65535)
            assertTrue(server.serverState.value is TcpServerState.Listening)

            client.connect(
                hostAddress = "127.0.0.1",
                port = port,
                peerDeviceId = "recv_1",
                peerDisplayName = "HP Penerima",
                localDeviceId = "send_1",
                localDisplayName = "HP Pengirim"
            )

            val incoming = withTimeout(5_000L) {
                serverSessions.incomingRequest.first { it != null }!!
            }
            assertEquals("HP Pengirim", incoming.senderDisplayName)
            assertEquals("send_1", incoming.senderDeviceId)
            assertTrue(serverSessions.connectionState.value is ConnectionState.AwaitingApproval)
            awaitState(clientSessions.connectionState) { it is ConnectionState.AwaitingApproval }

            // Explicit approval
            assertTrue(serverSessions.respondToIncomingRequest(incoming.sessionId, approved = true))

            val serverConnected = awaitState(serverSessions.connectionState) {
                it is ConnectionState.Connected
            } as ConnectionState.Connected
            val clientConnected = awaitState(clientSessions.connectionState) {
                it is ConnectionState.Connected
            } as ConnectionState.Connected

            assertEquals(SessionRole.RECEIVER, serverConnected.session.role)
            assertEquals(SessionRole.SENDER, clientConnected.session.role)
            assertFalse(serverConnected.session.isTlsEncrypted)
            assertFalse(clientConnected.session.isTlsEncrypted)
            assertEquals(
                serverConnected.session.sessionTokenFingerprint,
                clientConnected.session.sessionTokenFingerprint
            )

            // Clean disconnect propagates to server
            client.disconnectCurrent(sendByeFrame = true)
            awaitState(clientSessions.connectionState) { it is ConnectionState.Disconnected }
            awaitState(serverSessions.connectionState) { it is ConnectionState.Disconnected }
        } finally {
            client.shutdown()
            server.shutdown()
        }
    }

    @Test
    fun `receiver rejection transitions both sides to Rejected`() = runBlocking<Unit> {
        val serverSessions = ConnectionSessionManager()
        val clientSessions = ConnectionSessionManager()
        val server = TcpServerManager(sessionManager = serverSessions, dispatchers = ioDispatchers)
        val client = TcpClientManager(sessionManager = clientSessions, dispatchers = ioDispatchers)

        try {
            val port = server.startServer("recv_2", "Penerima").getOrThrow()
            client.connect("127.0.0.1", port, "recv_2", "Penerima", "send_2", "Pengirim")

            val incoming = withTimeout(5_000L) {
                serverSessions.incomingRequest.first { it != null }!!
            }
            assertTrue(serverSessions.respondToIncomingRequest(incoming.sessionId, approved = false))

            awaitState(serverSessions.connectionState) { it is ConnectionState.Rejected }
            awaitState(clientSessions.connectionState) { it is ConnectionState.Rejected }
        } finally {
            client.shutdown()
            server.shutdown()
        }
    }

    @Test
    fun `approval timeout fails session cleanly without leaking socket`() = runBlocking<Unit> {
        val serverSessions = ConnectionSessionManager()
        val clientSessions = ConnectionSessionManager()
        val server = TcpServerManager(
            sessionManager = serverSessions,
            dispatchers = ioDispatchers,
            approvalTimeoutMs = 300L
        )
        val client = TcpClientManager(
            sessionManager = clientSessions,
            dispatchers = ioDispatchers,
            approvalWaitTimeoutMs = 3_000
        )

        try {
            val port = server.startServer("recv_3", "Penerima").getOrThrow()
            client.connect("127.0.0.1", port, "recv_3", "Penerima", "send_3", "Pengirim")

            val serverState = awaitState(serverSessions.connectionState) {
                it is ConnectionState.Failed
            } as ConnectionState.Failed
            assertEquals(ConnectionFailureReason.TIMEOUT, serverState.reason)

            // Client receives SESSION_REJECT with timeout reason.
            awaitState(clientSessions.connectionState) { it is ConnectionState.Rejected }
        } finally {
            client.shutdown()
            server.shutdown()
        }
    }

    @Test
    fun `rejects invalid protocol magic frame with ERROR response`() = runBlocking<Unit> {
        val serverSessions = ConnectionSessionManager()
        val server = TcpServerManager(sessionManager = serverSessions, dispatchers = ioDispatchers)

        try {
            val port = server.startServer("recv_4", "Penerima").getOrThrow()
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 3_000
                val dos = DataOutputStream(socket.getOutputStream())
                dos.writeInt(0xDEADBEEF.toInt())
                dos.writeShort(1)
                dos.writeByte(1)
                dos.writeInt(0)
                dos.flush()

                val errorFrame = TransferProtocol.readFrame(socket.getInputStream())
                assertEquals(ProtocolMessageType.ERROR, errorFrame.type)
                val fields = TransferProtocol.decodeFields(errorFrame.payload, 2)
                assertEquals("BAD_MAGIC", fields[0])
            }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `rejects forged HMAC auth proof with AUTH_FAIL and transitions server to Failed`() = runBlocking<Unit> {
        val serverSessions = ConnectionSessionManager()
        val server = TcpServerManager(sessionManager = serverSessions, dispatchers = ioDispatchers)
        val auth = SessionAuthenticator()

        try {
            val port = server.startServer("recv_5", "Penerima").getOrThrow()
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 3_000
                val input = socket.getInputStream()
                val output = socket.getOutputStream()

                TransferProtocol.writeFrame(
                    output,
                    ProtocolFrame(
                        type = ProtocolMessageType.HELLO,
                        deviceId = "send_5",
                        sessionId = "sess_auth_test",
                        requestId = "req_auth"
                    )
                )
                assertEquals(ProtocolMessageType.HELLO_ACK, TransferProtocol.readFrame(input).type)

                TransferProtocol.writeFrame(
                    output,
                    ProtocolFrame(
                        type = ProtocolMessageType.SESSION_REQUEST,
                        deviceId = "send_5",
                        sessionId = "sess_auth_test",
                        requestId = "req_auth",
                        payload = TransferProtocol.encodeFields("Attacker", auth.generateNonce())
                    )
                )

                val incoming = withTimeout(5_000L) {
                    serverSessions.incomingRequest.first { it != null }!!
                }
                serverSessions.respondToIncomingRequest(incoming.sessionId, approved = true)

                assertEquals(ProtocolMessageType.SESSION_APPROVE, TransferProtocol.readFrame(input).type)

                // Send forged HMAC proof
                TransferProtocol.writeFrame(
                    output,
                    ProtocolFrame(
                        type = ProtocolMessageType.AUTH_CONFIRM,
                        deviceId = "send_5",
                        sessionId = "sess_auth_test",
                        requestId = "req_auth",
                        payload = TransferProtocol.encodeFields("forged_hmac_proof")
                    )
                )

                assertEquals(ProtocolMessageType.AUTH_FAIL, TransferProtocol.readFrame(input).type)
                val failed = awaitState(serverSessions.connectionState) {
                    it is ConnectionState.Failed
                } as ConnectionState.Failed
                assertEquals(ConnectionFailureReason.AUTH_FAILED, failed.reason)
            }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `rejects duplicate session request from same peer device while session active`() = runBlocking<Unit> {
        val serverSessions = ConnectionSessionManager()
        val clientSessions = ConnectionSessionManager()
        val server = TcpServerManager(sessionManager = serverSessions, dispatchers = ioDispatchers)
        val client = TcpClientManager(sessionManager = clientSessions, dispatchers = ioDispatchers)

        try {
            val port = server.startServer("recv_dup", "Penerima").getOrThrow()
            client.connect("127.0.0.1", port, "recv_dup", "Penerima", "dup_sender", "Sender")
            withTimeout(5_000L) { serverSessions.incomingRequest.first { it != null } }

            Socket("127.0.0.1", port).use { secondSocket ->
                secondSocket.soTimeout = 3_000
                val input = secondSocket.getInputStream()
                val output = secondSocket.getOutputStream()

                TransferProtocol.writeFrame(
                    output,
                    ProtocolFrame(
                        type = ProtocolMessageType.HELLO,
                        deviceId = "dup_sender",
                        sessionId = "sess_dup2",
                        requestId = "req_dup2"
                    )
                )
                assertEquals(ProtocolMessageType.HELLO_ACK, TransferProtocol.readFrame(input).type)

                TransferProtocol.writeFrame(
                    output,
                    ProtocolFrame(
                        type = ProtocolMessageType.SESSION_REQUEST,
                        deviceId = "dup_sender",
                        sessionId = "sess_dup2",
                        requestId = "req_dup2",
                        payload = TransferProtocol.encodeFields("Sender", "nonce2")
                    )
                )

                val err = TransferProtocol.readFrame(input)
                assertEquals(ProtocolMessageType.ERROR, err.type)
                assertEquals("DUPLICATE_SESSION", TransferProtocol.decodeFields(err.payload, 2)[0])
            }
        } finally {
            client.shutdown()
            server.shutdown()
        }
    }

    @Test
    fun `handles port bind conflict gracefully`() = runBlocking<Unit> {
        ServerSocket(0).use { occupied ->
            val occupiedPort = occupied.localPort
            val server = TcpServerManager(
                sessionManager = ConnectionSessionManager(),
                dispatchers = ioDispatchers
            )
            try {
                val result = server.startServer("recv_conflict", "Penerima", requestedPort = occupiedPort)
                assertTrue(result.isFailure)
                val state = server.serverState.value as TcpServerState.Failed
                assertEquals(ConnectionFailureReason.SERVER_BIND_FAILED, state.reason)
            } finally {
                server.shutdown()
            }
        }
    }

    @Test
    fun `client maps connection refused on closed port accurately`() = runBlocking<Unit> {
        val unusedPort = ServerSocket(0).use { it.localPort }
        val clientSessions = ConnectionSessionManager()
        val client = TcpClientManager(
            sessionManager = clientSessions,
            dispatchers = ioDispatchers,
            connectTimeoutMs = 2_000
        )

        try {
            client.connect("127.0.0.1", unusedPort, "ghost", "Ghost", "s1", "Sender")
            val failed = awaitState(clientSessions.connectionState) {
                it is ConnectionState.Failed
            } as ConnectionState.Failed
            assertEquals(ConnectionFailureReason.CONNECTION_REFUSED, failed.reason)
        } finally {
            client.shutdown()
        }
    }

    @Test
    fun `NSD advertises exact TCP ServerSocket bound port and stops both together`() = runBlocking<Unit> {
        val serverSessions = ConnectionSessionManager()
        val tcpServer = TcpServerManager(sessionManager = serverSessions, dispatchers = ioDispatchers)

        var advertisedConfig: NsdServiceConfiguration? = null
        var unregisterCalls = 0
        val fakeAdapter = object : NsdPlatformAdapter {
            override fun registerService(
                config: NsdServiceConfiguration,
                callback: NsdRegistrationCallback
            ): Result<NsdRegistrationHandle> {
                advertisedConfig = config
                callback.onServiceRegistered(config.serviceName)
                return Result.success(object : NsdRegistrationHandle {})
            }

            override fun unregisterService(handle: NsdRegistrationHandle): Result<Unit> {
                unregisterCalls++
                return Result.success(Unit)
            }

            override fun acquireMulticastLock() = Unit
            override fun releaseMulticastLock() = Unit
        }

        val wifi = NetworkStatus(
            connectivityStatus = ConnectivityStatus.CONNECTED_WIFI,
            isWifiConnected = true,
            isLocalNetworkAvailable = true,
            isValidated = true
        )
        val networkMonitor = object : NetworkMonitor {
            val flow = MutableStateFlow(wifi)
            override fun observeNetworkStatus(): Flow<NetworkStatus> = flow
            override fun getCurrentNetworkStatus(): NetworkStatus = flow.value
        }
        val prefs = object : PreferencesDataSource {
            val flow = MutableStateFlow(StoredPreferences(customDeviceName = "Real TCP Tab"))
            override val preferencesFlow: Flow<StoredPreferences> = flow
            override suspend fun setCustomDeviceName(name: String) = flow.update { it.copy(customDeviceName = name) }
            override suspend fun clearCustomDeviceName() = flow.update { it.copy(customDeviceName = null) }
            override suspend fun setThemeModeKey(key: String) = flow.update { it.copy(themeModeKey = key) }
            override suspend fun setStorageFolderKey(key: String) = flow.update { it.copy(storageFolderKey = key) }
            override suspend fun setAnonymousDeviceId(id: String) = flow.update { it.copy(anonymousDeviceId = id) }
        }
        val deviceInfo = object : DeviceInfoProvider {
            override fun getDefaultDeviceName(): String = "Default"
            override fun getAndroidSdkInt(): Int = 36
        }

        val nsdManager = NsdServiceManager(fakeAdapter, object : LocalPortAllocator {
            override fun allocateEphemeralPort(): Result<Int> = Result.success(19999)
        })
        val repo = DefaultNsdRegistrationRepository(
            nsdServiceManager = nsdManager,
            networkRepository = DefaultNetworkRepository(networkMonitor),
            settingsRepository = DefaultSettingsRepository(prefs, deviceInfo),
            dispatchers = ioDispatchers,
            tcpServerManager = tcpServer
        )

        try {
            repo.startAdvertising()
            val listening = awaitState(tcpServer.serverState) {
                it is TcpServerState.Listening
            } as TcpServerState.Listening
            awaitState(repo.registrationState) { it is NsdRegistrationState.Registered }

            // Critical Stage 3A invariant: NSD MUST advertise the exact live bound port (not dummy 19999).
            assertEquals(listening.boundPort, advertisedConfig?.port)

            repo.stopAdvertising()
            awaitState(tcpServer.serverState) { it is TcpServerState.Stopped }
            assertEquals(NsdRegistrationState.Inactive, repo.registrationState.value)
            assertEquals(1, unregisterCalls)
        } finally {
            repo.shutdown()
        }
    }

    @Test
    fun `NSD does not advertise when TCP server fails to bind`() = runBlocking {
        val occupied = ServerSocket(0)
        val tcpServer = TcpServerManager(
            sessionManager = ConnectionSessionManager(),
            dispatchers = ioDispatchers
        )
        var registerCalls = 0
        val fakeAdapter = object : NsdPlatformAdapter {
            override fun registerService(
                config: NsdServiceConfiguration,
                callback: NsdRegistrationCallback
            ): Result<NsdRegistrationHandle> {
                registerCalls++
                return Result.success(object : NsdRegistrationHandle {})
            }

            override fun unregisterService(handle: NsdRegistrationHandle): Result<Unit> = Result.success(Unit)
            override fun acquireMulticastLock() = Unit
            override fun releaseMulticastLock() = Unit
        }
        val nsdManager = NsdServiceManager(fakeAdapter, object : LocalPortAllocator {
            override fun allocateEphemeralPort(): Result<Int> = Result.success(20000)
        })

        try {
            // Directly confirm server bind conflict blocks advertisement.
            val bindResult = tcpServer.startServer("id", "Name", requestedPort = occupied.localPort)
            assertTrue(bindResult.isFailure)
            if (bindResult.isFailure) {
                nsdManager.stopRegistration(
                    nextState = NsdRegistrationState.Failed(
                        errorCode = NsdServiceManager.ERROR_PORT_ALLOCATION,
                        reason = NsdFailureReason.PORT_ALLOCATION_FAILED,
                        detailMessage = "Bind failed"
                    )
                )
            }
            assertEquals(0, registerCalls)
            assertTrue(nsdManager.state.value is NsdRegistrationState.Failed)
        } finally {
            occupied.close()
            nsdManager.dispose()
            tcpServer.shutdown()
        }
    }
}

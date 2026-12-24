package com.example.core.network.tcp

import com.example.core.common.AppDispatchers
import com.example.core.diagnostics.DiagnosticCategory
import com.example.core.diagnostics.DiagnosticLevel
import com.example.core.diagnostics.ShareLishDiagnostics
import com.example.core.security.CertificateValidator
import com.example.core.security.MutualTlsTransportConfig
import com.example.core.security.PeerTrustStatus
import com.example.core.security.SessionAuthenticator
import com.example.core.security.SessionReplayGuard
import com.example.core.security.TlsErrorCode
import com.example.core.security.TlsSecurityException
import com.example.core.security.TransportSecurityConfig
import com.example.core.security.UnencryptedLocalTransportConfig
import com.example.core.security.VerificationCodeGenerator
import com.example.core.security.VerifiedTlsChannelInfo
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Manages the local ShareLish TCP/TLS ServerSocket on a dynamically bound ephemeral port.
 *
 * Guarantees:
 * - Binds and starts listening BEFORE NSD advertises the port.
 * - When [transportSecurity] is [MutualTlsTransportConfig], enforces mutual TLS 1.2/1.3 with
 *   STRICT certificate verification and ZERO silent plaintext fallback.
 * - Limits simultaneous socket connections and rate-limits repeated attempts.
 * - Guards against session replay via [SessionReplayGuard].
 * - Enforces explicit receiver approval + first-connection/changed-cert SAS verification code.
 * - Binds HMAC-SHA256 authentication strictly to the TLS certificate fingerprints & protocol.
 * - Closes all sockets cleanly on stopServer() / shutdown() with zero leaks.
 */
class TcpServerManager(
    private val sessionManager: ConnectionSessionManager,
    private val authenticator: SessionAuthenticator = SessionAuthenticator(),
    private val dispatchers: AppDispatchers,
    private val transportSecurity: TransportSecurityConfig = UnencryptedLocalTransportConfig(),
    private val maxConcurrentConnections: Int = DEFAULT_MAX_CONCURRENT_CONNECTIONS,
    private val approvalTimeoutMs: Long = DEFAULT_APPROVAL_TIMEOUT_MS,
    private val readTimeoutMs: Long = DEFAULT_READ_TIMEOUT_MS,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val sessionChannelListener: SessionChannelListener? = null,
    private val replayGuard: SessionReplayGuard = SessionReplayGuard(clock = clock)
) {
    private val scopeExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        ShareLishDiagnostics.recordNonFatal(
            category = DiagnosticCategory.TRANSFER,
            component = "TcpServerManager",
            throwable = throwable,
            code = "SRV_COROUTINE_ERR"
        )
    }
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io + scopeExceptionHandler)
    private val lifecycleMutex = Mutex()
    private val activeConnections = AtomicInteger(0)

    private val _serverState = MutableStateFlow<TcpServerState>(TcpServerState.Stopped)
    val serverState: StateFlow<TcpServerState> = _serverState.asStateFlow()

    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null
    private var localDeviceId: String = ""
    private var localDisplayName: String = ""

    private val tlsConfig: MutualTlsTransportConfig?
        get() = transportSecurity as? MutualTlsTransportConfig

    suspend fun startServer(
        deviceId: String,
        displayName: String,
        requestedPort: Int = 0
    ): Result<Int> = lifecycleMutex.withLock {
        val existing = serverSocket
        if (existing != null && !existing.isClosed && _serverState.value is TcpServerState.Listening) {
            localDeviceId = deviceId
            localDisplayName = displayName
            return@withLock Result.success(existing.localPort)
        }

        stopInternalLocked()
        _serverState.value = TcpServerState.Starting
        localDeviceId = deviceId
        localDisplayName = displayName

        val socketResult = withContext(dispatchers.io) {
            runCatching {
                val activeTls = tlsConfig
                val listenBacklog = maxConcurrentConnections.coerceAtLeast(DEFAULT_LISTEN_BACKLOG)
                if (activeTls != null) {
                    // STRICT TLS: never fall back to plain ServerSocket.
                    activeTls.createServerSocket(
                        deviceId = deviceId,
                        requestedPort = requestedPort,
                        backlog = listenBacklog
                    )
                } else {
                    ServerSocket().apply {
                        reuseAddress = true
                        bind(
                            InetSocketAddress(requestedPort),
                            listenBacklog
                        )
                    }
                }
            }
        }

        val boundSocket = socketResult.getOrElse { throwable ->
            ShareLishDiagnostics.record(
                DiagnosticCategory.NETWORK,
                DiagnosticLevel.ERROR,
                "SRV_LISTEN_FAILED",
                "Server TCP lokal gagal dibuka (${throwable.javaClass.simpleName})."
            )
            _serverState.value = TcpServerState.Failed(
                reason = if (tlsConfig != null && throwable is TlsSecurityException) {
                    ConnectionFailureReason.TLS_HANDSHAKE_FAILED
                } else {
                    ConnectionFailureReason.SERVER_BIND_FAILED
                },
                detailMessage = throwable.message ?: "Gagal membuka port lokal."
            )
            return@withLock Result.failure(throwable)
        }

        val boundPort = boundSocket.localPort
        serverSocket = boundSocket
        ShareLishDiagnostics.record(
            DiagnosticCategory.NETWORK,
            DiagnosticLevel.OK,
            "SRV_LISTEN_OK",
            "Server TCP lokal aktif menunggu koneksi (tls=${tlsConfig != null})."
        )
        _serverState.value = TcpServerState.Listening(boundPort = boundPort)

        acceptJob = scope.launch {
            acceptLoop(boundSocket)
        }

        Result.success(boundPort)
    }

    suspend fun stopServer() = lifecycleMutex.withLock {
        stopInternalLocked()
        _serverState.value = TcpServerState.Stopped
    }

    suspend fun shutdown() {
        stopServer()
        scope.cancel()
    }

    private suspend fun stopInternalLocked() {
        acceptJob?.cancel()
        acceptJob = null
        val socket = serverSocket
        serverSocket = null
        if (socket != null) {
            runCatching { socket.close() }
        }
        sessionManager.cancelOrDisconnectCurrent(asCancelled = false)
    }

    private suspend fun acceptLoop(boundSocket: ServerSocket) {
        while (!boundSocket.isClosed) {
            val clientSocket = try {
                boundSocket.accept()
            } catch (_: SocketException) {
                break
            } catch (_: IOException) {
                break
            }

            if (activeConnections.incrementAndGet() > maxConcurrentConnections) {
                activeConnections.decrementAndGet()
                sendErrorAndClose(clientSocket, "SERVER_FULL", "Batas koneksi aktif tercapai.")
                continue
            }

            scope.launch {
                try {
                    handleClientConnection(clientSocket)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    ShareLishDiagnostics.recordNonFatal(
                        category = DiagnosticCategory.TRANSFER,
                        component = "TcpServerManager.client",
                        throwable = e,
                        code = "SRV_CLIENT_ERR"
                    )
                } finally {
                    activeConnections.decrementAndGet()
                    runCatching { clientSocket.close() }
                }
            }
        }
    }

    private suspend fun handleClientConnection(socket: Socket) {
        val activeTls = tlsConfig
        var tlsInfo: VerifiedTlsChannelInfo? = null

        ShareLishDiagnostics.record(
            DiagnosticCategory.NETWORK,
            DiagnosticLevel.INFO,
            "SRV_ACCEPT_OK",
            "Koneksi TCP masuk diterima, memulai verifikasi."
        )

        // Step 0 (Stage 3C): Perform and strictly verify mutual TLS handshake BEFORE reading any frame.
        if (activeTls != null) {
            tlsInfo = try {
                activeTls.verifyServerHandshake(
                    socket = socket,
                    localDeviceId = localDeviceId,
                    handshakeTimeoutMs = readTimeoutMs.toInt()
                )
            } catch (e: TlsSecurityException) {
                ShareLishDiagnostics.record(
                    DiagnosticCategory.TLS,
                    DiagnosticLevel.ERROR,
                    "SRV_TLS_${e.code.name}",
                    "Handshake mutual TLS server gagal (${e.code.name})."
                )
                if (!sessionManager.isSessionBusy()) {
                    val gen = sessionManager.beginSession(
                        peerDeviceId = "",
                        initialState = ConnectionState.SecuringTls("Perangkat tidak dikenal", "")
                    )
                    sessionManager.finishSessionIfCurrent(
                        gen,
                        ConnectionState.Failed(
                            peerName = "Perangkat tidak dikenal",
                            reason = mapTlsErrorCode(e.code),
                            detailMessage = e.message ?: "Verifikasi sertifikat TLS gagal."
                        )
                    )
                }
                return
            } catch (e: IOException) {
                ShareLishDiagnostics.record(
                    DiagnosticCategory.TLS,
                    DiagnosticLevel.WARN,
                    "SRV_TLS_IO_ERROR",
                    "Koneksi TLS masuk terputus sebelum handshake selesai (${e.javaClass.simpleName})."
                )
                return
            }
        }

        val (input, output) = try {
            socket.soTimeout = readTimeoutMs.toInt()
            tuneSocketForTransfer(socket)
            socket.getInputStream() to socket.getOutputStream()
        } catch (e: IOException) {
            ShareLishDiagnostics.recordNonFatal(
                category = DiagnosticCategory.NETWORK,
                component = "TcpServerManager.streams",
                throwable = e,
                code = "SRV_STREAM_OPEN_ERR"
            )
            return
        }

        // Step 1: Receive HELLO
        val helloFrame = try {
            TransferProtocol.readFrame(input)
        } catch (e: ProtocolException) {
            runCatching {
                TransferProtocol.writeFrame(
                    output,
                    ProtocolFrame(
                        type = ProtocolMessageType.ERROR,
                        deviceId = localDeviceId,
                        sessionId = "",
                        requestId = "",
                        payload = TransferProtocol.encodeFields(
                            e.errorCode.name,
                            e.message ?: "Protokol tidak valid."
                        )
                    )
                )
                output.flush()
                // Gracefully half-close and drain up to 1 KiB of unread header bytes so Linux TCP
                // does not send RST before the peer finishes reading the ERROR frame.
                runCatching { socket.shutdownOutput() }
                runCatching {
                    val remaining = input.available().coerceAtMost(1024)
                    if (remaining > 0) input.skip(remaining.toLong())
                }
            }
            return
        } catch (_: IOException) {
            return
        }

        if (helloFrame.type != ProtocolMessageType.HELLO) {
            sendError(output, "INVALID_HANDSHAKE", "Diharapkan pesan HELLO.")
            return
        }

        val serverNonce = authenticator.generateNonce()

        // Send HELLO_ACK (includes serverNonce + local cert fingerprint when TLS is active)
        val helloAckPayload = if (tlsInfo != null) {
            TransferProtocol.encodeFields(
                localDisplayName,
                TransferProtocol.CURRENT_VERSION.toString(),
                serverNonce,
                tlsInfo.localFingerprintSha256
            )
        } else {
            TransferProtocol.encodeFields(
                localDisplayName,
                TransferProtocol.CURRENT_VERSION.toString()
            )
        }

        runCatching {
            TransferProtocol.writeFrame(
                output,
                ProtocolFrame(
                    type = ProtocolMessageType.HELLO_ACK,
                    deviceId = localDeviceId,
                    sessionId = "",
                    requestId = helloFrame.requestId,
                    payload = helloAckPayload
                )
            )
        }.onFailure { return }

        // Step 2: Receive SESSION_REQUEST
        val requestFrame = try {
            TransferProtocol.readFrame(input)
        } catch (_: IOException) {
            return
        }

        if (requestFrame.type != ProtocolMessageType.SESSION_REQUEST) {
            sendError(output, "INVALID_HANDSHAKE", "Diharapkan permintaan sesi.")
            return
        }

        val fields = try {
            TransferProtocol.decodeFields(requestFrame.payload, expectedCount = 2)
        } catch (_: ProtocolException) {
            sendError(output, "MALFORMED_REQUEST", "Format permintaan sesi tidak valid.")
            return
        }

        val senderDisplayName = fields[0].ifBlank { "Perangkat ShareLish" }
        val clientNonce = fields[1]
        val senderDeviceId = requestFrame.deviceId
        val sessionId = requestFrame.sessionId
        val requestId = requestFrame.requestId

        if (senderDeviceId.isBlank() || sessionId.isBlank() || requestId.isBlank() || clientNonce.isBlank()) {
            sendError(output, "MALFORMED_REQUEST", "Identitas sesi tidak lengkap.")
            return
        }

        // Reject replayed session IDs or nonce pairs
        if (!replayGuard.registerAndVerifyFresh(sessionId, clientNonce, serverNonce)) {
            ShareLishDiagnostics.record(
                DiagnosticCategory.AUTH,
                DiagnosticLevel.WARN,
                "SRV_AUTH_FAIL_REPLAY",
                "Permintaan sesi ditolak karena replay/duplikat nonce."
            )
            sendError(output, "SESSION_REPLAY", "Permintaan sesi terdeteksi sebagai duplikat/replay.")
            return
        }

        // Check duplicate / busy session
        if (sessionManager.hasActiveSessionForPeer(senderDeviceId)) {
            sendError(output, "DUPLICATE_SESSION", "Sesi aktif dengan perangkat ini sudah ada.")
            return
        }
        if (sessionManager.isSessionBusy()) {
            sendError(output, "SERVER_BUSY", "Perangkat penerima sedang menangani sesi lain.")
            return
        }

        // Rate limit repeated connection attempts
        if (sessionManager.isRateLimited(senderDeviceId)) {
            sendError(output, "RATE_LIMITED", "Terlalu banyak permintaan koneksi. Coba sebentar lagi.")
            return
        }

        // Evaluate certificate trust pinning when mutual TLS is enabled
        val trustSnapshotVersion = activeTls?.trustedPeerStore?.getTrustSnapshotVersion(senderDeviceId)
        val existingTrustRecord = activeTls?.trustedPeerStore?.getRecord(senderDeviceId)
        val trustStatus = if (activeTls != null && tlsInfo != null) {
            activeTls.trustedPeerStore.checkTrust(senderDeviceId, tlsInfo.peerFingerprintSha256).also { status ->
                ShareLishDiagnostics.record(
                    DiagnosticCategory.TRUST,
                    if (status == PeerTrustStatus.FINGERPRINT_CHANGED) DiagnosticLevel.WARN else DiagnosticLevel.INFO,
                    "SRV_PIN_STATUS_${status.name}",
                    "Status certificate pinning server: ${status.name}."
                )
            }
        } else {
            null
        }
        val requiresCodeVerification = trustStatus != null && trustStatus != PeerTrustStatus.TRUSTED
        val isFingerprintChanged = trustStatus == PeerTrustStatus.FINGERPRINT_CHANGED
        val previousCertShort = if (isFingerprintChanged) existingTrustRecord?.shortFingerprint else null
        if (activeTls != null && tlsInfo != null && isFingerprintChanged) {
            activeTls.trustedPeerStore.markFingerprintChanged(
                peerDeviceId = senderDeviceId,
                newFingerprintSha256 = tlsInfo.peerFingerprintSha256,
                observedAtMillis = clock()
            )
        }
        val verificationCode = if (tlsInfo != null && requiresCodeVerification) {
            VerificationCodeGenerator.deriveSixDigitCode(
                senderDeviceId = senderDeviceId,
                receiverDeviceId = localDeviceId,
                senderCertFingerprintSha256 = tlsInfo.peerFingerprintSha256,
                receiverCertFingerprintSha256 = tlsInfo.localFingerprintSha256,
                tlsProtocol = tlsInfo.protocol,
                tlsCipherSuite = tlsInfo.cipherSuite,
                clientNonce = clientNonce,
                serverNonce = serverNonce
            )
        } else {
            null
        }
        val peerCertShort = tlsInfo?.let {
            CertificateValidator.formatShortFingerprint(it.peerFingerprintSha256)
        }

        val generation = sessionManager.beginSession(
            peerDeviceId = senderDeviceId,
            initialState = ConnectionState.Connecting(
                peerName = senderDisplayName,
                peerDeviceId = senderDeviceId
            )
        )
        if (!sessionManager.attachSocket(generation, socket)) {
            return
        }

        val now = clock()
        val request = IncomingConnectionRequest(
            requestId = requestId,
            sessionId = sessionId,
            senderDeviceId = senderDeviceId,
            senderDisplayName = senderDisplayName,
            protocolVersion = requestFrame.protocolVersion,
            requestedAtMillis = now,
            expiresAtMillis = now + approvalTimeoutMs,
            verificationCode = verificationCode,
            peerCertFingerprintShort = peerCertShort,
            isTlsVerified = tlsInfo != null,
            isFingerprintChanged = isFingerprintChanged,
            requiresCodeVerification = requiresCodeVerification,
            tlsProtocol = tlsInfo?.protocol,
            previousCertFingerprintShort = previousCertShort
        )

        val approvalDeferred = sessionManager.registerIncomingApproval(generation, request) ?: return

        // Step 3: Wait for explicit receiver consent / SAS code match confirmation with strict timeout
        val approved = withTimeoutOrNull(approvalTimeoutMs) {
            approvalDeferred.await()
        }

        if (approved != true) {
            val reason = if (approved == null) {
                "Permintaan koneksi melewati batas waktu."
            } else if (requiresCodeVerification) {
                "Verifikasi kode keamanan ditolak penerima."
            } else {
                "Permintaan koneksi ditolak penerima."
            }
            runCatching {
                TransferProtocol.writeFrame(
                    output,
                    ProtocolFrame(
                        type = ProtocolMessageType.SESSION_REJECT,
                        deviceId = localDeviceId,
                        sessionId = sessionId,
                        requestId = requestId,
                        payload = TransferProtocol.encodeFields(reason)
                    )
                )
            }
            sessionManager.finishSessionIfCurrent(
                generation,
                if (approved == null) {
                    ConnectionState.Failed(
                        peerName = senderDisplayName,
                        reason = ConnectionFailureReason.TIMEOUT,
                        detailMessage = reason
                    )
                } else {
                    ConnectionState.Rejected(
                        peerName = senderDisplayName,
                        reason = reason
                    )
                }
            )
            return
        }

        // Step 4: Generate unique per-session cryptographic token
        val sessionToken = authenticator.generateSessionToken()

        runCatching {
            TransferProtocol.writeFrame(
                output,
                ProtocolFrame(
                    type = ProtocolMessageType.SESSION_APPROVE,
                    deviceId = localDeviceId,
                    sessionId = sessionId,
                    requestId = requestId,
                    payload = TransferProtocol.encodeFields(sessionToken, serverNonce)
                )
            )
        }.onFailure {
            sessionManager.finishSessionIfCurrent(
                generation,
                ConnectionState.Disconnected(senderDisplayName, "Koneksi terputus saat mengirim persetujuan.")
            )
            return
        }

        // Step 4B (Stage 3C): If first-time or changed-cert peer, wait for sender SAS confirmation BEFORE auth/trust save.
        if (requiresCodeVerification) {
            val timeoutSet = runCatching { socket.soTimeout = approvalTimeoutMs.toInt() }.isSuccess
            if (!timeoutSet) {
                sessionManager.finishSessionIfCurrent(
                    generation,
                    ConnectionState.Disconnected(senderDisplayName, "Koneksi terputus saat verifikasi kode.")
                )
                return
            }
            val codeFrame = try {
                TransferProtocol.readFrame(input)
            } catch (_: IOException) {
                sessionManager.finishSessionIfCurrent(
                    generation,
                    ConnectionState.Disconnected(senderDisplayName, "Koneksi terputus saat verifikasi kode.")
                )
                return
            }

            if (codeFrame.sessionId != sessionId ||
                codeFrame.requestId != requestId ||
                codeFrame.deviceId != senderDeviceId
            ) {
                sendAuthFail(output, sessionId, requestId, "Identitas verifikasi kode tidak cocok.")
                sessionManager.finishSessionIfCurrent(
                    generation,
                    ConnectionState.Failed(
                        peerName = senderDisplayName,
                        reason = ConnectionFailureReason.VERIFICATION_REJECTED,
                        detailMessage = "Verifikasi kode sesi tidak valid."
                    )
                )
                return
            }

            when (codeFrame.type) {
                ProtocolMessageType.CODE_VERIFY_CONFIRM -> Unit
                ProtocolMessageType.CODE_VERIFY_REJECT -> {
                    sessionManager.finishSessionIfCurrent(
                        generation,
                        ConnectionState.Rejected(
                            peerName = senderDisplayName,
                            reason = "Kode verifikasi tidak cocok menurut pengirim."
                        )
                    )
                    return
                }
                else -> {
                    sendAuthFail(output, sessionId, requestId, "Diharapkan konfirmasi kode verifikasi.")
                    sessionManager.finishSessionIfCurrent(
                        generation,
                        ConnectionState.Failed(
                            peerName = senderDisplayName,
                            reason = ConnectionFailureReason.VERIFICATION_REJECTED,
                            detailMessage = "Verifikasi kode perangkat tidak selesai."
                        )
                    )
                    return
                }
            }
            if (runCatching { socket.soTimeout = readTimeoutMs.toInt() }.isFailure) {
                sessionManager.finishSessionIfCurrent(
                    generation,
                    ConnectionState.Disconnected(senderDisplayName, "Koneksi terputus setelah verifikasi kode.")
                )
                return
            }
        }

        // Step 5: Verify HMAC-SHA256 challenge-response proof (TLS-bound when TLS is active)
        val authFrame = try {
            TransferProtocol.readFrame(input)
        } catch (_: IOException) {
            sessionManager.finishSessionIfCurrent(
                generation,
                ConnectionState.Disconnected(senderDisplayName, "Koneksi terputus saat autentikasi.")
            )
            return
        }

        if (authFrame.type != ProtocolMessageType.AUTH_CONFIRM ||
            authFrame.sessionId != sessionId ||
            authFrame.requestId != requestId ||
            authFrame.deviceId != senderDeviceId
        ) {
            ShareLishDiagnostics.record(
                DiagnosticCategory.AUTH,
                DiagnosticLevel.ERROR,
                "SRV_AUTH_FAIL_FRAME",
                "Autentikasi sesi server gagal: frame AUTH_CONFIRM tidak sesuai."
            )
            sendAuthFail(output, sessionId, requestId, "Autentikasi sesi tidak valid.")
            sessionManager.finishSessionIfCurrent(
                generation,
                ConnectionState.Failed(
                    peerName = senderDisplayName,
                    reason = ConnectionFailureReason.AUTH_FAILED,
                    detailMessage = "Autentikasi sesi gagal."
                )
            )
            return
        }

        val providedProof = try {
            TransferProtocol.decodeFields(authFrame.payload, expectedCount = 1)[0]
        } catch (_: ProtocolException) {
            ""
        }

        val verified = if (tlsInfo != null) {
            authenticator.verifyTlsBoundAuthProof(
                expectedToken = sessionToken,
                sessionId = sessionId,
                requestId = requestId,
                clientNonce = clientNonce,
                serverNonce = serverNonce,
                senderCertFingerprintSha256 = tlsInfo.peerFingerprintSha256,
                receiverCertFingerprintSha256 = tlsInfo.localFingerprintSha256,
                tlsProtocol = tlsInfo.protocol,
                providedProof = providedProof
            )
        } else {
            authenticator.verifyAuthProof(
                expectedToken = sessionToken,
                sessionId = sessionId,
                clientNonce = clientNonce,
                serverNonce = serverNonce,
                providedProof = providedProof
            )
        }

        if (!verified) {
            ShareLishDiagnostics.record(
                DiagnosticCategory.AUTH,
                DiagnosticLevel.ERROR,
                "SRV_AUTH_FAIL_PROOF",
                "Autentikasi sesi server gagal: bukti HMAC-SHA256 tidak cocok."
            )
            sendAuthFail(output, sessionId, requestId, "Token autentikasi sesi tidak cocok.")
            sessionManager.finishSessionIfCurrent(
                generation,
                ConnectionState.Failed(
                    peerName = senderDisplayName,
                    reason = ConnectionFailureReason.AUTH_FAILED,
                    detailMessage = "Verifikasi token sesi gagal."
                )
            )
            return
        }

        // Guard against race condition: if the peer was revoked or cleared while this handshake
        // was waiting for approval/SAS/HMAC, reject cleanly before sending AUTH_OK or persisting trust.
        if (activeTls != null && tlsInfo != null && trustSnapshotVersion != null) {
            if (requiresCodeVerification) {
                val committed = activeTls.trustedPeerStore.commitVerifiedPeer(
                    peerDeviceId = senderDeviceId,
                    displayName = senderDisplayName,
                    fingerprintSha256 = tlsInfo.peerFingerprintSha256,
                    expectedVersion = trustSnapshotVersion,
                    verifiedAtMillis = clock()
                )
                if (!committed) {
                    sendAuthFail(output, sessionId, requestId, "Kepercayaan perangkat dicabut saat verifikasi.")
                    sessionManager.finishSessionIfCurrent(
                        generation,
                        ConnectionState.Failed(
                            peerName = senderDisplayName,
                            reason = ConnectionFailureReason.UNTRUSTED_PEER,
                            detailMessage = "Kepercayaan perangkat dicabut saat verifikasi berlangsung."
                        )
                    )
                    return
                }
            } else {
                val currentVersion = activeTls.trustedPeerStore.getTrustSnapshotVersion(senderDeviceId)
                val currentTrust = activeTls.trustedPeerStore.checkTrust(senderDeviceId, tlsInfo.peerFingerprintSha256)
                if (currentVersion != trustSnapshotVersion || currentTrust != PeerTrustStatus.TRUSTED) {
                    val failureReason = if (currentTrust == PeerTrustStatus.FINGERPRINT_CHANGED) {
                        ConnectionFailureReason.FINGERPRINT_CHANGED
                    } else {
                        ConnectionFailureReason.UNTRUSTED_PEER
                    }
                    sendAuthFail(output, sessionId, requestId, "Status kepercayaan perangkat berubah.")
                    sessionManager.finishSessionIfCurrent(
                        generation,
                        ConnectionState.Failed(
                            peerName = senderDisplayName,
                            reason = failureReason,
                            detailMessage = "Kepercayaan perangkat berubah atau dicabut saat autentikasi."
                        )
                    )
                    return
                }
                activeTls.trustedPeerStore.updateLastConnected(
                    peerDeviceId = senderDeviceId,
                    displayName = senderDisplayName,
                    timestampMillis = clock()
                )
            }
        }

        runCatching {
            TransferProtocol.writeFrame(
                output,
                ProtocolFrame(
                    type = ProtocolMessageType.AUTH_OK,
                    deviceId = localDeviceId,
                    sessionId = sessionId,
                    requestId = requestId
                )
            )
        }.onFailure {
            sessionManager.finishSessionIfCurrent(
                generation,
                ConnectionState.Disconnected(senderDisplayName, "Koneksi terputus.")
            )
            return
        }

        val activeSession = ActiveConnectionSession(
            sessionId = sessionId,
            requestId = requestId,
            peerDeviceId = senderDeviceId,
            peerDisplayName = senderDisplayName,
            role = SessionRole.RECEIVER,
            protocolVersion = TransferProtocol.CURRENT_VERSION,
            sessionTokenFingerprint = authenticator.tokenFingerprint(sessionToken),
            connectedAtMillis = clock(),
            isTlsEncrypted = tlsInfo != null,
            tlsProtocol = tlsInfo?.protocol,
            tlsCipherSuite = tlsInfo?.cipherSuite,
            peerCertFingerprintShort = peerCertShort,
            peerTrustVerified = tlsInfo != null
        )
        ShareLishDiagnostics.record(
            DiagnosticCategory.AUTH,
            DiagnosticLevel.OK,
            "SRV_CONNECTED",
            "Sesi penerima aktif (tls=${tlsInfo?.protocol ?: "none"})."
        )
        sessionManager.updateStateIfCurrent(generation, ConnectionState.Connected(activeSession))

        // Step 6: Hand off authenticated (and TLS-encrypted) socket to Stage 3B transfer engine if attached
        if (sessionChannelListener != null) {
            if (runCatching { socket.soTimeout = 0 }.isFailure) {
                sessionManager.finishSessionIfCurrent(
                    generation,
                    ConnectionState.Disconnected(senderDisplayName, "Koneksi terputus sebelum sesi transfer dimulai.")
                )
                return
            }
            ShareLishDiagnostics.record(
                DiagnosticCategory.TRANSFER,
                DiagnosticLevel.INFO,
                "SRV_HANDOFF_START",
                "Menyerahkan sesi terautentikasi ke mesin transfer penerima."
            )
            if (tlsInfo != null) {
                sessionChannelListener.onSessionSecurityEstablished(
                    SessionSecurityBinding(
                        sessionId = sessionId,
                        localCertFingerprintSha256 = tlsInfo.localFingerprintSha256,
                        peerCertFingerprintSha256 = tlsInfo.peerFingerprintSha256,
                        ephemeralSessionToken = sessionToken
                    )
                )
            }
            try {
                sessionChannelListener.onSessionEstablished(
                    socket = socket,
                    session = activeSession,
                    localDeviceId = localDeviceId,
                    generation = generation
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ShareLishDiagnostics.recordNonFatal(
                    category = DiagnosticCategory.TRANSFER,
                    component = "TcpServerManager.handoff",
                    throwable = e,
                    code = "SRV_HANDOFF_ERR"
                )
            } finally {
                ShareLishDiagnostics.record(
                    DiagnosticCategory.TRANSFER,
                    DiagnosticLevel.INFO,
                    "SRV_HANDOFF_END",
                    "Sesi transfer penerima ditutup."
                )
                sessionChannelListener.onSessionSecurityClosed(sessionId)
                sessionManager.finishSessionIfCurrent(
                    generation,
                    ConnectionState.Disconnected(senderDisplayName, "Sesi dengan pengirim berakhir.")
                )
            }
            return
        }

        // Fallback keep-alive loop (Stage 3A tests without transfer engine)
        runSessionKeepAlive(socket, input, output, generation, senderDisplayName, sessionId, requestId)
    }

    private suspend fun runSessionKeepAlive(
        socket: Socket,
        input: java.io.InputStream,
        output: java.io.OutputStream,
        generation: Long,
        peerName: String,
        sessionId: String,
        requestId: String
    ) {
        if (runCatching { socket.soTimeout = 0 }.isFailure) {
            sessionManager.finishSessionIfCurrent(
                generation,
                ConnectionState.Disconnected(peerName, "Perangkat pengirim terputus.")
            )
            return
        }
        while (!socket.isClosed) {
            val frame = try {
                TransferProtocol.readFrame(input)
            } catch (_: IOException) {
                sessionManager.finishSessionIfCurrent(
                    generation,
                    ConnectionState.Disconnected(peerName, "Perangkat pengirim terputus.")
                )
                return
            }

            when (frame.type) {
                ProtocolMessageType.HEARTBEAT_PING -> {
                    runCatching {
                        TransferProtocol.writeFrame(
                            output,
                            ProtocolFrame(
                                type = ProtocolMessageType.HEARTBEAT_PONG,
                                deviceId = localDeviceId,
                                sessionId = sessionId,
                                requestId = requestId
                            )
                        )
                    }.onFailure {
                        sessionManager.finishSessionIfCurrent(
                            generation,
                            ConnectionState.Disconnected(peerName, "Koneksi terputus.")
                        )
                        return
                    }
                }

                ProtocolMessageType.DISCONNECT -> {
                    sessionManager.finishSessionIfCurrent(
                        generation,
                        ConnectionState.Disconnected(peerName, "Perangkat pengirim menutup sesi.")
                    )
                    return
                }

                else -> Unit
            }
        }
    }

    private fun mapTlsErrorCode(code: TlsErrorCode): ConnectionFailureReason = when (code) {
        TlsErrorCode.CERTIFICATE_INVALID -> ConnectionFailureReason.CERTIFICATE_INVALID
        TlsErrorCode.CERTIFICATE_EXPIRED -> ConnectionFailureReason.CERTIFICATE_EXPIRED
        TlsErrorCode.UNTRUSTED_PEER -> ConnectionFailureReason.UNTRUSTED_PEER
        TlsErrorCode.FINGERPRINT_CHANGED -> ConnectionFailureReason.FINGERPRINT_CHANGED
        TlsErrorCode.HANDSHAKE_FAILED,
        TlsErrorCode.PROTOCOL_UNSUPPORTED -> ConnectionFailureReason.TLS_HANDSHAKE_FAILED
    }

    private fun sendError(output: java.io.OutputStream, code: String, message: String) {
        runCatching {
            TransferProtocol.writeFrame(
                output,
                ProtocolFrame(
                    type = ProtocolMessageType.ERROR,
                    deviceId = localDeviceId,
                    sessionId = "",
                    requestId = "",
                    payload = TransferProtocol.encodeFields(code, message)
                )
            )
        }
    }

    private fun sendAuthFail(
        output: java.io.OutputStream,
        sessionId: String,
        requestId: String,
        message: String
    ) {
        runCatching {
            TransferProtocol.writeFrame(
                output,
                ProtocolFrame(
                    type = ProtocolMessageType.AUTH_FAIL,
                    deviceId = localDeviceId,
                    sessionId = sessionId,
                    requestId = requestId,
                    payload = TransferProtocol.encodeFields(message)
                )
            )
        }
    }

    private fun sendErrorAndClose(socket: Socket, code: String, message: String) {
        runCatching {
            sendError(socket.getOutputStream(), code, message)
        }
        runCatching { socket.close() }
    }

    private fun tuneSocketForTransfer(socket: Socket) {
        runCatching { socket.tcpNoDelay = true }
        runCatching { socket.keepAlive = true }
        runCatching { socket.sendBufferSize = SOCKET_BUFFER_SIZE_BYTES }
        runCatching { socket.receiveBufferSize = SOCKET_BUFFER_SIZE_BYTES }
    }

    companion object {
        const val DEFAULT_MAX_CONCURRENT_CONNECTIONS = 2
        const val DEFAULT_LISTEN_BACKLOG = 8
        const val DEFAULT_APPROVAL_TIMEOUT_MS = 30_000L
        const val DEFAULT_READ_TIMEOUT_MS = 15_000L
        const val SOCKET_BUFFER_SIZE_BYTES = 256 * 1024
    }
}

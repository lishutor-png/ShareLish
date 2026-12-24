package com.example.core.network.tcp

import com.example.core.common.AppDispatchers
import com.example.core.diagnostics.DiagnosticCategory
import com.example.core.diagnostics.DiagnosticLevel
import com.example.core.diagnostics.ShareLishDiagnostics
import com.example.core.security.CertificateValidator
import com.example.core.security.MutualTlsTransportConfig
import com.example.core.security.PeerTrustStatus
import com.example.core.security.SessionAuthenticator
import com.example.core.security.TlsErrorCode
import com.example.core.security.TlsSecurityException
import com.example.core.security.TransportSecurityConfig
import com.example.core.security.UnencryptedLocalTransportConfig
import com.example.core.security.VerificationCodeGenerator
import com.example.core.security.VerifiedTlsChannelInfo
import java.io.IOException
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Manages outbound TCP/TLS connection sessions from Sender to Receiver on local Wi-Fi.
 *
 * When [transportSecurity] is [MutualTlsTransportConfig]:
 * - Upgrades immediately to mutual TLS 1.2/1.3 BEFORE sending any ShareLish frame.
 * - Verifies peer certificate validity, key strength, signature, and identity CN.
 * - Enforces SAS 6-digit verification code check on first connection or changed fingerprint.
 * - Binds HMAC-SHA256 auth proof to session ID, request ID, dual nonces, cert fingerprints & TLS protocol.
 * - NEVER silently falls back to plaintext TCP on TLS failure.
 * - Never blocks the main thread and never persists peer IP addresses.
 */
class TcpClientManager(
    private val sessionManager: ConnectionSessionManager,
    private val authenticator: SessionAuthenticator = SessionAuthenticator(),
    private val dispatchers: AppDispatchers,
    private val transportSecurity: TransportSecurityConfig = UnencryptedLocalTransportConfig(),
    private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS,
    private val approvalWaitTimeoutMs: Int = DEFAULT_APPROVAL_WAIT_TIMEOUT_MS,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val sessionChannelListener: SessionChannelListener? = null
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private var activeJob: Job? = null

    private val tlsConfig: MutualTlsTransportConfig?
        get() = transportSecurity as? MutualTlsTransportConfig

    suspend fun connect(
        hostAddress: String,
        port: Int,
        peerDeviceId: String,
        peerDisplayName: String,
        localDeviceId: String,
        localDisplayName: String
    ) {
        if (sessionManager.hasActiveSessionForPeer(peerDeviceId)) {
            return
        }

        activeJob?.cancel()
        val generation = sessionManager.beginSession(
            peerDeviceId = peerDeviceId,
            initialState = ConnectionState.Connecting(
                peerName = peerDisplayName,
                peerDeviceId = peerDeviceId
            )
        )

        activeJob = scope.launch {
            runClientHandshake(
                generation = generation,
                hostAddress = hostAddress,
                port = port,
                peerDeviceId = peerDeviceId,
                peerDisplayName = peerDisplayName,
                localDeviceId = localDeviceId,
                localDisplayName = localDisplayName
            )
        }
    }

    suspend fun disconnectCurrent(
        sendByeFrame: Boolean = true,
        asCancelled: Boolean = !sendByeFrame,
        disconnectReason: String = "Koneksi diakhiri."
    ) {
        activeJob?.cancel()
        activeJob = null
        sessionManager.cancelOrDisconnectCurrent(
            asCancelled = asCancelled,
            disconnectReason = disconnectReason
        )
    }

    suspend fun shutdown() {
        activeJob?.cancel()
        activeJob = null
        sessionManager.dispose()
        scope.cancel()
    }

    private suspend fun runClientHandshake(
        generation: Long,
        hostAddress: String,
        port: Int,
        peerDeviceId: String,
        peerDisplayName: String,
        localDeviceId: String,
        localDisplayName: String
    ) {
        var activeSocket: Socket? = null
        try {
            val rawSocket = Socket()
            activeSocket = rawSocket
            ShareLishDiagnostics.record(
                DiagnosticCategory.NETWORK,
                DiagnosticLevel.INFO,
                "TCP_CONNECT_START",
                "Memulai koneksi TCP ke perangkat penerima."
            )
            withContext(dispatchers.io) {
                rawSocket.connect(InetSocketAddress(hostAddress, port), connectTimeoutMs)
            }
            ShareLishDiagnostics.record(
                DiagnosticCategory.NETWORK,
                DiagnosticLevel.OK,
                "TCP_CONNECT_OK",
                "Koneksi TCP berhasil terhubung."
            )

            val activeTls = tlsConfig
            var tlsInfo: VerifiedTlsChannelInfo? = null
            val socket: Socket = if (activeTls != null) {
                sessionManager.updateStateIfCurrent(
                    generation,
                    ConnectionState.SecuringTls(peerDisplayName, peerDeviceId)
                )
                // STRICT TLS: wrap and complete handshake before sending any frame. No plaintext fallback.
                val (sslSocket, verifiedInfo) = withContext(dispatchers.io) {
                    activeTls.wrapAndHandshakeClient(
                        rawSocket = rawSocket,
                        hostAddress = hostAddress,
                        port = port,
                        localDeviceId = localDeviceId,
                        expectedPeerDeviceId = peerDeviceId,
                        handshakeTimeoutMs = readTimeoutMs
                    )
                }
                activeSocket = sslSocket
                tlsInfo = verifiedInfo
                ShareLishDiagnostics.record(
                    DiagnosticCategory.TLS,
                    DiagnosticLevel.OK,
                    "CLI_TLS_OK",
                    "Handshake mutual TLS klien selesai (${verifiedInfo.protocol})."
                )
                sslSocket
            } else {
                rawSocket
            }

            socket.soTimeout = readTimeoutMs
            tuneSocketForTransfer(rawSocket)
            if (socket !== rawSocket) {
                tuneSocketForTransfer(socket)
            }
            if (!sessionManager.attachSocket(generation, socket)) {
                return
            }

            val input = socket.getInputStream()
            val output = socket.getOutputStream()
            val sessionId = UUID.randomUUID().toString().replace("-", "").take(16)
            val requestId = UUID.randomUUID().toString().replace("-", "").take(12)
            val clientNonce = authenticator.generateNonce()

            // Step 1: Send HELLO
            TransferProtocol.writeFrame(
                output,
                ProtocolFrame(
                    type = ProtocolMessageType.HELLO,
                    deviceId = localDeviceId,
                    sessionId = sessionId,
                    requestId = requestId
                )
            )

            val helloAck = TransferProtocol.readFrame(input)
            if (helloAck.type == ProtocolMessageType.ERROR) {
                val (code, msg) = parseError(helloAck.payload)
                sessionManager.finishSessionIfCurrent(
                    generation,
                    ConnectionState.Failed(
                        peerName = peerDisplayName,
                        reason = mapServerErrorCode(code),
                        detailMessage = msg
                    )
                )
                return
            }
            if (helloAck.type != ProtocolMessageType.HELLO_ACK) {
                sessionManager.finishSessionIfCurrent(
                    generation,
                    ConnectionState.Failed(
                        peerName = peerDisplayName,
                        reason = ConnectionFailureReason.PROTOCOL_INCOMPATIBLE,
                        detailMessage = "Respons handshake tidak sesuai."
                    )
                )
                return
            }

            var serverNonceFromAck: String? = null
            if (tlsInfo != null) {
                val ackFields = TransferProtocol.decodeFields(helloAck.payload, expectedCount = 4)
                serverNonceFromAck = ackFields[2]
                val claimedServerFp = ackFields[3]
                if (!CertificateValidator.fingerprintsEqual(tlsInfo.peerFingerprintSha256, claimedServerFp)) {
                    ShareLishDiagnostics.record(
                        DiagnosticCategory.TLS,
                        DiagnosticLevel.ERROR,
                        "CLI_CERT_FP_MISMATCH",
                        "Fingerprint sertifikat server pada HELLO_ACK tidak cocok dengan sesi TLS."
                    )
                    sessionManager.finishSessionIfCurrent(
                        generation,
                        ConnectionState.Failed(
                            peerName = peerDisplayName,
                            reason = ConnectionFailureReason.CERTIFICATE_INVALID,
                            detailMessage = "Identitas sertifikat server tidak cocok dengan sesi TLS."
                        )
                    )
                    return
                }
            }

            // Step 2: Send SESSION_REQUEST
            TransferProtocol.writeFrame(
                output,
                ProtocolFrame(
                    type = ProtocolMessageType.SESSION_REQUEST,
                    deviceId = localDeviceId,
                    sessionId = sessionId,
                    requestId = requestId,
                    payload = TransferProtocol.encodeFields(localDisplayName, clientNonce)
                )
            )

            // Check trust pinning status before waiting for receiver decision
            val trustSnapshotVersion = activeTls?.trustedPeerStore?.getTrustSnapshotVersion(peerDeviceId)
            val existingTrustRecord = activeTls?.trustedPeerStore?.getRecord(peerDeviceId)
            val trustStatus = if (activeTls != null && tlsInfo != null) {
                activeTls.trustedPeerStore.checkTrust(peerDeviceId, tlsInfo.peerFingerprintSha256).also { status ->
                    ShareLishDiagnostics.record(
                        DiagnosticCategory.TRUST,
                        if (status == PeerTrustStatus.FINGERPRINT_CHANGED) DiagnosticLevel.WARN else DiagnosticLevel.INFO,
                        "CLI_PIN_STATUS_${status.name}",
                        "Status certificate pinning klien: ${status.name}."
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
                    peerDeviceId = peerDeviceId,
                    newFingerprintSha256 = tlsInfo.peerFingerprintSha256,
                    observedAtMillis = clock()
                )
            }
            val peerCertShort = tlsInfo?.let {
                CertificateValidator.formatShortFingerprint(it.peerFingerprintSha256)
            }
            val verificationCode = if (tlsInfo != null && requiresCodeVerification && serverNonceFromAck != null) {
                VerificationCodeGenerator.deriveSixDigitCode(
                    senderDeviceId = localDeviceId,
                    receiverDeviceId = peerDeviceId,
                    senderCertFingerprintSha256 = tlsInfo.localFingerprintSha256,
                    receiverCertFingerprintSha256 = tlsInfo.peerFingerprintSha256,
                    tlsProtocol = tlsInfo.protocol,
                    tlsCipherSuite = tlsInfo.cipherSuite,
                    clientNonce = clientNonce,
                    serverNonce = serverNonceFromAck
                )
            } else {
                null
            }

            sessionManager.updateStateIfCurrent(
                generation,
                ConnectionState.AwaitingApproval(
                    peerName = peerDisplayName,
                    peerDeviceId = peerDeviceId,
                    sessionId = sessionId,
                    isIncoming = false,
                    isTlsVerified = tlsInfo != null,
                    tlsProtocol = tlsInfo?.protocol,
                    peerCertFingerprintShort = peerCertShort
                )
            )

            // Wait for receiver explicit approval
            socket.soTimeout = approvalWaitTimeoutMs
            val decisionFrame = TransferProtocol.readFrame(input)

            when (decisionFrame.type) {
                ProtocolMessageType.SESSION_REJECT -> {
                    val reason = runCatching {
                        TransferProtocol.decodeFields(decisionFrame.payload, 1)[0]
                    }.getOrDefault("Permintaan koneksi ditolak penerima.")
                    sessionManager.finishSessionIfCurrent(
                        generation,
                        ConnectionState.Rejected(peerDisplayName, reason)
                    )
                    return
                }

                ProtocolMessageType.ERROR -> {
                    val (code, msg) = parseError(decisionFrame.payload)
                    sessionManager.finishSessionIfCurrent(
                        generation,
                        ConnectionState.Failed(
                            peerName = peerDisplayName,
                            reason = mapServerErrorCode(code),
                            detailMessage = msg
                        )
                    )
                    return
                }

                ProtocolMessageType.SESSION_APPROVE -> {
                    if (decisionFrame.sessionId != sessionId || decisionFrame.deviceId != peerDeviceId) {
                        sessionManager.finishSessionIfCurrent(
                            generation,
                            ConnectionState.Failed(
                                peerName = peerDisplayName,
                                reason = ConnectionFailureReason.AUTH_FAILED,
                                detailMessage = "Respons persetujuan tidak cocok dengan sesi atau perangkat tujuan."
                            )
                        )
                        return
                    }
                }

                else -> {
                    sessionManager.finishSessionIfCurrent(
                        generation,
                        ConnectionState.Failed(
                            peerName = peerDisplayName,
                            reason = ConnectionFailureReason.PROTOCOL_INCOMPATIBLE,
                            detailMessage = "Respons persetujuan tidak valid."
                        )
                    )
                    return
                }
            }

            val approveFields = TransferProtocol.decodeFields(decisionFrame.payload, expectedCount = 2)
            val sessionToken = approveFields[0]
            val serverNonce = approveFields[1]

            // Ensure server did not swap nonce between HELLO_ACK and SESSION_APPROVE
            if (serverNonceFromAck != null && !MessageDigest.isEqual(
                    serverNonceFromAck.toByteArray(StandardCharsets.UTF_8),
                    serverNonce.toByteArray(StandardCharsets.UTF_8)
                )
            ) {
                sessionManager.finishSessionIfCurrent(
                    generation,
                    ConnectionState.Failed(
                        peerName = peerDisplayName,
                        reason = ConnectionFailureReason.AUTH_FAILED,
                        detailMessage = "Nonce sesi tidak konsisten."
                    )
                )
                return
            }

            // Step 2B (Stage 3C): Explicit Sender confirmation of 6-digit SAS code on first connection / changed cert
            if (requiresCodeVerification && verificationCode != null && peerCertShort != null && tlsInfo != null) {
                val deferred = sessionManager.registerOutgoingCodeVerification(
                    generation = generation,
                    sessionId = sessionId,
                    peerName = peerDisplayName,
                    peerDeviceId = peerDeviceId,
                    verificationCode = verificationCode,
                    peerCertFingerprintShort = peerCertShort,
                    isFingerprintChanged = isFingerprintChanged,
                    tlsProtocol = tlsInfo.protocol,
                    previousCertFingerprintShort = previousCertShort
                ) ?: return

                val codeConfirmed = withTimeoutOrNull(approvalWaitTimeoutMs.toLong()) {
                    deferred.await()
                }
                if (codeConfirmed != true) {
                    runCatching {
                        TransferProtocol.writeFrame(
                            output,
                            ProtocolFrame(
                                type = ProtocolMessageType.CODE_VERIFY_REJECT,
                                deviceId = localDeviceId,
                                sessionId = sessionId,
                                requestId = requestId
                            )
                        )
                    }
                    sessionManager.finishSessionIfCurrent(
                        generation,
                        if (codeConfirmed == null) {
                            ConnectionState.Failed(
                                peerName = peerDisplayName,
                                reason = ConnectionFailureReason.TIMEOUT,
                                detailMessage = "Waktu verifikasi kode habis."
                            )
                        } else {
                            ConnectionState.Rejected(
                                peerName = peerDisplayName,
                                reason = "Kode verifikasi tidak cocok."
                            )
                        }
                    )
                    return
                }

                TransferProtocol.writeFrame(
                    output,
                    ProtocolFrame(
                        type = ProtocolMessageType.CODE_VERIFY_CONFIRM,
                        deviceId = localDeviceId,
                        sessionId = sessionId,
                        requestId = requestId
                    )
                )
            }

            // Step 3: Send HMAC-SHA256 proof (TLS-bound when TLS is active)
            val proof = if (tlsInfo != null) {
                authenticator.computeTlsBoundAuthProof(
                    sessionToken = sessionToken,
                    sessionId = sessionId,
                    requestId = requestId,
                    clientNonce = clientNonce,
                    serverNonce = serverNonce,
                    senderCertFingerprintSha256 = tlsInfo.localFingerprintSha256,
                    receiverCertFingerprintSha256 = tlsInfo.peerFingerprintSha256,
                    tlsProtocol = tlsInfo.protocol
                )
            } else {
                authenticator.computeAuthProof(
                    sessionToken = sessionToken,
                    sessionId = sessionId,
                    clientNonce = clientNonce,
                    serverNonce = serverNonce
                )
            }

            socket.soTimeout = readTimeoutMs
            TransferProtocol.writeFrame(
                output,
                ProtocolFrame(
                    type = ProtocolMessageType.AUTH_CONFIRM,
                    deviceId = localDeviceId,
                    sessionId = sessionId,
                    requestId = requestId,
                    payload = TransferProtocol.encodeFields(proof)
                )
            )

            val authResult = TransferProtocol.readFrame(input)
            if (authResult.type != ProtocolMessageType.AUTH_OK ||
                authResult.sessionId != sessionId ||
                authResult.deviceId != peerDeviceId
            ) {
                ShareLishDiagnostics.record(
                    DiagnosticCategory.AUTH,
                    DiagnosticLevel.ERROR,
                    "CLI_AUTH_FAIL",
                    "Autentikasi sesi klien ditolak (type=${authResult.type.name})."
                )
                sessionManager.finishSessionIfCurrent(
                    generation,
                    ConnectionState.Failed(
                        peerName = peerDisplayName,
                        reason = ConnectionFailureReason.AUTH_FAILED,
                        detailMessage = "Autentikasi sesi ditolak penerima atau identitas sesi tidak cocok."
                    )
                )
                return
            }

            // Persist trust pin ONLY after code match confirmed AND server returned AUTH_OK,
            // guarded against concurrent revokePeer()/clearAll().
            if (activeTls != null && tlsInfo != null && trustSnapshotVersion != null) {
                if (requiresCodeVerification) {
                    val committed = activeTls.trustedPeerStore.commitVerifiedPeer(
                        peerDeviceId = peerDeviceId,
                        displayName = peerDisplayName,
                        fingerprintSha256 = tlsInfo.peerFingerprintSha256,
                        expectedVersion = trustSnapshotVersion,
                        verifiedAtMillis = clock()
                    )
                    if (!committed) {
                        sessionManager.finishSessionIfCurrent(
                            generation,
                            ConnectionState.Failed(
                                peerName = peerDisplayName,
                                reason = ConnectionFailureReason.UNTRUSTED_PEER,
                                detailMessage = "Kepercayaan perangkat dicabut saat verifikasi berlangsung."
                            )
                        )
                        return
                    }
                } else {
                    val currentVersion = activeTls.trustedPeerStore.getTrustSnapshotVersion(peerDeviceId)
                    val currentTrust = activeTls.trustedPeerStore.checkTrust(peerDeviceId, tlsInfo.peerFingerprintSha256)
                    if (currentVersion != trustSnapshotVersion || currentTrust != PeerTrustStatus.TRUSTED) {
                        sessionManager.finishSessionIfCurrent(
                            generation,
                            ConnectionState.Failed(
                                peerName = peerDisplayName,
                                reason = if (currentTrust == PeerTrustStatus.FINGERPRINT_CHANGED) {
                                    ConnectionFailureReason.FINGERPRINT_CHANGED
                                } else {
                                    ConnectionFailureReason.UNTRUSTED_PEER
                                },
                                detailMessage = "Kepercayaan perangkat berubah atau dicabut saat autentikasi."
                            )
                        )
                        return
                    }
                    activeTls.trustedPeerStore.updateLastConnected(
                        peerDeviceId = peerDeviceId,
                        displayName = peerDisplayName,
                        timestampMillis = clock()
                    )
                }
            }

            val session = ActiveConnectionSession(
                sessionId = sessionId,
                requestId = requestId,
                peerDeviceId = peerDeviceId,
                peerDisplayName = peerDisplayName,
                role = SessionRole.SENDER,
                protocolVersion = TransferProtocol.CURRENT_VERSION,
                sessionTokenFingerprint = authenticator.tokenFingerprint(sessionToken),
                connectedAtMillis = clock(),
                isTlsEncrypted = tlsInfo != null,
                tlsProtocol = tlsInfo?.protocol,
                tlsCipherSuite = tlsInfo?.cipherSuite,
                peerCertFingerprintShort = peerCertShort,
                peerTrustVerified = tlsInfo != null
            )
            sessionManager.updateStateIfCurrent(generation, ConnectionState.Connected(session))

            // Hand off authenticated (and TLS-encrypted) socket to Stage 3B transfer engine if attached
            if (sessionChannelListener != null) {
                socket.soTimeout = 0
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
                        session = session,
                        localDeviceId = localDeviceId,
                        generation = generation
                    )
                } finally {
                    sessionChannelListener.onSessionSecurityClosed(sessionId)
                    sessionManager.finishSessionIfCurrent(
                        generation,
                        ConnectionState.Disconnected(peerDisplayName, "Sesi dengan penerima berakhir.")
                    )
                }
                return
            }

            // Fallback keep-alive loop (Stage 3A tests without transfer engine)
            socket.soTimeout = 0
            while (!socket.isClosed) {
                val frame = TransferProtocol.readFrame(input)
                if (frame.type == ProtocolMessageType.DISCONNECT) {
                    sessionManager.finishSessionIfCurrent(
                        generation,
                        ConnectionState.Disconnected(peerDisplayName, "Perangkat penerima menutup sesi.")
                    )
                    return
                }
            }
        } catch (e: TlsSecurityException) {
            ShareLishDiagnostics.record(
                DiagnosticCategory.TLS,
                DiagnosticLevel.ERROR,
                "CLI_TLS_${e.code.name}",
                "Handshake mutual TLS klien gagal (${e.code.name})."
            )
            sessionManager.finishSessionIfCurrent(
                generation,
                ConnectionState.Failed(
                    peerName = peerDisplayName,
                    reason = mapTlsErrorCode(e.code),
                    detailMessage = e.message ?: "Verifikasi TLS gagal. Koneksi ditolak."
                )
            )
        } catch (e: ProtocolException) {
            val reason = when (e.errorCode) {
                ProtocolErrorCode.UNSUPPORTED_VERSION -> ConnectionFailureReason.PROTOCOL_INCOMPATIBLE
                ProtocolErrorCode.UNEXPECTED_EOF -> ConnectionFailureReason.IO_ERROR
                else -> ConnectionFailureReason.PROTOCOL_INCOMPATIBLE
            }
            sessionManager.finishSessionIfCurrent(
                generation,
                if (e.errorCode == ProtocolErrorCode.UNEXPECTED_EOF) {
                    ConnectionState.Disconnected(peerDisplayName, "Koneksi terputus oleh penerima.")
                } else {
                    ConnectionState.Failed(peerDisplayName, reason, e.message ?: "Protokol tidak kompatibel.")
                }
            )
        } catch (_: ConnectException) {
            ShareLishDiagnostics.record(
                DiagnosticCategory.NETWORK,
                DiagnosticLevel.ERROR,
                "TCP_CONNECT_REFUSED",
                "Koneksi TCP ditolak oleh penerima (Connection refused)."
            )
            sessionManager.finishSessionIfCurrent(
                generation,
                ConnectionState.Failed(
                    peerName = peerDisplayName,
                    reason = ConnectionFailureReason.CONNECTION_REFUSED,
                    detailMessage = "Koneksi ditolak. Pastikan perangkat penerima aktif."
                )
            )
        } catch (_: SocketTimeoutException) {
            ShareLishDiagnostics.record(
                DiagnosticCategory.NETWORK,
                DiagnosticLevel.ERROR,
                "TCP_CONNECT_TIMEOUT",
                "Waktu koneksi TCP habis (timeout)."
            )
            sessionManager.finishSessionIfCurrent(
                generation,
                ConnectionState.Failed(
                    peerName = peerDisplayName,
                    reason = ConnectionFailureReason.TIMEOUT,
                    detailMessage = "Waktu koneksi habis."
                )
            )
        } catch (_: NoRouteToHostException) {
            ShareLishDiagnostics.record(
                DiagnosticCategory.NETWORK,
                DiagnosticLevel.ERROR,
                "TCP_HOST_UNREACHABLE",
                "Perangkat tidak dapat dijangkau di jaringan lokal."
            )
            sessionManager.finishSessionIfCurrent(
                generation,
                ConnectionState.Failed(
                    peerName = peerDisplayName,
                    reason = ConnectionFailureReason.HOST_UNREACHABLE,
                    detailMessage = "Perangkat tidak dapat dijangkau di jaringan lokal."
                )
            )
        } catch (_: UnknownHostException) {
            ShareLishDiagnostics.record(
                DiagnosticCategory.NETWORK,
                DiagnosticLevel.ERROR,
                "TCP_UNKNOWN_HOST",
                "Alamat perangkat tidak dapat ditemukan."
            )
            sessionManager.finishSessionIfCurrent(
                generation,
                ConnectionState.Failed(
                    peerName = peerDisplayName,
                    reason = ConnectionFailureReason.HOST_UNREACHABLE,
                    detailMessage = "Alamat perangkat tidak dapat ditemukan."
                )
            )
        } catch (e: SocketException) {
            val isRefused = e.message?.contains("refused", ignoreCase = true) == true
            ShareLishDiagnostics.record(
                DiagnosticCategory.NETWORK,
                DiagnosticLevel.ERROR,
                if (isRefused) "TCP_CONNECT_REFUSED" else "TCP_SOCKET_ERROR",
                if (isRefused) {
                    "Koneksi TCP ditolak oleh penerima (Connection refused)."
                } else {
                    "Koneksi socket terputus (${e.javaClass.simpleName})."
                }
            )
            sessionManager.finishSessionIfCurrent(
                generation,
                if (isRefused) {
                    ConnectionState.Failed(
                        peerName = peerDisplayName,
                        reason = ConnectionFailureReason.CONNECTION_REFUSED,
                        detailMessage = "Koneksi ditolak. Pastikan perangkat penerima aktif."
                    )
                } else {
                    ConnectionState.Disconnected(peerDisplayName, "Koneksi jaringan terputus.")
                }
            )
        } catch (e: IOException) {
            ShareLishDiagnostics.record(
                DiagnosticCategory.NETWORK,
                DiagnosticLevel.WARN,
                "TCP_IO_ERROR",
                "Koneksi jaringan terputus (${e.javaClass.simpleName})."
            )
            sessionManager.finishSessionIfCurrent(
                generation,
                ConnectionState.Disconnected(peerDisplayName, "Koneksi jaringan terputus.")
            )
        } finally {
            runCatching { activeSocket?.close() }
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

    private fun parseError(payload: ByteArray): Pair<String, String> {
        return runCatching {
            val fields = TransferProtocol.decodeFields(payload, expectedCount = 2)
            fields[0] to fields[1]
        }.getOrDefault("IO_ERROR" to "Koneksi gagal diproses penerima.")
    }

    private fun mapServerErrorCode(code: String): ConnectionFailureReason {
        return when (code) {
            "DUPLICATE_SESSION" -> ConnectionFailureReason.DUPLICATE_SESSION
            "RATE_LIMITED" -> ConnectionFailureReason.RATE_LIMITED
            "SERVER_FULL", "SERVER_BUSY" -> ConnectionFailureReason.SERVER_FULL
            "SESSION_REPLAY" -> ConnectionFailureReason.SESSION_REPLAY
            else -> ConnectionFailureReason.PROTOCOL_INCOMPATIBLE
        }
    }

    private fun tuneSocketForTransfer(socket: Socket) {
        runCatching { socket.tcpNoDelay = true }
        runCatching { socket.keepAlive = true }
        runCatching { socket.sendBufferSize = SOCKET_BUFFER_SIZE_BYTES }
        runCatching { socket.receiveBufferSize = SOCKET_BUFFER_SIZE_BYTES }
    }

    companion object {
        const val DEFAULT_CONNECT_TIMEOUT_MS = 8_000
        const val DEFAULT_READ_TIMEOUT_MS = 15_000
        const val DEFAULT_APPROVAL_WAIT_TIMEOUT_MS = 35_000
        const val SOCKET_BUFFER_SIZE_BYTES = 256 * 1024
    }
}

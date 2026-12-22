package com.example.core.network.tcp

enum class SessionRole {
    SENDER,
    RECEIVER
}

enum class HandshakeState {
    IDLE,
    SECURING_TLS,
    HELLO_SENT,
    HELLO_RECEIVED,
    AWAITING_APPROVAL,
    AWAITING_CODE_VERIFICATION,
    AUTHENTICATING,
    ESTABLISHED,
    REJECTED,
    FAILED,
    CLOSED
}

enum class ConnectionFailureReason {
    CONNECTION_REFUSED,
    TIMEOUT,
    HOST_UNREACHABLE,
    PROTOCOL_INCOMPATIBLE,
    AUTH_FAILED,
    DUPLICATE_SESSION,
    RATE_LIMITED,
    SERVER_FULL,
    SERVER_BIND_FAILED,
    NETWORK_UNAVAILABLE,
    IO_ERROR,
    // Stage 3C TLS & peer verification failure reasons
    TLS_HANDSHAKE_FAILED,
    CERTIFICATE_INVALID,
    CERTIFICATE_EXPIRED,
    UNTRUSTED_PEER,
    FINGERPRINT_CHANGED,
    VERIFICATION_REJECTED,
    SESSION_REPLAY
}

/**
 * Pending incoming connection request displayed to the receiver for explicit consent.
 * Contains no raw IP address or port.
 */
data class IncomingConnectionRequest(
    val requestId: String,
    val sessionId: String,
    val senderDeviceId: String,
    val senderDisplayName: String,
    val protocolVersion: Int,
    val requestedAtMillis: Long,
    val expiresAtMillis: Long,
    val verificationCode: String? = null,
    val peerCertFingerprintShort: String? = null,
    val isTlsVerified: Boolean = false,
    val isFingerprintChanged: Boolean = false,
    val requiresCodeVerification: Boolean = false,
    val tlsProtocol: String? = null,
    val previousCertFingerprintShort: String? = null
)

/**
 * Active authenticated ShareLish session.
 * isTlsEncrypted is set true ONLY after mutual TLS handshake AND certificate verification succeed.
 */
data class ActiveConnectionSession(
    val sessionId: String,
    val requestId: String,
    val peerDeviceId: String,
    val peerDisplayName: String,
    val role: SessionRole,
    val protocolVersion: Int,
    val sessionTokenFingerprint: String,
    val connectedAtMillis: Long,
    val isTlsEncrypted: Boolean = false,
    val tlsProtocol: String? = null,
    val tlsCipherSuite: String? = null,
    val peerCertFingerprintShort: String? = null,
    val peerTrustVerified: Boolean = false
)

/**
 * Explicit UI-safe connection lifecycle states for Stage 3A/3B/3C.
 */
sealed interface ConnectionState {
    data object Idle : ConnectionState

    data class Connecting(
        val peerName: String,
        val peerDeviceId: String
    ) : ConnectionState

    data class SecuringTls(
        val peerName: String,
        val peerDeviceId: String
    ) : ConnectionState

    data class AwaitingApproval(
        val peerName: String,
        val peerDeviceId: String,
        val sessionId: String,
        val isIncoming: Boolean,
        val isTlsVerified: Boolean = false,
        val tlsProtocol: String? = null,
        val peerCertFingerprintShort: String? = null
    ) : ConnectionState

    data class AwaitingCodeVerification(
        val peerName: String,
        val peerDeviceId: String,
        val sessionId: String,
        val verificationCode: String,
        val peerCertFingerprintShort: String,
        val isIncoming: Boolean,
        val isFingerprintChanged: Boolean,
        val tlsProtocol: String,
        val previousCertFingerprintShort: String? = null
    ) : ConnectionState

    data class Connected(
        val session: ActiveConnectionSession
    ) : ConnectionState

    data class Rejected(
        val peerName: String,
        val reason: String
    ) : ConnectionState

    data class Failed(
        val peerName: String,
        val reason: ConnectionFailureReason,
        val detailMessage: String
    ) : ConnectionState

    data class Disconnected(
        val peerName: String,
        val reason: String
    ) : ConnectionState

    data class Cancelled(
        val peerName: String
    ) : ConnectionState
}

/**
 * Real state of the local TCP/TLS ServerSocket listener.
 */
sealed interface TcpServerState {
    data object Stopped : TcpServerState
    data object Starting : TcpServerState
    data class Listening(val boundPort: Int) : TcpServerState
    data class Failed(
        val reason: ConnectionFailureReason,
        val detailMessage: String
    ) : TcpServerState
}

/**
 * Transient, strictly in-memory security material bound to a single live mutual-TLS session.
 * Never persisted to DataStore/disk, never logged, and never exposed to UI.
 */
data class SessionSecurityBinding(
    val sessionId: String,
    val localCertFingerprintSha256: String,
    val peerCertFingerprintSha256: String,
    val ephemeralSessionToken: String
)

/**
 * Optional callback allowing the Stage 3B/4B transfer layer to own an authenticated socket
 * after handshake, peer verification, and HMAC-SHA256 authentication succeed.
 */
fun interface SessionChannelListener {
    suspend fun onSessionEstablished(
        socket: java.net.Socket,
        session: ActiveConnectionSession,
        localDeviceId: String,
        generation: Long
    )

    fun onSessionSecurityEstablished(binding: SessionSecurityBinding) {}

    fun onSessionSecurityClosed(sessionId: String) {}
}

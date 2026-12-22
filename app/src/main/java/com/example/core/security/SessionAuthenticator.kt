package com.example.core.security

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Cryptographic per-session authenticator for ShareLish local sessions.
 *
 * Security guarantees:
 * - Generates a fresh 256-bit cryptographically random token per session via SecureRandom.
 * - Uses HMAC-SHA256 challenge-response proof over session metadata and dual nonces.
 * - Uses constant-time comparison (MessageDigest.isEqual).
 * - Never exposes raw secret tokens in NSD TXT records or UI strings.
 */
class SessionAuthenticator(
    private val secureRandom: SecureRandom = SecureRandom()
) {
    fun generateSessionToken(): String {
        val bytes = ByteArray(TOKEN_BYTES)
        secureRandom.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    fun generateNonce(): String {
        val bytes = ByteArray(NONCE_BYTES)
        secureRandom.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    fun computeAuthProof(
        sessionToken: String,
        sessionId: String,
        clientNonce: String,
        serverNonce: String
    ): String {
        val mac = Mac.getInstance(HMAC_ALGORITHM)
        val key = SecretKeySpec(sessionToken.toByteArray(StandardCharsets.UTF_8), HMAC_ALGORITHM)
        mac.init(key)
        val message = "$sessionId|$clientNonce|$serverNonce"
        val digest = mac.doFinal(message.toByteArray(StandardCharsets.UTF_8))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }

    fun verifyAuthProof(
        expectedToken: String,
        sessionId: String,
        clientNonce: String,
        serverNonce: String,
        providedProof: String
    ): Boolean {
        if (expectedToken.isBlank() || providedProof.isBlank()) return false
        val expectedProof = computeAuthProof(
            sessionToken = expectedToken,
            sessionId = sessionId,
            clientNonce = clientNonce,
            serverNonce = serverNonce
        )
        return MessageDigest.isEqual(
            expectedProof.toByteArray(StandardCharsets.UTF_8),
            providedProof.toByteArray(StandardCharsets.UTF_8)
        )
    }

    /**
     * Stage 3C TLS-bound HMAC-SHA256 proof binding session ID, request ID, dual nonces,
     * both peers' X.509 SHA-256 certificate fingerprints, and the negotiated TLS protocol.
     * Prevents cross-session proof replay and binds auth strictly to the encrypted TLS channel.
     */
    fun computeTlsBoundAuthProof(
        sessionToken: String,
        sessionId: String,
        requestId: String,
        clientNonce: String,
        serverNonce: String,
        senderCertFingerprintSha256: String,
        receiverCertFingerprintSha256: String,
        tlsProtocol: String
    ): String {
        val mac = Mac.getInstance(HMAC_ALGORITHM)
        val key = SecretKeySpec(sessionToken.toByteArray(StandardCharsets.UTF_8), HMAC_ALGORITHM)
        mac.init(key)
        val message = listOf(
            "SLSH-TLS-AUTH-V1",
            sessionId,
            requestId,
            clientNonce,
            serverNonce,
            senderCertFingerprintSha256.lowercase(),
            receiverCertFingerprintSha256.lowercase(),
            tlsProtocol
        ).joinToString("|")
        val digest = mac.doFinal(message.toByteArray(StandardCharsets.UTF_8))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }

    fun verifyTlsBoundAuthProof(
        expectedToken: String,
        sessionId: String,
        requestId: String,
        clientNonce: String,
        serverNonce: String,
        senderCertFingerprintSha256: String,
        receiverCertFingerprintSha256: String,
        tlsProtocol: String,
        providedProof: String
    ): Boolean {
        if (expectedToken.isBlank() || providedProof.isBlank()) return false
        val expectedProof = computeTlsBoundAuthProof(
            sessionToken = expectedToken,
            sessionId = sessionId,
            requestId = requestId,
            clientNonce = clientNonce,
            serverNonce = serverNonce,
            senderCertFingerprintSha256 = senderCertFingerprintSha256,
            receiverCertFingerprintSha256 = receiverCertFingerprintSha256,
            tlsProtocol = tlsProtocol
        )
        return MessageDigest.isEqual(
            expectedProof.toByteArray(StandardCharsets.UTF_8),
            providedProof.toByteArray(StandardCharsets.UTF_8)
        )
    }

    /**
     * Stage 4B TLS-bound HMAC-SHA256 resume authorization binding a fresh mutual-TLS session
     * strictly to the transfer ID, file identities, metadata version, agreed chunk state digest,
     * peer certificate fingerprints, and a fresh one-time resume nonce.
     * Prevents reusing old session tokens or replaying resume requests.
     */
    fun computeResumeAuthorizationProof(
        sessionToken: String,
        sessionId: String,
        requestId: String,
        transferId: String,
        fileIdsDigest: String,
        resumeMetadataVersion: Int,
        chunkSizeBytes: Int,
        senderDeviceId: String,
        receiverDeviceId: String,
        senderCertFingerprintSha256: String,
        receiverCertFingerprintSha256: String,
        tlsProtocol: String,
        resumeNonce: String,
        agreedChunkStateDigest: String
    ): String {
        val mac = Mac.getInstance(HMAC_ALGORITHM)
        val key = SecretKeySpec(sessionToken.toByteArray(StandardCharsets.UTF_8), HMAC_ALGORITHM)
        mac.init(key)
        val message = listOf(
            "SLSH-RESUME-AUTH-V1",
            sessionId,
            requestId,
            transferId,
            fileIdsDigest.lowercase(),
            resumeMetadataVersion.toString(),
            chunkSizeBytes.toString(),
            senderDeviceId,
            receiverDeviceId,
            senderCertFingerprintSha256.lowercase(),
            receiverCertFingerprintSha256.lowercase(),
            tlsProtocol,
            resumeNonce,
            agreedChunkStateDigest.lowercase()
        ).joinToString("|")
        val digest = mac.doFinal(message.toByteArray(StandardCharsets.UTF_8))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }

    fun verifyResumeAuthorizationProof(
        expectedToken: String,
        sessionId: String,
        requestId: String,
        transferId: String,
        fileIdsDigest: String,
        resumeMetadataVersion: Int,
        chunkSizeBytes: Int,
        senderDeviceId: String,
        receiverDeviceId: String,
        senderCertFingerprintSha256: String,
        receiverCertFingerprintSha256: String,
        tlsProtocol: String,
        resumeNonce: String,
        agreedChunkStateDigest: String,
        providedProof: String
    ): Boolean {
        if (expectedToken.isBlank() || providedProof.isBlank() || resumeNonce.isBlank()) return false
        val expected = computeResumeAuthorizationProof(
            sessionToken = expectedToken,
            sessionId = sessionId,
            requestId = requestId,
            transferId = transferId,
            fileIdsDigest = fileIdsDigest,
            resumeMetadataVersion = resumeMetadataVersion,
            chunkSizeBytes = chunkSizeBytes,
            senderDeviceId = senderDeviceId,
            receiverDeviceId = receiverDeviceId,
            senderCertFingerprintSha256 = senderCertFingerprintSha256,
            receiverCertFingerprintSha256 = receiverCertFingerprintSha256,
            tlsProtocol = tlsProtocol,
            resumeNonce = resumeNonce,
            agreedChunkStateDigest = agreedChunkStateDigest
        )
        return MessageDigest.isEqual(
            expected.toByteArray(StandardCharsets.UTF_8),
            providedProof.toByteArray(StandardCharsets.UTF_8)
        )
    }

    /**
     * Short non-reversible fingerprint safe for internal diagnostics without revealing the secret token.
     */
    fun tokenFingerprint(sessionToken: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(sessionToken.toByteArray(StandardCharsets.UTF_8))
        return digest.take(4).joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val HMAC_ALGORITHM = "HmacSHA256"
        private const val TOKEN_BYTES = 32
        private const val NONCE_BYTES = 16
    }
}

/**
 * Architectural contract preparing TLS transport with session identity and certificate verification.
 * Stage 3A uses plain local TCP framing and reports isTlsEncrypted = false honestly.
 */
interface TransportSecurityConfig {
    val isTlsEnabled: Boolean
}

class UnencryptedLocalTransportConfig : TransportSecurityConfig {
    override val isTlsEnabled: Boolean = false
}

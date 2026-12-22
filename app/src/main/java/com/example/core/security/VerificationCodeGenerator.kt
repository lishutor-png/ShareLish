package com.example.core.security

import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * Derives a deterministic 6-digit Short Authentication String (SAS) verification code
 * bound to:
 * - Both peers' verified X.509 certificate SHA-256 fingerprints (role-ordered)
 * - Negotiated TLS protocol version and cipher suite
 * - Both peers' anonymous device IDs
 * - Both fresh nonces exchanged inside the encrypted TLS channel
 *
 * If a MITM intercepts the TLS handshake with a different certificate, the derived code
 * will differ between the two devices and human comparison detects the attack immediately.
 */
object VerificationCodeGenerator {

    private const val DOMAIN_SEPARATOR = "SHARELISH-TLS-SAS-V1"

    fun deriveSixDigitCode(
        senderDeviceId: String,
        receiverDeviceId: String,
        senderCertFingerprintSha256: String,
        receiverCertFingerprintSha256: String,
        tlsProtocol: String,
        tlsCipherSuite: String,
        clientNonce: String,
        serverNonce: String
    ): String {
        val material = listOf(
            DOMAIN_SEPARATOR,
            tlsProtocol,
            tlsCipherSuite,
            senderDeviceId,
            receiverDeviceId,
            senderCertFingerprintSha256.lowercase(),
            receiverCertFingerprintSha256.lowercase(),
            clientNonce,
            serverNonce
        ).joinToString("|")

        val digest = MessageDigest.getInstance("SHA-256")
            .digest(material.toByteArray(StandardCharsets.UTF_8))

        val rawInt = ((digest[0].toInt() and 0x7F) shl 24) or
            ((digest[1].toInt() and 0xFF) shl 16) or
            ((digest[2].toInt() and 0xFF) shl 8) or
            (digest[3].toInt() and 0xFF)

        val sixDigits = rawInt % 1_000_000
        return "%03d %03d".format(sixDigits / 1000, sixDigits % 1000)
    }

    fun codesMatch(expected: String, provided: String): Boolean {
        val normExpected = expected.filter { it.isDigit() }
        val normProvided = provided.filter { it.isDigit() }
        if (normExpected.length != 6 || normProvided.length != 6) return false
        return MessageDigest.isEqual(
            normExpected.toByteArray(StandardCharsets.US_ASCII),
            normProvided.toByteArray(StandardCharsets.US_ASCII)
        )
    }
}

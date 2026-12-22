package com.example.core.security

import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import java.security.cert.X509Certificate
import java.security.interfaces.ECPublicKey
import java.security.interfaces.RSAPublicKey
import java.util.Date

/**
 * Holds a device's local X.509 certificate identity and KeyStore-backed credentials.
 * The private key is never serialized or transmitted over the network.
 */
data class DeviceCertificateIdentity(
    val alias: String,
    val keyStore: KeyStore,
    val keyStorePassword: CharArray?,
    val certificate: X509Certificate,
    val fingerprintSha256: String,
    val privateKey: PrivateKey? = null
) {
    val shortFingerprint: String
        get() = fingerprintSha256.take(16).chunked(4).joinToString(" ").uppercase()
}

/**
 * Result of strict X.509 leaf certificate verification.
 */
sealed interface CertificateValidationResult {
    data class Valid(
        val fingerprintSha256: String,
        val subjectCommonName: String
    ) : CertificateValidationResult

    data class Expired(val reason: String) : CertificateValidationResult
    data class NotYetValid(val reason: String) : CertificateValidationResult
    data class Invalid(val reason: String) : CertificateValidationResult
}

/**
 * Strict X.509 certificate validator for ShareLish peer authentication.
 * Rejects empty chains, expired/not-yet-valid certs, invalid signatures, weak keys,
 * and certificates missing the ShareLish identity subject prefix.
 */
object CertificateValidator {
    const val SUBJECT_CN_PREFIX = "ShareLish-"
    private const val MIN_RSA_KEY_BITS = 2048
    private const val MIN_EC_KEY_BITS = 256

    fun computeSha256Fingerprint(certificate: X509Certificate): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun formatShortFingerprint(fullHex: String): String {
        val cleaned = fullHex.lowercase().filter { it in '0'..'9' || it in 'a'..'f' }
        return cleaned.take(16).chunked(4).joinToString(" ").uppercase()
    }

    fun fingerprintsEqual(expected: String, actual: String): Boolean {
        if (expected.length != 64 || actual.length != 64) return false
        return MessageDigest.isEqual(
            expected.lowercase().toByteArray(Charsets.US_ASCII),
            actual.lowercase().toByteArray(Charsets.US_ASCII)
        )
    }

    fun extractCommonName(certificate: X509Certificate): String? {
        val dn = certificate.subjectX500Principal?.name ?: return null
        return dn.split(",")
            .map { it.trim() }
            .firstOrNull { it.startsWith("CN=", ignoreCase = true) }
            ?.substring(3)
            ?.trim()
            ?.removeSurrounding("\"")
            ?.takeIf { it.isNotBlank() }
    }

    fun validate(
        certificate: X509Certificate?,
        nowMillis: Long = System.currentTimeMillis(),
        requireShareLishPrefix: Boolean = true
    ): CertificateValidationResult {
        if (certificate == null) {
            return CertificateValidationResult.Invalid("Sertifikat peer tidak tersedia.")
        }

        // 1. Strict validity window check
        try {
            certificate.checkValidity(Date(nowMillis))
        } catch (_: CertificateExpiredException) {
            return CertificateValidationResult.Expired("Sertifikat perangkat sudah kedaluwarsa.")
        } catch (_: CertificateNotYetValidException) {
            return CertificateValidationResult.NotYetValid("Sertifikat perangkat belum berlaku.")
        }

        // 2. Cryptographic key algorithm & minimum strength check
        val pubKey = certificate.publicKey ?: return CertificateValidationResult.Invalid(
            "Kunci publik sertifikat tidak valid."
        )
        when (pubKey) {
            is ECPublicKey -> {
                val bitSize = pubKey.params?.order?.bitLength() ?: 0
                if (bitSize < MIN_EC_KEY_BITS) {
                    return CertificateValidationResult.Invalid("Ukuran kunci EC terlalu kecil ($bitSize bit).")
                }
            }
            is RSAPublicKey -> {
                val bitSize = pubKey.modulus?.bitLength() ?: 0
                if (bitSize < MIN_RSA_KEY_BITS) {
                    return CertificateValidationResult.Invalid("Ukuran kunci RSA terlalu kecil ($bitSize bit).")
                }
            }
            else -> {
                return CertificateValidationResult.Invalid("Algoritma kunci publik tidak didukung: ${pubKey.algorithm}.")
            }
        }

        // 3. Verify cryptographic self-signature so tampered certs are rejected immediately
        try {
            certificate.verify(pubKey)
        } catch (e: Exception) {
            return CertificateValidationResult.Invalid(
                "Tanda tangan sertifikat tidak valid: ${e.message ?: "verifikasi gagal"}"
            )
        }

        // 4. Validate identity subject CN
        val commonName = extractCommonName(certificate)
            ?: return CertificateValidationResult.Invalid("Identitas subjek (CN) sertifikat kosong.")

        if (requireShareLishPrefix && !commonName.startsWith(SUBJECT_CN_PREFIX)) {
            return CertificateValidationResult.Invalid("Sertifikat bukan identitas perangkat ShareLish.")
        }

        val fingerprint = try {
            computeSha256Fingerprint(certificate)
        } catch (_: Exception) {
            return CertificateValidationResult.Invalid("Gagal menghitung fingerprint SHA-256 sertifikat.")
        }

        return CertificateValidationResult.Valid(
            fingerprintSha256 = fingerprint,
            subjectCommonName = commonName
        )
    }
}

/**
 * Provides the device's persistent X.509 identity without exposing private keys.
 */
interface DeviceCertificateIdentityProvider {
    fun getOrCreateIdentity(deviceId: String): DeviceCertificateIdentity
}

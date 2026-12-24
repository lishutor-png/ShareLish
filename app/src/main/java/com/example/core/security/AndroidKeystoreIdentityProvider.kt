package com.example.core.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.example.core.diagnostics.DiagnosticCategory
import com.example.core.diagnostics.DiagnosticLevel
import com.example.core.diagnostics.ShareLishDiagnostics
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Calendar
import java.util.Date
import javax.security.auth.x500.X500Principal

/**
 * Generates and stores ShareLish's unique per-installation X.509 certificate identity
 * inside the hardware-backed Android Keystore (API 26+).
 *
 * Security guarantees:
 * - Private key is generated inside AndroidKeyStore and never exported or transmitted.
 * - Uses EC P-256 with a 2-year certificate validity window.
 * - Allows DIGEST_NONE + SHA-256/384/512 because Android Conscrypt (BoringSSL) pre-hashes
 *   the TLS 1.2/1.3 handshake transcript and delegates NONEwithECDSA to AndroidKeyStore.
 * - Re-generates cleanly if the stored entry is missing, corrupt, or expired.
 */
class AndroidKeystoreIdentityProvider(
    private val keyAlias: String = DEFAULT_KEY_ALIAS,
    private val validityDays: Int = DEFAULT_VALIDITY_DAYS,
    private val clock: () -> Long = { System.currentTimeMillis() }
) : DeviceCertificateIdentityProvider {

    @Synchronized
    override fun getOrCreateIdentity(deviceId: String): DeviceCertificateIdentity {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply {
            load(null)
        }

        val existingCert = runCatching {
            keyStore.getCertificate(keyAlias) as? X509Certificate
        }.getOrNull()

        if (existingCert != null && keyStore.containsAlias(keyAlias)) {
            val privateKeyUsable = runCatching {
                keyStore.getKey(keyAlias, null) is java.security.PrivateKey
            }.getOrDefault(false)
            val validation = CertificateValidator.validate(
                certificate = existingCert,
                nowMillis = clock(),
                requireShareLishPrefix = true
            )
            if (privateKeyUsable && validation is CertificateValidationResult.Valid) {
                return DeviceCertificateIdentity(
                    alias = keyAlias,
                    keyStore = keyStore,
                    keyStorePassword = null,
                    certificate = existingCert,
                    fingerprintSha256 = validation.fingerprintSha256
                )
            }
            // Stored cert/key is missing, unusable, expired, or invalid -> delete and regenerate fresh identity
            ShareLishDiagnostics.record(
                DiagnosticCategory.TLS,
                DiagnosticLevel.WARN,
                if (!privateKeyUsable) "KEYSTORE_KEY_MISSING_REGEN" else "KEYSTORE_CERT_REGEN",
                if (!privateKeyUsable) {
                    "Private key AndroidKeyStore tidak dapat diakses, membuat identitas baru."
                } else {
                    "Sertifikat perangkat lokal tidak valid atau kedaluwarsa, membuat identitas baru."
                }
            )
            runCatching { keyStore.deleteEntry(keyAlias) }
        }

        // Remove legacy v1 alias (created with SHA-256 only, incompatible with Conscrypt NONEwithECDSA).
        if (keyAlias == DEFAULT_KEY_ALIAS && runCatching { keyStore.containsAlias(LEGACY_KEY_ALIAS_V1) }.getOrDefault(false)) {
            runCatching { keyStore.deleteEntry(LEGACY_KEY_ALIAS_V1) }
        }

        val shortId = deviceId.filter { it.isLetterOrDigit() }.take(12).ifBlank { "device" }
        val now = Date(clock())
        val start = Date(now.time - CLOCK_SKEW_BUFFER_MS)
        val endCalendar = Calendar.getInstance().apply {
            time = now
            add(Calendar.DAY_OF_YEAR, validityDays)
        }
        val serial = BigInteger(127, SecureRandom()).abs().max(BigInteger.ONE)

        val spec = KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY
        )
            .setAlgorithmParameterSpec(java.security.spec.ECGenParameterSpec("secp256r1"))
            .setDigests(
                KeyProperties.DIGEST_NONE,
                KeyProperties.DIGEST_SHA256,
                KeyProperties.DIGEST_SHA384,
                KeyProperties.DIGEST_SHA512
            )
            .setCertificateSubject(X500Principal("CN=${CertificateValidator.SUBJECT_CN_PREFIX}$shortId"))
            .setCertificateSerialNumber(serial)
            .setCertificateNotBefore(start)
            .setCertificateNotAfter(endCalendar.time)
            .build()

        val keyPairGenerator = KeyPairGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_EC,
            ANDROID_KEYSTORE
        )
        keyPairGenerator.initialize(spec)
        keyPairGenerator.generateKeyPair()

        val generatedCert = keyStore.getCertificate(keyAlias) as? X509Certificate
            ?: error("AndroidKeyStore gagal membuat sertifikat X.509.")

        ShareLishDiagnostics.record(
            DiagnosticCategory.TLS,
            DiagnosticLevel.OK,
            "KEYSTORE_CERT_CREATED",
            "Identitas sertifikat EC P-256 dibuat di AndroidKeyStore (siap mTLS Conscrypt)."
        )

        return DeviceCertificateIdentity(
            alias = keyAlias,
            keyStore = keyStore,
            keyStorePassword = null,
            certificate = generatedCert,
            fingerprintSha256 = CertificateValidator.computeSha256Fingerprint(generatedCert)
        )
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val LEGACY_KEY_ALIAS_V1 = "sharelish_tls_device_key_v1"
        const val DEFAULT_KEY_ALIAS = "sharelish_tls_device_key_v2"
        const val DEFAULT_VALIDITY_DAYS = 730 // 2 years
        private const val CLOCK_SKEW_BUFFER_MS = 5 * 60_000L
    }
}

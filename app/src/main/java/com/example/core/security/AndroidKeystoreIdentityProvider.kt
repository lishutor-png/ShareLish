package com.example.core.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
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
 * - Uses EC P-256 with SHA-256 digest and a 2-year certificate validity window.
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
            val validation = CertificateValidator.validate(
                certificate = existingCert,
                nowMillis = clock(),
                requireShareLishPrefix = true
            )
            if (validation is CertificateValidationResult.Valid) {
                return DeviceCertificateIdentity(
                    alias = keyAlias,
                    keyStore = keyStore,
                    keyStorePassword = null,
                    certificate = existingCert,
                    fingerprintSha256 = validation.fingerprintSha256
                )
            }
            // Stored cert is expired or invalid -> delete and regenerate fresh identity
            runCatching { keyStore.deleteEntry(keyAlias) }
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
            .setDigests(KeyProperties.DIGEST_SHA256)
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
        const val DEFAULT_KEY_ALIAS = "sharelish_tls_device_key_v1"
        const val DEFAULT_VALIDITY_DAYS = 730 // 2 years
        private const val CLOCK_SKEW_BUFFER_MS = 5 * 60_000L
    }
}

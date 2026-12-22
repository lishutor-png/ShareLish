package com.example.core.security

import com.example.core.diagnostics.DiagnosticCategory
import com.example.core.diagnostics.DiagnosticLevel
import com.example.core.diagnostics.ShareLishDiagnostics
import java.io.EOFException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLException
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509ExtendedTrustManager

enum class TlsErrorCode {
    CERTIFICATE_INVALID,
    CERTIFICATE_EXPIRED,
    UNTRUSTED_PEER,
    FINGERPRINT_CHANGED,
    HANDSHAKE_FAILED,
    PROTOCOL_UNSUPPORTED
}

class TlsSecurityException(
    val code: TlsErrorCode,
    message: String,
    cause: Throwable? = null
) : SSLException(message, cause)

data class VerifiedTlsChannelInfo(
    val protocol: String,
    val cipherSuite: String,
    val peerCertificate: X509Certificate,
    val peerFingerprintSha256: String,
    val localFingerprintSha256: String,
    val peerCommonName: String
)

/**
 * Strict X.509 peer trust manager for ShareLish mutual TLS.
 *
 * NEVER acts as a trust-all manager:
 * - Rejects null/empty certificate chains.
 * - Strictly checks validity window (expired / not-yet-valid).
 * - Strictly checks key algorithm & minimum key strength (EC >= 256 / RSA >= 2048).
 * - Cryptographically verifies certificate signature.
 * - Verifies ShareLish CN identity prefix.
 * - When [rejectUntrustedInHandshake] is true, rejects unknown or changed peers immediately
 *   inside the TLS handshake itself.
 * - When [rejectUntrustedInHandshake] is false (first-connection verification mode), allows ONLY
 *   structurally valid ShareLish certificates to finish TLS framing so both devices can display
 *   the bound 6-digit SAS verification code and obtain explicit user approval before ANY session
 *   authentication or file transfer occurs.
 */
class PinningPeerTrustManager(
    private val trustedPeerStore: TrustedPeerStore? = null,
    private val expectedPeerDeviceId: String? = null,
    private val rejectUntrustedInHandshake: Boolean = false,
    private val requireShareLishPrefix: Boolean = true,
    private val clock: () -> Long = { System.currentTimeMillis() }
) : X509ExtendedTrustManager() {

    @Volatile
    var capturedPeerCertificate: X509Certificate? = null
        private set

    @Volatile
    var capturedValidationResult: CertificateValidationResult? = null
        private set

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        verifyPeerChain(chain)
    }

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        verifyPeerChain(chain)
    }

    override fun checkClientTrusted(
        chain: Array<out X509Certificate>?,
        authType: String?,
        socket: Socket?
    ) {
        verifyPeerChain(chain)
    }

    override fun checkServerTrusted(
        chain: Array<out X509Certificate>?,
        authType: String?,
        socket: Socket?
    ) {
        verifyPeerChain(chain)
    }

    override fun checkClientTrusted(
        chain: Array<out X509Certificate>?,
        authType: String?,
        engine: SSLEngine?
    ) {
        verifyPeerChain(chain)
    }

    override fun checkServerTrusted(
        chain: Array<out X509Certificate>?,
        authType: String?,
        engine: SSLEngine?
    ) {
        verifyPeerChain(chain)
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

    private fun verifyPeerChain(chain: Array<out X509Certificate>?) {
        val leaf = chain?.firstOrNull()
            ?: throw CertificateException("Rantai sertifikat peer kosong.")

        val result = CertificateValidator.validate(
            certificate = leaf,
            nowMillis = clock(),
            requireShareLishPrefix = requireShareLishPrefix
        )
        capturedValidationResult = result

        val valid = when (result) {
            is CertificateValidationResult.Valid -> result
            is CertificateValidationResult.Expired ->
                throw CertificateException(result.reason)
            is CertificateValidationResult.NotYetValid ->
                throw CertificateException(result.reason)
            is CertificateValidationResult.Invalid ->
                throw CertificateException(result.reason)
        }

        if (rejectUntrustedInHandshake && trustedPeerStore != null && expectedPeerDeviceId != null) {
            when (trustedPeerStore.checkTrust(expectedPeerDeviceId, valid.fingerprintSha256)) {
                PeerTrustStatus.TRUSTED -> Unit
                PeerTrustStatus.UNKNOWN ->
                    throw CertificateException("Perangkat peer belum dipercaya.")
                PeerTrustStatus.FINGERPRINT_CHANGED ->
                    throw CertificateException("Fingerprint sertifikat perangkat berubah.")
            }
        }

        capturedPeerCertificate = leaf
    }
}

/**
 * Real mutual-TLS 1.2 / 1.3 transport configuration for ShareLish.
 *
 * Guarantees:
 * - Mutual TLS (`needClientAuth = true`) using device KeyStore identity.
 * - TLS 1.2 baseline (API 26+) and TLS 1.3 enabled whenever supported by the platform.
 * - Strong cipher suite enforcement (rejects NULL, anon, EXPORT, RC4, DES/3DES).
 * - Zero silent plaintext fallback on failure.
 */
class MutualTlsTransportConfig(
    private val identityProvider: DeviceCertificateIdentityProvider,
    val trustedPeerStore: TrustedPeerStore,
    private val rejectUntrustedInHandshake: Boolean = false,
    private val requireShareLishPrefix: Boolean = true,
    private val clock: () -> Long = { System.currentTimeMillis() }
) : TransportSecurityConfig {

    override val isTlsEnabled: Boolean = true

    fun localIdentity(deviceId: String): DeviceCertificateIdentity =
        identityProvider.getOrCreateIdentity(deviceId)

    /**
     * Creates and binds a mutual-TLS [SSLServerSocket] on the given port.
     * Never falls back to plain [ServerSocket].
     */
    fun createServerSocket(
        deviceId: String,
        requestedPort: Int,
        backlog: Int
    ): ServerSocket {
        val identity = identityProvider.getOrCreateIdentity(deviceId)
        val sslContext = buildSslContext(
            identity = identity,
            expectedPeerDeviceId = null,
            trustManagerOut = null
        )
        val serverSocket = (sslContext.serverSocketFactory.createServerSocket() as SSLServerSocket).apply {
            reuseAddress = true
            needClientAuth = true
            enabledProtocols = selectSupportedProtocols(supportedProtocols)
            enabledCipherSuites = selectStrongCipherSuites(supportedCipherSuites)
            bind(InetSocketAddress(requestedPort), backlog)
        }
        return serverSocket
    }

    /**
     * Executes and strictly verifies the server-side mutual TLS handshake on an accepted socket.
     * Closes the socket immediately if verification fails.
     */
    fun verifyServerHandshake(
        socket: Socket,
        localDeviceId: String,
        handshakeTimeoutMs: Int
    ): VerifiedTlsChannelInfo {
        val sslSocket = socket as? SSLSocket
            ?: throw TlsSecurityException(
                TlsErrorCode.PROTOCOL_UNSUPPORTED,
                "Koneksi plaintext ditolak. Diperlukan enkripsi TLS."
            )
        return performAndVerifyHandshake(
            sslSocket = sslSocket,
            localIdentity = identityProvider.getOrCreateIdentity(localDeviceId),
            handshakeTimeoutMs = handshakeTimeoutMs
        )
    }

    /**
     * Wraps a connected TCP socket into a mutual-TLS [SSLSocket] and verifies the server's
     * certificate BEFORE any application frame is sent. Never falls back to plaintext.
     */
    fun wrapAndHandshakeClient(
        rawSocket: Socket,
        hostAddress: String,
        port: Int,
        localDeviceId: String,
        expectedPeerDeviceId: String,
        handshakeTimeoutMs: Int
    ): Pair<SSLSocket, VerifiedTlsChannelInfo> {
        val localIdentity = identityProvider.getOrCreateIdentity(localDeviceId)
        val trustHolder = arrayOfNulls<PinningPeerTrustManager>(1)
        val sslContext = buildSslContext(
            identity = localIdentity,
            expectedPeerDeviceId = expectedPeerDeviceId,
            trustManagerOut = trustHolder
        )
        val sslSocket = (sslContext.socketFactory.createSocket(
            rawSocket,
            hostAddress,
            port,
            true
        ) as SSLSocket).apply {
            useClientMode = true
            enabledProtocols = selectSupportedProtocols(supportedProtocols)
            enabledCipherSuites = selectStrongCipherSuites(supportedCipherSuites)
        }

        val info = try {
            performAndVerifyHandshake(
                sslSocket = sslSocket,
                localIdentity = localIdentity,
                handshakeTimeoutMs = handshakeTimeoutMs,
                trustManager = trustHolder[0]
            )
        } catch (e: TlsSecurityException) {
            runCatching { sslSocket.close() }
            throw e
        } catch (e: Exception) {
            runCatching { sslSocket.close() }
            throw mapTlsException(e, trustHolder[0]?.capturedValidationResult)
        }
        return sslSocket to info
    }

    private fun performAndVerifyHandshake(
        sslSocket: SSLSocket,
        localIdentity: DeviceCertificateIdentity,
        handshakeTimeoutMs: Int,
        trustManager: PinningPeerTrustManager? = null
    ): VerifiedTlsChannelInfo {
        val role = if (sslSocket.useClientMode) "CLI" else "SRV"
        ShareLishDiagnostics.record(
            DiagnosticCategory.TLS,
            DiagnosticLevel.INFO,
            "${role}_TLS_START",
            "Handshake mutual TLS ($role) dimulai."
        )
        sslSocket.soTimeout = handshakeTimeoutMs
        try {
            sslSocket.startHandshake()
        } catch (e: Exception) {
            val stage = classifyTlsFailureStage(e, trustManager?.capturedValidationResult)
            ShareLishDiagnostics.record(
                DiagnosticCategory.TLS,
                DiagnosticLevel.ERROR,
                "${role}_TLS_STAGE_$stage",
                "Handshake TLS ($role) gagal pada tahap $stage (${e.javaClass.simpleName})."
            )
            throw mapTlsException(e, trustManager?.capturedValidationResult)
        }

        val session = sslSocket.session
        val protocol = session.protocol
        if (protocol != TLS_1_3 && protocol != TLS_1_2) {
            throw TlsSecurityException(
                TlsErrorCode.PROTOCOL_UNSUPPORTED,
                "Versi TLS tidak didukung: $protocol"
            )
        }

        val cipher = session.cipherSuite.orEmpty()
        if (isWeakCipher(cipher)) {
            throw TlsSecurityException(
                TlsErrorCode.PROTOCOL_UNSUPPORTED,
                "Cipher suite tidak memenuhi standar keamanan."
            )
        }

        val peerCert = try {
            session.peerCertificates.firstOrNull() as? X509Certificate
        } catch (_: Exception) {
            null
        } ?: throw TlsSecurityException(
            TlsErrorCode.CERTIFICATE_INVALID,
            "Sertifikat peer tidak dikirim saat TLS handshake."
        )

        val validation = CertificateValidator.validate(
            certificate = peerCert,
            nowMillis = clock(),
            requireShareLishPrefix = requireShareLishPrefix
        )
        val valid = when (validation) {
            is CertificateValidationResult.Valid -> validation
            is CertificateValidationResult.Expired ->
                throw TlsSecurityException(TlsErrorCode.CERTIFICATE_EXPIRED, validation.reason)
            is CertificateValidationResult.NotYetValid ->
                throw TlsSecurityException(TlsErrorCode.CERTIFICATE_INVALID, validation.reason)
            is CertificateValidationResult.Invalid ->
                throw TlsSecurityException(TlsErrorCode.CERTIFICATE_INVALID, validation.reason)
        }

        return VerifiedTlsChannelInfo(
            protocol = protocol,
            cipherSuite = cipher,
            peerCertificate = peerCert,
            peerFingerprintSha256 = valid.fingerprintSha256,
            localFingerprintSha256 = localIdentity.fingerprintSha256,
            peerCommonName = valid.subjectCommonName
        )
    }

    private fun buildSslContext(
        identity: DeviceCertificateIdentity,
        expectedPeerDeviceId: String?,
        trustManagerOut: Array<PinningPeerTrustManager?>?
    ): SSLContext {
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(identity.keyStore, identity.keyStorePassword)
        }
        val trustManager = PinningPeerTrustManager(
            trustedPeerStore = trustedPeerStore,
            expectedPeerDeviceId = expectedPeerDeviceId,
            rejectUntrustedInHandshake = rejectUntrustedInHandshake,
            requireShareLishPrefix = requireShareLishPrefix,
            clock = clock
        )
        trustManagerOut?.set(0, trustManager)
        return SSLContext.getInstance(TLS_1_2).apply {
            init(kmf.keyManagers, arrayOf<TrustManager>(trustManager), null)
        }
    }

    private fun classifyTlsFailureStage(
        error: Throwable,
        validation: CertificateValidationResult?
    ): String {
        val msg = error.message.orEmpty()
        val causeName = error.cause?.javaClass?.simpleName.orEmpty()
        val causeMsg = error.cause?.message.orEmpty()
        val combined = "$msg $causeMsg"
        return when {
            validation is CertificateValidationResult.Expired -> "CERT_EXPIRED"
            validation is CertificateValidationResult.NotYetValid -> "CERT_NOT_YET_VALID"
            validation is CertificateValidationResult.Invalid -> "CERT_INVALID"
            error is SocketTimeoutException || error.cause is SocketTimeoutException -> "HANDSHAKE_TIMEOUT"
            error is EOFException || error.cause is EOFException -> "PEER_EOF"
            causeName.contains("InvalidKey", ignoreCase = true) ||
                combined.contains("Incompatible digest", ignoreCase = true) ||
                combined.contains("keystore", ignoreCase = true) -> "KEYSTORE_SIGN"
            combined.contains("Fingerprint", ignoreCase = true) -> "TRUST_PIN_CHANGED"
            combined.contains("belum dipercaya", ignoreCase = true) -> "TRUST_UNKNOWN"
            combined.contains("expired", ignoreCase = true) ||
                combined.contains("kedaluwarsa", ignoreCase = true) -> "CERT_EXPIRED"
            combined.contains("not yet valid", ignoreCase = true) ||
                combined.contains("belum berlaku", ignoreCase = true) -> "CERT_NOT_YET_VALID"
            error is CertificateException || combined.contains("certificate", ignoreCase = true) -> "CERT_VERIFY"
            else -> "HANDSHAKE"
        }
    }

    private fun mapTlsException(
        error: Throwable,
        validation: CertificateValidationResult?
    ): TlsSecurityException {
        if (error is TlsSecurityException) return error
        val message = error.message.orEmpty()
        return when {
            validation is CertificateValidationResult.Expired ->
                TlsSecurityException(TlsErrorCode.CERTIFICATE_EXPIRED, validation.reason, error)
            validation is CertificateValidationResult.NotYetValid ->
                TlsSecurityException(TlsErrorCode.CERTIFICATE_INVALID, validation.reason, error)
            validation is CertificateValidationResult.Invalid ->
                TlsSecurityException(TlsErrorCode.CERTIFICATE_INVALID, validation.reason, error)
            error is SocketTimeoutException || error.cause is SocketTimeoutException ->
                TlsSecurityException(
                    TlsErrorCode.HANDSHAKE_FAILED,
                    "Waktu handshake TLS habis. Koneksi ditolak tanpa fallback plaintext.",
                    error
                )
            message.contains("Fingerprint", ignoreCase = true) ->
                TlsSecurityException(TlsErrorCode.FINGERPRINT_CHANGED, "Fingerprint sertifikat perangkat berubah.", error)
            message.contains("belum dipercaya", ignoreCase = true) ->
                TlsSecurityException(TlsErrorCode.UNTRUSTED_PEER, "Perangkat peer belum dipercaya.", error)
            message.contains("expired", ignoreCase = true) || message.contains("kedaluwarsa", ignoreCase = true) ->
                TlsSecurityException(TlsErrorCode.CERTIFICATE_EXPIRED, "Sertifikat perangkat sudah kedaluwarsa.", error)
            error is CertificateException || message.contains("certificate", ignoreCase = true) ->
                TlsSecurityException(TlsErrorCode.CERTIFICATE_INVALID, "Sertifikat peer tidak valid.", error)
            else ->
                TlsSecurityException(
                    TlsErrorCode.HANDSHAKE_FAILED,
                    "Handshake TLS gagal. Koneksi ditolak tanpa fallback plaintext.",
                    error
                )
        }
    }

    companion object {
        const val TLS_1_3 = "TLSv1.3"
        const val TLS_1_2 = "TLSv1.2"

        fun selectSupportedProtocols(supported: Array<String>): Array<String> {
            val preferred = listOf(TLS_1_3, TLS_1_2).filter { it in supported }
            require(preferred.isNotEmpty()) { "Platform tidak mendukung TLS 1.2 atau TLS 1.3." }
            return preferred.toTypedArray()
        }

        fun selectStrongCipherSuites(supported: Array<String>): Array<String> {
            val strong = supported.filterNot { isWeakCipher(it) }
            return if (strong.isNotEmpty()) strong.toTypedArray() else supported
        }

        fun isWeakCipher(cipher: String): Boolean {
            if (cipher.isBlank()) return true
            val upper = cipher.uppercase()
            return upper.contains("NULL") ||
                upper.contains("ANON") ||
                upper.contains("EXPORT") ||
                upper.contains("RC4") ||
                upper.contains("DES") ||
                upper.contains("MD5")
        }
    }
}

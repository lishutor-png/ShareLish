package com.example

import com.example.core.security.CertificateValidationResult
import com.example.core.security.CertificateValidator
import com.example.core.security.InMemoryTrustedPeerStore
import com.example.core.security.MutualTlsTransportConfig
import com.example.core.security.PeerTrustStatus
import com.example.core.security.SessionAuthenticator
import com.example.core.security.SessionReplayGuard
import com.example.core.security.VerificationCodeGenerator
import com.example.core.security.X509CertificateBuilder
import java.util.Date
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for Stage 3C X.509 certificate validation, trust store pinning,
 * SAS verification code derivation, TLS-bound HMAC-SHA256 proof, and replay protection.
 */
class TlsCertificateAndSecurityTest {

    @Test
    fun `validates freshly generated ShareLish EC P-256 X509 certificate`() {
        val identity = X509CertificateBuilder.generateEcIdentity("ShareLish-deviceA")
        val result = CertificateValidator.validate(identity.certificate)
        assertTrue("Expected Valid, got $result", result is CertificateValidationResult.Valid)
        val valid = result as CertificateValidationResult.Valid
        assertEquals(64, valid.fingerprintSha256.length)
        assertEquals("ShareLish-deviceA", valid.subjectCommonName)
    }

    @Test
    fun `rejects expired certificate`() {
        val now = System.currentTimeMillis()
        val expired = X509CertificateBuilder.generateEcIdentity(
            commonName = "ShareLish-expired",
            notBefore = Date(now - 10_000_000L),
            notAfter = Date(now - 5_000_000L)
        )
        val result = CertificateValidator.validate(expired.certificate, nowMillis = now)
        assertTrue("Expected Expired, got $result", result is CertificateValidationResult.Expired)
    }

    @Test
    fun `rejects certificate missing ShareLish subject prefix`() {
        val foreign = X509CertificateBuilder.generateEcIdentity(commonName = "EvilServer-123")
        val result = CertificateValidator.validate(foreign.certificate, requireShareLishPrefix = true)
        assertTrue("Expected Invalid, got $result", result is CertificateValidationResult.Invalid)
    }

    @Test
    fun `rejects null certificate`() {
        val result = CertificateValidator.validate(null)
        assertTrue(result is CertificateValidationResult.Invalid)
    }

    @Test
    fun `trust store distinguishes UNKNOWN, TRUSTED, and FINGERPRINT_CHANGED`() = runBlocking {
        val store = InMemoryTrustedPeerStore()
        val id1 = X509CertificateBuilder.generateEcIdentity("ShareLish-peer1")
        val id2 = X509CertificateBuilder.generateEcIdentity("ShareLish-peer1")

        assertEquals(PeerTrustStatus.UNKNOWN, store.checkTrust("peer_1", id1.fingerprintSha256))

        store.trustPeer("peer_1", "HP Teman", id1.fingerprintSha256)
        assertEquals(PeerTrustStatus.TRUSTED, store.checkTrust("peer_1", id1.fingerprintSha256))
        assertEquals(PeerTrustStatus.FINGERPRINT_CHANGED, store.checkTrust("peer_1", id2.fingerprintSha256))

        store.revokePeer("peer_1")
        assertEquals(PeerTrustStatus.UNKNOWN, store.checkTrust("peer_1", id1.fingerprintSha256))
    }

    @Test
    fun `verification code matches identically across roles and changes if cert fingerprint changes`() {
        val sender = X509CertificateBuilder.generateEcIdentity("ShareLish-send")
        val receiver = X509CertificateBuilder.generateEcIdentity("ShareLish-recv")
        val mitm = X509CertificateBuilder.generateEcIdentity("ShareLish-mitm")

        val codeA = VerificationCodeGenerator.deriveSixDigitCode(
            senderDeviceId = "dev_s",
            receiverDeviceId = "dev_r",
            senderCertFingerprintSha256 = sender.fingerprintSha256,
            receiverCertFingerprintSha256 = receiver.fingerprintSha256,
            tlsProtocol = "TLSv1.3",
            tlsCipherSuite = "TLS_AES_128_GCM_SHA256",
            clientNonce = "cn1",
            serverNonce = "sn1"
        )
        val codeB = VerificationCodeGenerator.deriveSixDigitCode(
            senderDeviceId = "dev_s",
            receiverDeviceId = "dev_r",
            senderCertFingerprintSha256 = sender.fingerprintSha256,
            receiverCertFingerprintSha256 = receiver.fingerprintSha256,
            tlsProtocol = "TLSv1.3",
            tlsCipherSuite = "TLS_AES_128_GCM_SHA256",
            clientNonce = "cn1",
            serverNonce = "sn1"
        )
        val mitmCode = VerificationCodeGenerator.deriveSixDigitCode(
            senderDeviceId = "dev_s",
            receiverDeviceId = "dev_r",
            senderCertFingerprintSha256 = sender.fingerprintSha256,
            receiverCertFingerprintSha256 = mitm.fingerprintSha256,
            tlsProtocol = "TLSv1.3",
            tlsCipherSuite = "TLS_AES_128_GCM_SHA256",
            clientNonce = "cn1",
            serverNonce = "sn1"
        )

        assertEquals(codeA, codeB)
        assertTrue(VerificationCodeGenerator.codesMatch(codeA, codeB))
        assertNotEquals(codeA, mitmCode)
        assertFalse(VerificationCodeGenerator.codesMatch(codeA, mitmCode))
    }

    @Test
    fun `TLS-bound HMAC auth proof cannot be replayed on another session or cert`() {
        val auth = SessionAuthenticator()
        val token = auth.generateSessionToken()
        val fpS = "a".repeat(64)
        val fpR = "b".repeat(64)

        val proof = auth.computeTlsBoundAuthProof(
            sessionToken = token,
            sessionId = "sess_1",
            requestId = "req_1",
            clientNonce = "cn_1",
            serverNonce = "sn_1",
            senderCertFingerprintSha256 = fpS,
            receiverCertFingerprintSha256 = fpR,
            tlsProtocol = "TLSv1.3"
        )

        assertTrue(
            auth.verifyTlsBoundAuthProof(token, "sess_1", "req_1", "cn_1", "sn_1", fpS, fpR, "TLSv1.3", proof)
        )
        // Replayed on different sessionId -> rejected
        assertFalse(
            auth.verifyTlsBoundAuthProof(token, "sess_2", "req_1", "cn_1", "sn_1", fpS, fpR, "TLSv1.3", proof)
        )
        // Replayed with different cert fingerprint -> rejected
        assertFalse(
            auth.verifyTlsBoundAuthProof(token, "sess_1", "req_1", "cn_1", "sn_1", "c".repeat(64), fpR, "TLSv1.3", proof)
        )
        // Replayed on downgraded TLS protocol -> rejected
        assertFalse(
            auth.verifyTlsBoundAuthProof(token, "sess_1", "req_1", "cn_1", "sn_1", fpS, fpR, "TLSv1.2", proof)
        )
    }

    @Test
    fun `SessionReplayGuard rejects duplicate sessionId, reused nonce pair, and out-of-order seq`() {
        val guard = SessionReplayGuard()
        assertTrue(guard.registerAndVerifyFresh("s1", "cn1", "sn1"))
        assertFalse(guard.registerAndVerifyFresh("s1", "cn2", "sn2"))
        assertFalse(guard.registerAndVerifyFresh("s2", "cn1", "sn1"))
        assertTrue(guard.registerAndVerifyFresh("s2", "cn2", "sn2"))

        assertTrue(guard.validateSequence(0L, 1L))
        assertFalse(guard.validateSequence(1L, 1L))
        assertFalse(guard.validateSequence(1L, 3L))
    }

    @Test
    fun `TLS protocol and cipher suite selectors enforce TLS 1_2+ and block weak ciphers`() {
        val selected = MutualTlsTransportConfig.selectSupportedProtocols(
            arrayOf("TLSv1", "TLSv1.1", "TLSv1.2", "TLSv1.3")
        )
        assertEquals(listOf("TLSv1.3", "TLSv1.2"), selected.toList())

        assertTrue(MutualTlsTransportConfig.isWeakCipher("TLS_RSA_WITH_NULL_SHA256"))
        assertTrue(MutualTlsTransportConfig.isWeakCipher("TLS_ECDH_anon_WITH_AES_128_CBC_SHA"))
        assertTrue(MutualTlsTransportConfig.isWeakCipher("TLS_RSA_WITH_3DES_EDE_CBC_SHA"))
        assertFalse(MutualTlsTransportConfig.isWeakCipher("TLS_AES_128_GCM_SHA256"))
        assertFalse(MutualTlsTransportConfig.isWeakCipher("TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256"))
    }
}

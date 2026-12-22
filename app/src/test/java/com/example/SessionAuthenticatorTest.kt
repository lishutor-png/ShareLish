package com.example

import com.example.core.security.SessionAuthenticator
import com.example.core.security.UnencryptedLocalTransportConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionAuthenticatorTest {

    private val authenticator = SessionAuthenticator()

    @Test
    fun `generates unique cryptographically random session tokens and nonces`() {
        val tokenA = authenticator.generateSessionToken()
        val tokenB = authenticator.generateSessionToken()
        val nonceA = authenticator.generateNonce()
        val nonceB = authenticator.generateNonce()

        assertTrue(tokenA.length >= 40)
        assertNotEquals(tokenA, tokenB)
        assertTrue(nonceA.length >= 20)
        assertNotEquals(nonceA, nonceB)
    }

    @Test
    fun `verifies matching HMAC-SHA256 proof and rejects tampered values`() {
        val token = authenticator.generateSessionToken()
        val clientNonce = authenticator.generateNonce()
        val serverNonce = authenticator.generateNonce()
        val sessionId = "sess_123456"

        val validProof = authenticator.computeAuthProof(
            sessionToken = token,
            sessionId = sessionId,
            clientNonce = clientNonce,
            serverNonce = serverNonce
        )

        assertTrue(
            authenticator.verifyAuthProof(
                expectedToken = token,
                sessionId = sessionId,
                clientNonce = clientNonce,
                serverNonce = serverNonce,
                providedProof = validProof
            )
        )
        assertFalse(
            authenticator.verifyAuthProof(
                expectedToken = "wrong_token",
                sessionId = sessionId,
                clientNonce = clientNonce,
                serverNonce = serverNonce,
                providedProof = validProof
            )
        )
        assertFalse(
            authenticator.verifyAuthProof(
                expectedToken = token,
                sessionId = "different_session",
                clientNonce = clientNonce,
                serverNonce = serverNonce,
                providedProof = validProof
            )
        )
        assertFalse(
            authenticator.verifyAuthProof(
                expectedToken = token,
                sessionId = sessionId,
                clientNonce = "tampered_nonce",
                serverNonce = serverNonce,
                providedProof = validProof
            )
        )
        assertFalse(
            authenticator.verifyAuthProof(
                expectedToken = token,
                sessionId = sessionId,
                clientNonce = clientNonce,
                serverNonce = serverNonce,
                providedProof = ""
            )
        )
    }

    @Test
    fun `produces short non-reversible fingerprint distinct from raw token`() {
        val token = authenticator.generateSessionToken()
        val fingerprint = authenticator.tokenFingerprint(token)
        assertEquals(8, fingerprint.length)
        assertNotEquals(token, fingerprint)
        assertFalse(token.contains(fingerprint))
    }

    @Test
    fun `unencrypted local transport honestly reports TLS disabled`() {
        assertFalse(UnencryptedLocalTransportConfig().isTlsEnabled)
    }
}

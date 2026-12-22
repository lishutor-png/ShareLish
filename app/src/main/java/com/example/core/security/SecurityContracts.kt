package com.example.core.security

/**
 * Security contracts prepared for Stage 2 local pairing verification and payload integrity checks.
 * Kept as clean interfaces so Stage 1 stays lightweight without dummy cryptographic claims.
 */
interface PairingTokenVerifier {
    suspend fun verifySessionToken(token: String): Boolean
}

interface PayloadChecksumCalculator {
    suspend fun computeSha256(bytes: ByteArray): String
}

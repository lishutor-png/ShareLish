package com.example.core.storage

import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * Streaming SHA-256 integrity verifier. Never loads entire files into memory.
 */
class FileIntegrityVerifier {

    fun createSha256Digest(): MessageDigest = MessageDigest.getInstance(ALGORITHM_SHA256)

    fun finalizeHex(digest: MessageDigest): String {
        val bytes = digest.digest()
        val chars = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            chars[i * 2] = HEX_CHARS[v ushr 4]
            chars[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(chars)
    }

    /**
     * Computes SHA-256 over a stream in bounded chunks.
     */
    fun computeSha256(
        inputStream: InputStream,
        bufferSizeBytes: Int = DEFAULT_BUFFER_SIZE_BYTES
    ): Pair<Long, String> {
        val digest = createSha256Digest()
        val buffer = ByteArray(bufferSizeBytes.coerceIn(MIN_BUFFER_SIZE_BYTES, MAX_BUFFER_SIZE_BYTES))
        var totalRead = 0L
        while (true) {
            val read = inputStream.read(buffer)
            if (read <= 0) break
            digest.update(buffer, 0, read)
            totalRead += read
        }
        return totalRead to finalizeHex(digest)
    }

    /**
     * Computes SHA-256 hex digest over a bounded byte-array slice for chunk-level resume verification.
     */
    fun computeChunkSha256Hex(buffer: ByteArray, offset: Int = 0, length: Int = buffer.size): String {
        val digest = createSha256Digest()
        digest.update(buffer, offset, length)
        return finalizeHex(digest)
    }

    /**
     * Constant-time comparison of expected and actual SHA-256 hex digests.
     */
    fun verifySha256Hex(expectedHex: String, actualHex: String): Boolean {
        val normalizedExpected = expectedHex.trim().lowercase()
        val normalizedActual = actualHex.trim().lowercase()
        if (normalizedExpected.length != SHA256_HEX_LENGTH ||
            normalizedActual.length != SHA256_HEX_LENGTH
        ) {
            return false
        }
        return MessageDigest.isEqual(
            normalizedExpected.toByteArray(StandardCharsets.US_ASCII),
            normalizedActual.toByteArray(StandardCharsets.US_ASCII)
        )
    }

    fun isValidSha256Hex(hex: String): Boolean {
        val trimmed = hex.trim()
        if (trimmed.length != SHA256_HEX_LENGTH) return false
        return trimmed.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
    }

    companion object {
        const val ALGORITHM_SHA256 = "SHA-256"
        const val SHA256_HEX_LENGTH = 64
        const val MIN_BUFFER_SIZE_BYTES = 4 * 1024
        const val DEFAULT_BUFFER_SIZE_BYTES = 64 * 1024
        const val MAX_BUFFER_SIZE_BYTES = 256 * 1024
        private val HEX_CHARS = "0123456789abcdef".toCharArray()
    }
}

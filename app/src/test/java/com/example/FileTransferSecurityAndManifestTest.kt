package com.example

import com.example.core.storage.FileIntegrityVerifier
import com.example.core.storage.FileNameSanitizer
import com.example.core.transfer.TransferFileEntry
import com.example.core.transfer.TransferManifest
import com.example.core.transfer.TransferManifestCodec
import java.io.ByteArrayInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class FileTransferSecurityAndManifestTest {

    private val verifier = FileIntegrityVerifier()

    @Test
    fun `blocks all path traversal variants in FileNameSanitizer`() {
        val maliciousNames = listOf(
            "../secret.txt",
            "..\\secret.txt",
            "folder/sub/file.bin",
            "C:\\Windows\\System32\\cmd.exe",
            "file\u0000.txt",
            "..",
            "."
        )
        maliciousNames.forEach { bad ->
            assertThrows("Expected rejection for: $bad", IllegalArgumentException::class.java) {
                FileNameSanitizer.validateSafeFileNameOrThrow(bad)
            }
        }
    }

    @Test
    fun `preserves Unicode file names and safely sanitizes separators`() {
        val unicodeName = "Laporan Keuangan Café — 日本語 📄.pdf"
        val sanitized = FileNameSanitizer.sanitize(unicodeName)
        assertEquals(unicodeName, sanitized)
        assertEquals(unicodeName, FileNameSanitizer.validateSafeFileNameOrThrow(sanitized))

        assertEquals("evil.txt", FileNameSanitizer.sanitize("../../evil.txt"))
        assertEquals("_CON.txt", FileNameSanitizer.sanitize("CON.txt"))
    }

    @Test
    fun `generates sequential duplicate-safe names`() {
        val existing = setOf("foto.jpg", "foto (1).jpg", "foto (2).jpg")
        val next = FileNameSanitizer.nextDuplicateName("foto.jpg") { it in existing }
        assertEquals("foto (3).jpg", next)

        val unique = FileNameSanitizer.nextDuplicateName("baru.txt") { it in existing }
        assertEquals("baru.txt", unique)
    }

    @Test
    fun `truncates overly long file name while preserving extension and UTF-8 bounds`() {
        val longName = "a".repeat(250) + ".tar.gz"
        val sanitized = FileNameSanitizer.sanitize(longName)
        assertTrue(sanitized.length <= FileNameSanitizer.MAX_FILENAME_LENGTH)
        assertTrue(sanitized.toByteArray(Charsets.UTF_8).size <= FileNameSanitizer.MAX_FILENAME_UTF8_BYTES)
        assertTrue(sanitized.endsWith(".gz"))
    }

    @Test
    fun `computes and verifies streaming SHA-256 accurately`() {
        val payload = "ShareLish real streaming integrity verification!".toByteArray(Charsets.UTF_8)
        val (bytesRead, digestHex) = verifier.computeSha256(ByteArrayInputStream(payload))
        assertEquals(payload.size.toLong(), bytesRead)
        assertTrue(verifier.isValidSha256Hex(digestHex))
        assertTrue(verifier.verifySha256Hex(digestHex.uppercase(), digestHex))
        assertFalse(verifier.verifySha256Hex("0".repeat(64), digestHex))
    }

    @Test
    fun `encodes and decodes valid TransferManifest and rejects unsafe entries`() {
        val manifest = TransferManifest(
            transferId = "tr_001",
            sessionId = "sess_001",
            files = listOf(
                TransferFileEntry("f1", "Catatan — Café.txt", 1024L, "text/plain"),
                TransferFileEntry("f2", "kosong.bin", 0L, "application/octet-stream")
            )
        )
        val encoded = TransferManifestCodec.encode(manifest)
        val decoded = TransferManifestCodec.decode(encoded)
        assertEquals(manifest, decoded)

        // Path traversal rejected
        val badPathManifest = manifest.copy(
            files = listOf(TransferFileEntry("f1", "../escape.txt", 10L, "text/plain"))
        )
        assertTrue(TransferManifestCodec.validate(badPathManifest).isFailure)

        // Duplicate fileId rejected
        val dupIdManifest = manifest.copy(
            files = listOf(
                TransferFileEntry("same", "a.txt", 10L, "text/plain"),
                TransferFileEntry("same", "b.txt", 10L, "text/plain")
            )
        )
        assertTrue(TransferManifestCodec.validate(dupIdManifest).isFailure)

        // Negative size rejected
        val negSizeManifest = manifest.copy(
            files = listOf(TransferFileEntry("f1", "a.txt", -1L, "text/plain"))
        )
        assertTrue(TransferManifestCodec.validate(negSizeManifest).isFailure)

        // Empty list rejected
        assertTrue(TransferManifestCodec.validate(manifest.copy(files = emptyList())).isFailure)
    }
}

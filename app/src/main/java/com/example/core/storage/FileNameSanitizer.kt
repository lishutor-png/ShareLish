package com.example.core.storage

import java.text.Normalizer

/**
 * Sanitizes untrusted peer-provided file names to strictly prevent path traversal,
 * null-byte/control-char injection, reserved names, and excessive length while preserving Unicode.
 */
object FileNameSanitizer {
    const val MAX_FILENAME_LENGTH = 180
    const val MAX_FILENAME_UTF8_BYTES = 240
    private const val FALLBACK_NAME = "file_diterima"

    private val CONTROL_CHARS = Regex("[\\u0000-\\u001F\\u007F]")
    private val INVALID_FS_CHARS = Regex("[<>:\"/\\\\|?*]")
    private val WINDOWS_RESERVED = Regex("^(?i)(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(\\..*)?$")

    /**
     * Returns true if the raw name contains path traversal or path separator indicators.
     */
    fun containsPathTraversal(rawName: String): Boolean {
        if (rawName.contains("..") ||
            rawName.contains('/') ||
            rawName.contains('\\') ||
            rawName.contains('\u0000')
        ) {
            return true
        }
        // Reject Windows drive-letter prefixes like "C:"
        if (rawName.length >= 2 && rawName[0].isLetter() && rawName[1] == ':') {
            return true
        }
        return false
    }

    /**
     * Strictly validates a file name received over the network.
     * Throws [IllegalArgumentException] on unsafe names (path traversal, separators, empty, too long).
     */
    fun validateSafeFileNameOrThrow(rawName: String): String {
        val trimmed = rawName.trim()
        require(trimmed.isNotEmpty()) { "Nama file tidak boleh kosong." }
        require(!containsPathTraversal(trimmed)) { "Nama file mengandung pola path traversal tidak aman." }
        require(trimmed != "." && trimmed != "..") { "Nama file tidak valid." }
        require(!CONTROL_CHARS.containsMatchIn(trimmed)) { "Nama file mengandung karakter kontrol tidak valid." }
        require(trimmed.length <= MAX_FILENAME_LENGTH) { "Nama file melebihi batas panjang $MAX_FILENAME_LENGTH karakter." }
        require(trimmed.toByteArray(Charsets.UTF_8).size <= MAX_FILENAME_UTF8_BYTES) {
            "Nama file melebihi batas byte UTF-8."
        }
        return trimmed
    }

    /**
     * Sanitizes a display/source file name into a safe single-segment file name preserving Unicode.
     */
    fun sanitize(rawName: String): String {
        val normalized = Normalizer.normalize(rawName, Normalizer.Form.NFC)
        val noControl = CONTROL_CHARS.replace(normalized, "")
        // Strip any directory prefix if a provider returned a path-like display name
        val baseSegment = noControl.substringAfterLast('/').substringAfterLast('\\')
        var cleaned = INVALID_FS_CHARS.replace(baseSegment, "_")
            .replace("..", "_")
            .trim()
            .trimEnd('.', ' ')

        if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") {
            return FALLBACK_NAME
        }
        if (WINDOWS_RESERVED.matches(cleaned)) {
            cleaned = "_$cleaned"
        }

        return truncatePreservingExtension(cleaned, MAX_FILENAME_LENGTH, MAX_FILENAME_UTF8_BYTES)
    }

    /**
     * Produces a unique duplicate-safe name using "name (n).ext" without exceeding byte limits.
     */
    fun nextDuplicateName(baseSafeName: String, exists: (String) -> Boolean): String {
        if (!exists(baseSafeName)) return baseSafeName

        val dotIndex = baseSafeName.lastIndexOf('.').takeIf { it > 0 }
        val stem = if (dotIndex != null) baseSafeName.substring(0, dotIndex) else baseSafeName
        val ext = if (dotIndex != null) baseSafeName.substring(dotIndex) else ""

        var counter = 1
        while (counter <= 10_000) {
            val suffix = " ($counter)"
            val candidateStemLimit = (MAX_FILENAME_LENGTH - suffix.length - ext.length).coerceAtLeast(1)
            val truncatedStem = stem.take(candidateStemLimit).trimEnd()
            val candidate = "$truncatedStem$suffix$ext"
            val utf8SafeCandidate = truncatePreservingExtension(
                candidate,
                MAX_FILENAME_LENGTH,
                MAX_FILENAME_UTF8_BYTES
            )
            if (!exists(utf8SafeCandidate)) {
                return utf8SafeCandidate
            }
            counter++
        }
        return "${System.currentTimeMillis()}_$FALLBACK_NAME$ext"
    }

    private fun truncatePreservingExtension(name: String, maxChars: Int, maxUtf8Bytes: Int): String {
        if (name.length <= maxChars && name.toByteArray(Charsets.UTF_8).size <= maxUtf8Bytes) {
            return name
        }
        val dotIndex = name.lastIndexOf('.').takeIf { it > 0 && name.length - it <= 16 }
        val ext = if (dotIndex != null) name.substring(dotIndex) else ""
        val stem = if (dotIndex != null) name.substring(0, dotIndex) else name

        val sb = StringBuilder()
        var currentBytes = ext.toByteArray(Charsets.UTF_8).size
        val maxStemChars = (maxChars - ext.length).coerceAtLeast(1)
        var i = 0
        while (i < stem.length && sb.length < maxStemChars) {
            val codePoint = stem.codePointAt(i)
            val charCount = Character.charCount(codePoint)
            val chunk = stem.substring(i, i + charCount)
            val chunkBytes = chunk.toByteArray(Charsets.UTF_8).size
            if (currentBytes + chunkBytes > maxUtf8Bytes) break
            sb.append(chunk)
            currentBytes += chunkBytes
            i += charCount
        }
        val result = sb.toString().trimEnd('.', ' ') + ext
        return result.ifBlank { FALLBACK_NAME }
    }
}

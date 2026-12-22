package com.example.core.transfer

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.charset.StandardCharsets
import java.util.Locale

enum class FolderEntryType {
    FILE,
    DIRECTORY
}

/**
 * Single validated file or directory entry inside a [FolderTransferManifest].
 * [relativePath] is ALWAYS forward-slash normalized, relative, and traversal-free.
 */
data class FolderManifestEntry(
    val entryId: String,
    val relativePath: String,
    val type: FolderEntryType,
    val sizeBytes: Long = 0L,
    val mimeType: String = if (type == FolderEntryType.DIRECTORY) MIME_DIRECTORY else DEFAULT_MIME_TYPE,
    val sourceRef: String = "",
    val sourceLastModifiedMillis: Long = 0L,
    val sha256Fingerprint: String = ""
) {
    companion object {
        const val MIME_DIRECTORY = "vnd.android.document/directory"
        const val DEFAULT_MIME_TYPE = "application/octet-stream"
    }
}

/**
 * Immutable summary of a folder scan shown to the user BEFORE any network transfer begins.
 */
data class FolderScanSummary(
    val rootUri: String,
    val rootFolderName: String,
    val entries: List<FolderManifestEntry>,
    val fileCount: Int,
    val directoryCount: Int,
    val totalSizeBytes: Long,
    val unreadableCount: Int = 0,
    val unreadableSampleNames: List<String> = emptyList(),
    val skippedUnsupportedCount: Int = 0
) {
    val hasUnreadableItems: Boolean get() = unreadableCount > 0
}

/**
 * Structured, validated folder manifest for Stage 5B transfers.
 * Receivers MUST independently validate this via [FolderPathValidator.validateManifest]
 * even when received over an authenticated mutual-TLS connection.
 */
data class FolderTransferManifest(
    val transferId: String,
    val rootFolderName: String,
    val entries: List<FolderManifestEntry>,
    val createdAtMillis: Long = System.currentTimeMillis(),
    val unreadableCount: Int = 0,
    val version: Int = MANIFEST_VERSION
) {
    val fileEntries: List<FolderManifestEntry>
        get() = entries.filter { it.type == FolderEntryType.FILE }

    val directoryEntries: List<FolderManifestEntry>
        get() = entries.filter { it.type == FolderEntryType.DIRECTORY }

    val totalFileCount: Int get() = fileEntries.size
    val totalDirectoryCount: Int get() = directoryEntries.size
    val totalSizeBytes: Long get() = fileEntries.sumOf { it.sizeBytes.coerceAtLeast(0L) }

    companion object {
        const val MANIFEST_VERSION = 1
    }
}

enum class ManifestValidationErrorCode {
    INVALID_TRANSFER_ID,
    INVALID_ROOT_NAME,
    UNSUPPORTED_VERSION,
    TOO_MANY_ENTRIES,
    TOO_MANY_SMALL_FILES,
    EMPTY_PATH,
    ABSOLUTE_PATH,
    PATH_TRAVERSAL,
    INVALID_CHARACTER,
    SEGMENT_TOO_LONG,
    PATH_TOO_LONG,
    DEPTH_EXCEEDED,
    DUPLICATE_ENTRY_ID,
    DUPLICATE_PATH,
    NORMALIZATION_COLLISION,
    TYPE_CONFLICT,
    INVALID_SIZE,
    TOTAL_SIZE_EXCEEDED,
    INVALID_FINGERPRINT
}

class FolderManifestValidationException(
    val errorCode: ManifestValidationErrorCode,
    message: String
) : IllegalArgumentException(message)

/**
 * Strict path & resource-exhaustion validator shared by sender and receiver.
 * Never trusts remote manifests blindly, even inside mutual TLS.
 */
object FolderPathValidator {
    const val MAX_ENTRIES = 2_000
    const val MAX_SMALL_FILE_COUNT = 1_500
    const val SMALL_FILE_THRESHOLD_BYTES = 16L * 1024L
    const val MAX_DEPTH = 12
    const val MAX_SEGMENT_LENGTH = 180
    const val MAX_PATH_LENGTH = 512
    const val MAX_FILE_BYTES = 10L * 1024L * 1024L * 1024L // 10 GiB
    const val MAX_TOTAL_BYTES = 50L * 1024L * 1024L * 1024L // 50 GiB

    private val driveLetterRegex = Regex("^[A-Za-z]:")
    private val forbiddenChars = setOf('<', '>', ':', '"', '|', '?', '*')
    private val sha256HexRegex = Regex("^[0-9a-fA-F]{64}$")
    private val safeIdRegex = Regex("^[A-Za-z0-9_.-]{1,64}$")

    /**
     * Sanitizes a single folder or root name strictly for local creation.
     */
    fun sanitizeRootFolderName(raw: String): String {
        val cleaned = raw
            .replace('\\', '_')
            .replace('/', '_')
            .filter { ch -> ch >= ' ' && ch != '\u007F' && ch !in forbiddenChars }
            .trim()
            .trim('.')
            .take(MAX_SEGMENT_LENGTH)
        return when {
            cleaned.isBlank() || cleaned == "." || cleaned == ".." -> "ShareLish_Folder"
            else -> cleaned
        }
    }

    /**
     * Normalizes path separators (`\` -> `/`) and strictly validates every segment.
     * Throws [FolderManifestValidationException] on any absolute, traversal, empty,
     * illegal-character, length, or depth violation.
     */
    fun normalizeAndValidateRelativePath(
        rawPath: String,
        maxDepth: Int = MAX_DEPTH,
        maxPathLength: Int = MAX_PATH_LENGTH,
        maxSegmentLength: Int = MAX_SEGMENT_LENGTH
    ): String {
        if (rawPath.isBlank()) {
            throw FolderManifestValidationException(
                ManifestValidationErrorCode.EMPTY_PATH,
                "Path relatif tidak boleh kosong."
            )
        }
        if (rawPath.any { it < ' ' || it == '\u007F' }) {
            throw FolderManifestValidationException(
                ManifestValidationErrorCode.INVALID_CHARACTER,
                "Path mengandung karakter kontrol yang tidak valid."
            )
        }

        val slashNormalized = rawPath.replace('\\', '/')
        if (slashNormalized.startsWith("/") || driveLetterRegex.containsMatchIn(slashNormalized)) {
            throw FolderManifestValidationException(
                ManifestValidationErrorCode.ABSOLUTE_PATH,
                "Absolute path ditolak demi keamanan."
            )
        }

        val rawSegments = slashNormalized.split('/')
        if (rawSegments.any { it.isEmpty() }) {
            // Reject leading/double/trailing empty segments (except normalized trailing slash on dir handled by caller)
            throw FolderManifestValidationException(
                ManifestValidationErrorCode.EMPTY_PATH,
                "Path mengandung segmen kosong yang tidak valid."
            )
        }
        if (rawSegments.size > maxDepth) {
            throw FolderManifestValidationException(
                ManifestValidationErrorCode.DEPTH_EXCEEDED,
                "Kedalaman subfolder melebihi batas ($maxDepth)."
            )
        }

        val validatedSegments = rawSegments.map { seg ->
            if (seg == "." || seg == "..") {
                throw FolderManifestValidationException(
                    ManifestValidationErrorCode.PATH_TRAVERSAL,
                    "Path traversal ('..'/'.') ditolak demi keamanan."
                )
            }
            if (seg.length > maxSegmentLength) {
                throw FolderManifestValidationException(
                    ManifestValidationErrorCode.SEGMENT_TOO_LONG,
                    "Nama file atau folder melebihi batas ($maxSegmentLength karakter)."
                )
            }
            if (seg.any { it in forbiddenChars } || seg.endsWith(' ') || seg.endsWith('.')) {
                throw FolderManifestValidationException(
                    ManifestValidationErrorCode.INVALID_CHARACTER,
                    "Nama file atau folder mengandung karakter atau akhiran tidak valid."
                )
            }
            seg
        }

        val normalized = validatedSegments.joinToString("/")
        if (normalized.length > maxPathLength) {
            throw FolderManifestValidationException(
                ManifestValidationErrorCode.PATH_TOO_LONG,
                "Panjang path relatif melebihi batas ($maxPathLength karakter)."
            )
        }
        return normalized
    }

    /**
     * Validates an entire [FolderTransferManifest] for structural integrity, uniqueness,
     * normalization/case collisions, file-vs-directory conflicts, and resource limits.
     */
    fun validateManifest(
        manifest: FolderTransferManifest,
        maxEntries: Int = MAX_ENTRIES,
        maxDepth: Int = MAX_DEPTH,
        maxSmallFiles: Int = MAX_SMALL_FILE_COUNT,
        maxFileBytes: Long = MAX_FILE_BYTES,
        maxTotalBytes: Long = MAX_TOTAL_BYTES
    ): Result<FolderTransferManifest> = runCatching {
        if (!safeIdRegex.matches(manifest.transferId)) {
            throw FolderManifestValidationException(
                ManifestValidationErrorCode.INVALID_TRANSFER_ID,
                "ID transfer folder tidak valid."
            )
        }
        if (manifest.version != FolderTransferManifest.MANIFEST_VERSION) {
            throw FolderManifestValidationException(
                ManifestValidationErrorCode.UNSUPPORTED_VERSION,
                "Versi manifest folder tidak didukung: ${manifest.version}."
            )
        }
        val cleanRoot = manifest.rootFolderName.trim()
        if (cleanRoot.isEmpty() || cleanRoot == "." || cleanRoot == ".." ||
            cleanRoot.contains('/') || cleanRoot.contains('\\') ||
            cleanRoot.any { it < ' ' || it == '\u007F' || it in forbiddenChars } ||
            cleanRoot.length > MAX_SEGMENT_LENGTH
        ) {
            throw FolderManifestValidationException(
                ManifestValidationErrorCode.INVALID_ROOT_NAME,
                "Nama folder utama tidak valid."
            )
        }
        if (manifest.entries.size > maxEntries) {
            throw FolderManifestValidationException(
                ManifestValidationErrorCode.TOO_MANY_ENTRIES,
                "Jumlah item folder (${manifest.entries.size}) melebihi batas maksimum ($maxEntries)."
            )
        }

        val seenEntryIds = HashSet<String>(manifest.entries.size)
        val seenExactPaths = HashSet<String>(manifest.entries.size)
        val seenFoldedPaths = HashMap<String, String>(manifest.entries.size)
        val entryTypeByFoldedPath = HashMap<String, FolderEntryType>(manifest.entries.size)

        var totalBytes = 0L
        var smallFileCount = 0
        val normalizedEntries = ArrayList<FolderManifestEntry>(manifest.entries.size)

        for (entry in manifest.entries) {
            if (!safeIdRegex.matches(entry.entryId) || !seenEntryIds.add(entry.entryId)) {
                throw FolderManifestValidationException(
                    ManifestValidationErrorCode.DUPLICATE_ENTRY_ID,
                    "ID item folder tidak valid atau duplikat: ${entry.entryId}."
                )
            }
            val normalizedPath = normalizeAndValidateRelativePath(
                rawPath = entry.relativePath,
                maxDepth = maxDepth
            )
            if (!seenExactPaths.add(normalizedPath)) {
                throw FolderManifestValidationException(
                    ManifestValidationErrorCode.DUPLICATE_PATH,
                    "Duplicate relative path terdeteksi: $normalizedPath."
                )
            }
            val folded = normalizedPath.lowercase(Locale.ROOT)
            val existingExact = seenFoldedPaths.put(folded, normalizedPath)
            if (existingExact != null && existingExact != normalizedPath) {
                throw FolderManifestValidationException(
                    ManifestValidationErrorCode.NORMALIZATION_COLLISION,
                    "Tabrakan nama setelah normalisasi antara '$existingExact' dan '$normalizedPath'."
                )
            }
            entryTypeByFoldedPath[folded] = entry.type

            if (entry.type == FolderEntryType.DIRECTORY) {
                if (entry.sizeBytes < 0L) {
                    throw FolderManifestValidationException(
                        ManifestValidationErrorCode.INVALID_SIZE,
                        "Ukuran direktori tidak valid."
                    )
                }
            } else {
                if (entry.sizeBytes < 0L || entry.sizeBytes > maxFileBytes) {
                    throw FolderManifestValidationException(
                        ManifestValidationErrorCode.INVALID_SIZE,
                        "Ukuran file '${normalizedPath}' melebihi batas atau negatif."
                    )
                }
                if (totalBytes > Long.MAX_VALUE - entry.sizeBytes) {
                    throw FolderManifestValidationException(
                        ManifestValidationErrorCode.TOTAL_SIZE_EXCEEDED,
                        "Total ukuran folder melampaui batas aman."
                    )
                }
                totalBytes += entry.sizeBytes
                if (totalBytes > maxTotalBytes) {
                    throw FolderManifestValidationException(
                        ManifestValidationErrorCode.TOTAL_SIZE_EXCEEDED,
                        "Total ukuran folder melebihi batas maksimum."
                    )
                }
                if (entry.sizeBytes < SMALL_FILE_THRESHOLD_BYTES) {
                    smallFileCount++
                    if (smallFileCount > maxSmallFiles) {
                        throw FolderManifestValidationException(
                            ManifestValidationErrorCode.TOO_MANY_SMALL_FILES,
                            "Jumlah file kecil melebihi batas aman ($maxSmallFiles)."
                        )
                    }
                }
                if (entry.sha256Fingerprint.isNotEmpty() && !sha256HexRegex.matches(entry.sha256Fingerprint)) {
                    throw FolderManifestValidationException(
                        ManifestValidationErrorCode.INVALID_FINGERPRINT,
                        "Format fingerprint SHA-256 tidak valid."
                    )
                }
            }

            normalizedEntries.add(
                entry.copy(
                    relativePath = normalizedPath,
                    sizeBytes = if (entry.type == FolderEntryType.DIRECTORY) 0L else entry.sizeBytes,
                    sha256Fingerprint = entry.sha256Fingerprint.lowercase(Locale.ROOT)
                )
            )
        }

        // Prevent ancestor FILE colliding with descendant FILE/DIRECTORY (e.g., file "a" and "a/b.txt")
        for (entry in normalizedEntries) {
            val segments = entry.relativePath.split('/')
            for (i in 1 until segments.size) {
                val ancestorFolded = segments.subList(0, i).joinToString("/").lowercase(Locale.ROOT)
                val ancestorType = entryTypeByFoldedPath[ancestorFolded]
                if (ancestorType == FolderEntryType.FILE) {
                    throw FolderManifestValidationException(
                        ManifestValidationErrorCode.TYPE_CONFLICT,
                        "Konflik tipe: '${segments.subList(0, i).joinToString("/")}' tidak boleh sekaligus file dan direktori."
                    )
                }
            }
        }

        manifest.copy(
            rootFolderName = cleanRoot,
            entries = normalizedEntries
        )
    }
}

/**
 * Compact length-prefixed binary codec for [FolderTransferManifest].
 * Uses magic "SLFM" and version checks; strips local sourceRef on wire serialization.
 */
object FolderManifestCodec {
    private const val MAGIC = 0x534C464D // "SLFM"
    private const val MAX_ENCODED_BYTES = 1024 * 1024 // 1 MiB cap against DoS

    fun encode(manifest: FolderTransferManifest, includeSourceRefs: Boolean = false): ByteArray {
        val baos = ByteArrayOutputStream()
        val dos = DataOutputStream(baos)
        dos.writeInt(MAGIC)
        dos.writeInt(manifest.version)
        writeStr(dos, manifest.transferId)
        writeStr(dos, manifest.rootFolderName)
        dos.writeLong(manifest.createdAtMillis)
        dos.writeInt(manifest.unreadableCount)
        dos.writeInt(manifest.entries.size)
        for (e in manifest.entries) {
            writeStr(dos, e.entryId)
            writeStr(dos, e.relativePath)
            dos.writeByte(if (e.type == FolderEntryType.DIRECTORY) 1 else 0)
            dos.writeLong(e.sizeBytes)
            writeStr(dos, e.mimeType)
            writeStr(dos, if (includeSourceRefs) e.sourceRef else "")
            dos.writeLong(e.sourceLastModifiedMillis)
            writeStr(dos, e.sha256Fingerprint)
        }
        dos.flush()
        val bytes = baos.toByteArray()
        require(bytes.size <= MAX_ENCODED_BYTES) { "Ukuran manifest folder melebihi batas aman." }
        return bytes
    }

    fun decode(bytes: ByteArray): Result<FolderTransferManifest> = runCatching {
        require(bytes.size in 16..MAX_ENCODED_BYTES) { "Ukuran manifest folder tidak valid." }
        val dis = DataInputStream(ByteArrayInputStream(bytes))
        val magic = dis.readInt()
        require(magic == MAGIC) { "Header manifest folder tidak valid." }
        val version = dis.readInt()
        val transferId = readStr(dis, 128)
        val rootName = readStr(dis, 512)
        val createdAt = dis.readLong()
        val unreadableCount = dis.readInt().coerceAtLeast(0)
        val entryCount = dis.readInt()
        require(entryCount in 0..FolderPathValidator.MAX_ENTRIES) {
            "Jumlah entri manifest folder melebihi batas."
        }
        val entries = ArrayList<FolderManifestEntry>(entryCount)
        repeat(entryCount) {
            val entryId = readStr(dis, 128)
            val relativePath = readStr(dis, 1024)
            val typeByte = dis.readByte().toInt()
            val type = when (typeByte) {
                0 -> FolderEntryType.FILE
                1 -> FolderEntryType.DIRECTORY
                else -> error("Tipe entri manifest folder tidak dikenal: $typeByte")
            }
            val sizeBytes = dis.readLong()
            val mimeType = readStr(dis, 256)
            val sourceRef = readStr(dis, 1024)
            val lastMod = dis.readLong()
            val sha = readStr(dis, 128)
            entries.add(
                FolderManifestEntry(
                    entryId = entryId,
                    relativePath = relativePath,
                    type = type,
                    sizeBytes = sizeBytes,
                    mimeType = mimeType,
                    sourceRef = sourceRef,
                    sourceLastModifiedMillis = lastMod,
                    sha256Fingerprint = sha
                )
            )
        }
        val raw = FolderTransferManifest(
            transferId = transferId,
            rootFolderName = rootName,
            entries = entries,
            createdAtMillis = createdAt,
            unreadableCount = unreadableCount,
            version = version
        )
        FolderPathValidator.validateManifest(raw).getOrThrow()
    }

    private fun writeStr(dos: DataOutputStream, value: String) {
        val bytes = value.toByteArray(StandardCharsets.UTF_8)
        require(bytes.size <= 4096) { "Field manifest melebihi batas panjang." }
        dos.writeInt(bytes.size)
        dos.write(bytes)
    }

    private fun readStr(dis: DataInputStream, maxBytes: Int): String {
        val len = dis.readInt()
        require(len in 0..maxBytes) { "Panjang field manifest tidak valid: $len" }
        val buf = ByteArray(len)
        dis.readFully(buf)
        return String(buf, StandardCharsets.UTF_8)
    }
}

package com.example.core.transfer

import com.example.core.storage.FileIntegrityVerifier
import com.example.core.storage.FileNameSanitizer
import com.example.domain.model.TransferDirection
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.nio.charset.StandardCharsets
import java.util.Base64

const val RESUME_METADATA_VERSION: Int = 1
const val JOURNAL_FORMAT_VERSION_V1: Int = 1
const val JOURNAL_FORMAT_VERSION_V2: Int = 2
const val RESUME_CAPABILITY_NAME: String = "sharelish_resume_v1"

/**
 * Explicit lifecycle status for resumable transfers (Stage 4B/4C).
 */
enum class TransferResumeStatus {
    ACTIVE,
    WAITING_RECONNECT,
    CHECKING_FILES,
    VERIFYING_CHUNKS,
    RESUMING,
    VERIFYING_FINAL,
    COMPLETED,
    INVALID,
    FAILED,
    CANCELLED
}

/**
 * Error codes specific to resume validation, handshake, storage, and compatibility.
 */
enum class ResumeErrorCode {
    UNSUPPORTED_BY_PEER,
    CAPABILITY_NOT_NEGOTIATED,
    JOURNAL_MISSING_OR_CORRUPT,
    SOURCE_UNAVAILABLE,
    SOURCE_PERMISSION_REVOKED,
    SOURCE_CHANGED,
    SOURCE_UNVERIFIABLE,
    STAGING_MISSING,
    STAGING_CORRUPTED,
    STAGING_SIZE_EXCEEDED,
    METADATA_MISMATCH,
    PEER_CERTIFICATE_CHANGED,
    INVALID_AUTHORIZATION,
    REPLAY_DETECTED,
    REJECTED_BY_PEER,
    FINAL_SHA256_MISMATCH,
    INSUFFICIENT_STORAGE,
    COMMIT_FAILED,
    MEDIACOMMIT_FAILED,
    CANCELLED,
    DISCONNECTED,
    IO_ERROR
}

/**
 * Per-file durable resume metadata.
 * Contains NO secrets, NO session tokens, NO private keys, and NO raw IP/port.
 * [sourceRef] is stored strictly locally on the sender and never transmitted over the network.
 */
data class ResumableFileMetadata(
    val fileId: String,
    val sanitizedFileName: String,
    val sourceRef: String = "",
    val sizeBytes: Long,
    val mimeType: String = "application/octet-stream",
    val chunkSizeBytes: Int,
    val totalChunkCount: Int,
    val verifiedBytes: Long = 0L,
    val verifiedChunkHashes: List<String> = emptyList(),
    val sourceFingerprintSha256: String = "",
    val isCompletedAndCommitted: Boolean = false,
    val savedDisplayName: String = sanitizedFileName,
    val sourceLastModifiedMillis: Long = 0L
) {
    val isChunkIndexValid: Boolean
        get() = chunkSizeBytes >= TransferConfig.MIN_CHUNK_SIZE_BYTES &&
            chunkSizeBytes <= TransferConfig.MAX_CHUNK_SIZE_BYTES &&
            totalChunkCount == computeChunkCount(sizeBytes, chunkSizeBytes) &&
            verifiedBytes in 0L..sizeBytes &&
            verifiedChunkHashes.size <= totalChunkCount

    companion object {
        fun computeChunkCount(sizeBytes: Long, chunkSizeBytes: Int): Int {
            if (sizeBytes <= 0L) return 0
            val cs = chunkSizeBytes.coerceAtLeast(1).toLong()
            return ((sizeBytes + cs - 1L) / cs).toInt()
        }
    }
}

/**
 * Capability negotiation contract ensuring resume frames are NEVER sent to legacy peers.
 */
data class ResumeCapabilities(
    val supportsChunkResume: Boolean = false,
    val resumeMetadataVersion: Int = 0
) {
    companion object {
        val LOCAL_SUPPORTED = ResumeCapabilities(
            supportsChunkResume = true,
            resumeMetadataVersion = RESUME_METADATA_VERSION
        )
        val LEGACY_UNSUPPORTED = ResumeCapabilities(
            supportsChunkResume = false,
            resumeMetadataVersion = 0
        )

        fun isNegotiated(local: ResumeCapabilities, remote: ResumeCapabilities): Boolean {
            return local.supportsChunkResume &&
                remote.supportsChunkResume &&
                local.resumeMetadataVersion == RESUME_METADATA_VERSION &&
                remote.resumeMetadataVersion == RESUME_METADATA_VERSION
        }
    }
}

/**
 * Result of streaming chunk verification over a staged `.part` file.
 */
data class StagingVerificationResult(
    val exists: Boolean,
    val actualSizeBytes: Long,
    val exceedsExpectedSize: Boolean,
    val validChunkIndices: Set<Int>,
    val corruptedChunkIndices: Set<Int>,
    val verifiedBytes: Long
) {
    val isUsable: Boolean
        get() = exists && !exceedsExpectedSize
}

/**
 * Diagnostic result returned by [ResumeJournalCodec.decodeBytesWithDiagnostics].
 */
sealed interface JournalDecodeResult {
    data class Success(
        val journal: ActiveTransferJournal,
        val migratedFromVersion: Int? = null
    ) : JournalDecodeResult

    data object Empty : JournalDecodeResult
    data class Corrupted(val reason: String) : JournalDecodeResult
}

/**
 * Length-prefixed binary codec persisting [ActiveTransferJournal] safely in DataStore or atomic files.
 *
 * Format v2 (Stage 4C):
 * - Header: `MAGIC` (4B `"SLRJ"`) + `formatVersion = 2` (4B)
 * - Body: length-prefixed journal fields (`resumeMetadataVersion` remains 1 for wire compatibility)
 * - Trailer: 32-byte raw SHA-256 digest covering Header + Body, verified in constant time.
 *
 * Backward compatibility:
 * - Safely migrates legacy v1 journals (no trailer) after strict field & bounds validation,
 *   normalizing status to `WAITING_RECONNECT` so chunks are ALWAYS re-verified on disk before resume.
 * - Rejects corrupted, truncated, tampered, oversized, or unknown-version payloads cleanly.
 */
object ResumeJournalCodec {
    private const val MAGIC = 0x534C524A // "SLRJ" (ShareLish Resume Journal)
    private const val SHA256_TRAILER_BYTES = 32
    private const val MAX_FILES = TransferManifestCodec.MAX_FILES_PER_TRANSFER
    private const val MAX_ENCODED_BYTES = 2 * 1024 * 1024 // 2 MiB hard safety cap
    private val shaVerifier = FileIntegrityVerifier()

    fun encodeToBase64(journal: ActiveTransferJournal): String {
        return Base64.getEncoder().encodeToString(encodeBytes(journal))
    }

    fun encodeBytes(journal: ActiveTransferJournal): ByteArray {
        val bodyBytes = serializePayload(journal, formatVersion = JOURNAL_FORMAT_VERSION_V2)
        val digest = shaVerifier.createSha256Digest()
        digest.update(bodyBytes)
        val trailer = digest.digest()
        val combined = ByteArray(bodyBytes.size + trailer.size)
        System.arraycopy(bodyBytes, 0, combined, 0, bodyBytes.size)
        System.arraycopy(trailer, 0, combined, bodyBytes.size, trailer.size)
        require(combined.size <= MAX_ENCODED_BYTES) { "Journal resume melebihi batas ukuran." }
        return combined
    }

    /**
     * Encodes in legacy v1 format (without SHA-256 trailer) strictly for migration unit tests.
     */
    internal fun encodeLegacyV1Bytes(journal: ActiveTransferJournal): ByteArray {
        return serializePayload(journal, formatVersion = JOURNAL_FORMAT_VERSION_V1)
    }

    private fun serializePayload(journal: ActiveTransferJournal, formatVersion: Int): ByteArray {
        val baos = ByteArrayOutputStream()
        val dos = DataOutputStream(baos)
        dos.writeInt(MAGIC)
        dos.writeInt(formatVersion)
        writeStr(dos, journal.transferId)
        writeStr(dos, journal.peerName)
        writeStr(dos, journal.direction.name)
        writeStr(dos, journal.currentFileName)
        dos.writeInt(journal.completedFileCount)
        dos.writeInt(journal.totalFileCount)
        dos.writeLong(journal.totalBytes)
        dos.writeLong(journal.totalBytesTransferred)
        dos.writeLong(journal.startedAtMillis)
        dos.writeLong(journal.lastUpdatedAtMillis)
        writeStr(dos, journal.senderDeviceId)
        writeStr(dos, journal.receiverDeviceId)
        dos.writeInt(journal.chunkSizeBytes)
        writeStr(dos, journal.status.name)
        writeStr(dos, journal.peerCertFingerprintSha256)
        dos.writeInt(journal.files.size)
        for (f in journal.files) {
            writeStr(dos, f.fileId)
            writeStr(dos, f.sanitizedFileName)
            writeStr(dos, f.sourceRef)
            dos.writeLong(f.sizeBytes)
            writeStr(dos, f.mimeType)
            dos.writeInt(f.chunkSizeBytes)
            dos.writeInt(f.totalChunkCount)
            dos.writeLong(f.verifiedBytes)
            writeStr(dos, f.sourceFingerprintSha256)
            dos.writeBoolean(f.isCompletedAndCommitted)
            writeStr(dos, f.savedDisplayName)
            dos.writeLong(f.sourceLastModifiedMillis)
            dos.writeInt(f.verifiedChunkHashes.size)
            for (h in f.verifiedChunkHashes) {
                writeStr(dos, h)
            }
        }
        dos.flush()
        val bytes = baos.toByteArray()
        require(bytes.size <= MAX_ENCODED_BYTES) { "Journal resume melebihi batas ukuran." }
        return bytes
    }

    fun decodeFromBase64(encoded: String): ActiveTransferJournal? {
        return when (val res = decodeFromBase64WithDiagnostics(encoded)) {
            is JournalDecodeResult.Success -> res.journal
            else -> null
        }
    }

    fun decodeFromBase64WithDiagnostics(encoded: String): JournalDecodeResult {
        if (encoded.isBlank()) return JournalDecodeResult.Empty
        val bytes = runCatching { Base64.getDecoder().decode(encoded) }
            .getOrElse { return JournalDecodeResult.Corrupted("Format Base64 jurnal rusak.") }
        return decodeBytesWithDiagnostics(bytes)
    }

    fun decodeBytes(bytes: ByteArray): ActiveTransferJournal? {
        return when (val res = decodeBytesWithDiagnostics(bytes)) {
            is JournalDecodeResult.Success -> res.journal
            else -> null
        }
    }

    fun decodeBytesWithDiagnostics(bytes: ByteArray): JournalDecodeResult {
        if (bytes.isEmpty()) return JournalDecodeResult.Empty
        if (bytes.size > MAX_ENCODED_BYTES) {
            return JournalDecodeResult.Corrupted("Ukuran jurnal melebihi batas aman.")
        }
        if (bytes.size < 8) {
            return JournalDecodeResult.Corrupted("Header jurnal terpotong.")
        }
        return runCatching {
            val headerDis = DataInputStream(ByteArrayInputStream(bytes, 0, 8))
            if (headerDis.readInt() != MAGIC) {
                return@runCatching JournalDecodeResult.Corrupted("Magic header jurnal tidak valid.")
            }
            val formatVersion = headerDis.readInt()
            val bodyBytes: ByteArray
            val migratedFrom: Int?

            when (formatVersion) {
                JOURNAL_FORMAT_VERSION_V2 -> {
                    if (bytes.size < 8 + SHA256_TRAILER_BYTES) {
                        return@runCatching JournalDecodeResult.Corrupted("Checksum jurnal v2 terpotong.")
                    }
                    val bodyLen = bytes.size - SHA256_TRAILER_BYTES
                    bodyBytes = bytes.copyOfRange(0, bodyLen)
                    val storedChecksum = bytes.copyOfRange(bodyLen, bytes.size)
                    val digest = shaVerifier.createSha256Digest()
                    digest.update(bodyBytes)
                    val computedChecksum = digest.digest()
                    if (!java.security.MessageDigest.isEqual(storedChecksum, computedChecksum)) {
                        return@runCatching JournalDecodeResult.Corrupted("Checksum integritas jurnal tidak cocok.")
                    }
                    migratedFrom = null
                }

                JOURNAL_FORMAT_VERSION_V1 -> {
                    // Legacy v1 had no SHA-256 trailer; decode strictly & force WAITING_RECONNECT re-validation.
                    bodyBytes = bytes
                    migratedFrom = JOURNAL_FORMAT_VERSION_V1
                }

                else -> {
                    return@runCatching JournalDecodeResult.Corrupted("Versi format jurnal tidak didukung: $formatVersion")
                }
            }

            val dis = DataInputStream(ByteArrayInputStream(bodyBytes))
            dis.readInt() // MAGIC already verified
            dis.readInt() // formatVersion already verified

            val transferId = readStr(dis, 128)
            if (transferId.isBlank()) {
                return@runCatching JournalDecodeResult.Corrupted("ID transfer jurnal kosong.")
            }
            val peerName = readStr(dis, 256)
            val direction = TransferDirection.valueOf(readStr(dis, 32))
            val currentFileName = readStr(dis, 512)
            val completedCount = dis.readInt()
            val totalCount = dis.readInt()
            val totalBytes = dis.readLong()
            val totalTransferred = dis.readLong()
            val startedAt = dis.readLong()
            val updatedAt = dis.readLong()
            val senderDeviceId = readStr(dis, 128)
            val receiverDeviceId = readStr(dis, 128)
            val chunkSizeBytes = dis.readInt()
            val rawStatus = TransferResumeStatus.valueOf(readStr(dis, 40))
            val peerCertFp = readStr(dis, 128)

            if (totalBytes < 0L || totalTransferred < 0L || totalTransferred > totalBytes) {
                return@runCatching JournalDecodeResult.Corrupted("Statistik ukuran jurnal tidak konsisten.")
            }
            if (completedCount < 0 || totalCount < 0 || completedCount > totalCount) {
                return@runCatching JournalDecodeResult.Corrupted("Jumlah file jurnal tidak konsisten.")
            }
            if (chunkSizeBytes < TransferConfig.MIN_CHUNK_SIZE_BYTES ||
                chunkSizeBytes > TransferConfig.MAX_CHUNK_SIZE_BYTES
            ) {
                return@runCatching JournalDecodeResult.Corrupted("Ukuran chunk jurnal tidak valid.")
            }
            if (peerCertFp.isNotEmpty() && !shaVerifier.isValidSha256Hex(peerCertFp)) {
                return@runCatching JournalDecodeResult.Corrupted("Fingerprint sertifikat jurnal tidak valid.")
            }

            val fileCount = dis.readInt()
            if (fileCount < 0 || fileCount > MAX_FILES) {
                return@runCatching JournalDecodeResult.Corrupted("Jumlah item file jurnal melebihi batas.")
            }
            val seenIds = HashSet<String>(fileCount)
            val files = buildList(fileCount) {
                repeat(fileCount) {
                    val fileId = readStr(dis, 128)
                    val safeName = readStr(dis, FileNameSanitizer.MAX_FILENAME_UTF8_BYTES)
                    FileNameSanitizer.validateSafeFileNameOrThrow(safeName)
                    if (fileId.isBlank() || !seenIds.add(fileId)) {
                        return@runCatching JournalDecodeResult.Corrupted("ID file duplikat atau kosong pada jurnal.")
                    }
                    val sourceRef = readStr(dis, 2048)
                    val sizeBytes = dis.readLong()
                    val mimeType = readStr(dis, 256)
                    val fileChunkSize = dis.readInt()
                    val totalChunks = dis.readInt()
                    val verifiedBytes = dis.readLong()
                    val sourceFp = readStr(dis, 128)
                    val committed = dis.readBoolean()
                    val savedName = readStr(dis, FileNameSanitizer.MAX_FILENAME_UTF8_BYTES)
                    val lastMod = dis.readLong()

                    if (sizeBytes < 0L || verifiedBytes < 0L || verifiedBytes > sizeBytes) {
                        return@runCatching JournalDecodeResult.Corrupted("Ukuran file pada jurnal tidak konsisten.")
                    }
                    if (fileChunkSize < TransferConfig.MIN_CHUNK_SIZE_BYTES ||
                        fileChunkSize > TransferConfig.MAX_CHUNK_SIZE_BYTES
                    ) {
                        return@runCatching JournalDecodeResult.Corrupted("Ukuran chunk file pada jurnal tidak valid.")
                    }
                    if (totalChunks != ResumableFileMetadata.computeChunkCount(sizeBytes, fileChunkSize)) {
                        return@runCatching JournalDecodeResult.Corrupted("Jumlah chunk file pada jurnal tidak konsisten.")
                    }
                    if (sourceFp.isNotEmpty() && !shaVerifier.isValidSha256Hex(sourceFp)) {
                        return@runCatching JournalDecodeResult.Corrupted("Sidik jari SHA-256 file tidak valid.")
                    }

                    val hashCount = dis.readInt()
                    if (hashCount < 0 || hashCount > totalChunks) {
                        return@runCatching JournalDecodeResult.Corrupted("Jumlah hash chunk jurnal tidak valid.")
                    }
                    val hashes = buildList(hashCount) {
                        repeat(hashCount) {
                            val h = readStr(dis, FileIntegrityVerifier.SHA256_HEX_LENGTH)
                            if (h.isNotEmpty() && !shaVerifier.isValidSha256Hex(h)) {
                                return@runCatching JournalDecodeResult.Corrupted("Format hash chunk pada jurnal tidak valid.")
                            }
                            add(h)
                        }
                    }
                    add(
                        ResumableFileMetadata(
                            fileId = fileId,
                            sanitizedFileName = safeName,
                            sourceRef = sourceRef,
                            sizeBytes = sizeBytes,
                            mimeType = mimeType,
                            chunkSizeBytes = fileChunkSize,
                            totalChunkCount = totalChunks,
                            verifiedBytes = verifiedBytes,
                            verifiedChunkHashes = hashes,
                            sourceFingerprintSha256 = sourceFp,
                            isCompletedAndCommitted = committed,
                            savedDisplayName = savedName.ifBlank { safeName },
                            sourceLastModifiedMillis = lastMod
                        )
                    )
                }
            }
            if (dis.available() != 0) {
                return@runCatching JournalDecodeResult.Corrupted("Terdapat byte tak terduga di akhir jurnal.")
            }

            // Legacy v1 journals are safely migrated to WAITING_RECONNECT so chunks are ALWAYS re-verified on disk.
            val normalizedStatus = if (migratedFrom != null &&
                rawStatus != TransferResumeStatus.COMPLETED &&
                rawStatus != TransferResumeStatus.CANCELLED
            ) {
                TransferResumeStatus.WAITING_RECONNECT
            } else {
                rawStatus
            }

            JournalDecodeResult.Success(
                journal = ActiveTransferJournal(
                    transferId = transferId,
                    peerName = peerName,
                    direction = direction,
                    currentFileName = currentFileName,
                    completedFileCount = completedCount,
                    totalFileCount = totalCount,
                    totalBytes = totalBytes,
                    totalBytesTransferred = totalTransferred,
                    startedAtMillis = startedAt,
                    lastUpdatedAtMillis = updatedAt,
                    resumeMetadataVersion = RESUME_METADATA_VERSION,
                    senderDeviceId = senderDeviceId,
                    receiverDeviceId = receiverDeviceId,
                    chunkSizeBytes = chunkSizeBytes,
                    status = normalizedStatus,
                    files = files,
                    peerCertFingerprintSha256 = peerCertFp
                ),
                migratedFromVersion = migratedFrom
            )
        }.getOrElse {
            JournalDecodeResult.Corrupted("Jurnal tidak dapat dibaca: ${it.message ?: "format rusak"}")
        }
    }

    private fun writeStr(dos: DataOutputStream, value: String) {
        val bytes = value.toByteArray(StandardCharsets.UTF_8)
        dos.writeInt(bytes.size)
        dos.write(bytes)
    }

    private fun readStr(dis: DataInputStream, maxBytes: Int): String {
        val len = dis.readInt()
        if (len < 0 || len > maxBytes) throw EOFException("Invalid string length: $len")
        val bytes = ByteArray(len)
        dis.readFully(bytes)
        return String(bytes, StandardCharsets.UTF_8)
    }
}

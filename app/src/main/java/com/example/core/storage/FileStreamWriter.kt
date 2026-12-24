package com.example.core.storage

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import com.example.core.diagnostics.DiagnosticCategory
import com.example.core.diagnostics.DiagnosticLevel
import com.example.core.diagnostics.ShareLishDiagnostics
import com.example.core.transfer.DuplicateFilePolicy
import com.example.core.transfer.ResumableFileMetadata
import com.example.core.transfer.StagingVerificationResult
import com.example.domain.model.StorageFolderOption
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.util.Locale

sealed interface FileCommitResult {
    data class Committed(val savedDisplayName: String) : FileCommitResult
    data class Skipped(val displayName: String) : FileCommitResult
}

/**
 * Staged temporary output handle for an incoming file.
 * Incomplete files are NEVER exposed as final user files and are deleted on [abort].
 */
interface StagedFileWriteHandle : Closeable {
    val plannedDisplayName: String
    val tempIdentifier: String

    @Throws(IOException::class)
    fun writeChunk(buffer: ByteArray, offset: Int, length: Int)

    @Throws(IOException::class)
    fun flushAndSync()

    @Throws(IOException::class)
    fun commit(): FileCommitResult

    fun abort()
}

/**
 * Resumable random-access staging handle (Stage 4B).
 * Preserves `.part` staging on disconnect/abort-free close so verified chunks survive interruption.
 * Explicit deletion happens strictly via [abort] or [FileStreamWriter.deleteStagingFile].
 */
interface ResumableStagedFileWriteHandle : StagedFileWriteHandle {
    @Throws(IOException::class)
    fun writeChunkAt(offsetBytes: Long, buffer: ByteArray, offset: Int, length: Int)

    @Throws(IOException::class)
    fun currentStagedLength(): Long

    @Throws(IOException::class)
    fun computeFinalSha256(bufferSizeBytes: Int = FileStreamWriter.DEFAULT_BUFFER_BYTES): String

    /**
     * Flushes and syncs staged data to disk and closes the file descriptor WITHOUT deleting `.part`.
     */
    fun pauseAndPreserve()
}

/**
 * Abstraction for writing incoming files safely with storage capacity checks,
 * path-traversal confinement, duplicate handling, and staged temp-to-final commits.
 */
interface FileStreamWriter {
    fun getAvailableBytes(): Long

    fun fileExists(safeFileName: String): Boolean

    @Throws(IOException::class)
    fun openStagedFile(
        transferId: String,
        fileId: String,
        rawFileName: String,
        expectedSizeBytes: Long,
        mimeType: String,
        duplicatePolicy: DuplicateFilePolicy,
        bufferSizeBytes: Int = DEFAULT_BUFFER_BYTES
    ): StagedFileWriteHandle

    fun storageLabel(): String

    /**
     * Deletes orphaned temporary staging files left behind by dead/crashed sessions.
     * NEVER deletes completed/verified user files.
     */
    fun cleanupOrphanedStagingFiles(activeTransferIds: Set<String> = emptySet()): Int = 0

    // Stage 4B resumable staging helpers
    fun stagingFileExists(transferId: String, fileId: String): Boolean = false

    fun getStagingFileSize(transferId: String, fileId: String): Long = -1L

    fun deleteStagingFile(transferId: String, fileId: String): Boolean = false

    fun verifyAndInspectStagingChunks(
        transferId: String,
        fileId: String,
        expectedSizeBytes: Long,
        chunkSizeBytes: Int,
        expectedChunkHashes: List<String>,
        integrityVerifier: FileIntegrityVerifier = FileIntegrityVerifier()
    ): StagingVerificationResult = StagingVerificationResult(
        exists = false,
        actualSizeBytes = -1L,
        exceedsExpectedSize = false,
        validChunkIndices = emptySet(),
        corruptedChunkIndices = emptySet(),
        verifiedBytes = 0L
    )

    @Throws(IOException::class)
    fun openResumableStagedFile(
        transferId: String,
        fileId: String,
        rawFileName: String,
        expectedSizeBytes: Long,
        mimeType: String,
        duplicatePolicy: DuplicateFilePolicy,
        bufferSizeBytes: Int = DEFAULT_BUFFER_BYTES
    ): ResumableStagedFileWriteHandle {
        throw IOException("Penyimpanan ini belum mendukung resumable staging.")
    }

    companion object {
        const val DEFAULT_BUFFER_BYTES = 64 * 1024
        const val MIN_FREE_SPACE_HEADROOM_BYTES = 10L * 1024L * 1024L // 10 MiB safety margin
    }
}

/**
 * Directory-backed [FileStreamWriter] with canonical-path confinement, hidden `.part` temp files,
 * and atomic commit only after SHA-256 verification succeeds.
 */
class LocalDirectoryStorageTarget(
    private val baseDirectory: File,
    private val label: String = baseDirectory.name,
    private val availableBytesProvider: () -> Long = { baseDirectory.usableSpace },
    private val minFreeHeadroomBytes: Long = FileStreamWriter.MIN_FREE_SPACE_HEADROOM_BYTES
) : FileStreamWriter {

    private fun ensureBaseDir(): File {
        if (!baseDirectory.exists() && !baseDirectory.mkdirs()) {
            throw IOException("Gagal membuat folder penyimpanan ShareLish.")
        }
        return baseDirectory.canonicalFile
    }

    override fun getAvailableBytes(): Long {
        if (!baseDirectory.exists()) {
            baseDirectory.mkdirs()
        }
        return availableBytesProvider().coerceAtLeast(0L)
    }

    override fun fileExists(safeFileName: String): Boolean {
        val canonicalBase = ensureBaseDir()
        val candidate = File(canonicalBase, safeFileName).canonicalFile
        if (!isInsideBaseDir(canonicalBase, candidate)) return false
        return candidate.exists()
    }

    override fun storageLabel(): String = label

    override fun cleanupOrphanedStagingFiles(activeTransferIds: Set<String>): Int {
        if (!baseDirectory.exists() || !baseDirectory.isDirectory) return 0
        val canonicalBase = runCatching { baseDirectory.canonicalFile }.getOrNull() ?: return 0
        val files = canonicalBase.listFiles() ?: return 0
        val safeActivePrefixes = activeTransferIds.map {
            ".sharelish_tmp_${FileNameSanitizer.sanitize(it)}_"
        }
        var deleted = 0
        for (file in files) {
            if (!file.isFile) continue
            val name = file.name
            if (!name.startsWith(".sharelish_tmp_") || !name.endsWith(".part")) continue
            if (safeActivePrefixes.any { prefix -> name.startsWith(prefix) }) continue
            val canonicalTarget = runCatching { file.canonicalFile }.getOrNull() ?: continue
            if (!isInsideBaseDir(canonicalBase, canonicalTarget)) continue
            if (canonicalTarget.delete()) {
                deleted++
            }
        }
        return deleted
    }

    override fun openStagedFile(
        transferId: String,
        fileId: String,
        rawFileName: String,
        expectedSizeBytes: Long,
        mimeType: String,
        duplicatePolicy: DuplicateFilePolicy,
        bufferSizeBytes: Int
    ): StagedFileWriteHandle {
        val canonicalBase = ensureBaseDir()
        val safeName = FileNameSanitizer.validateSafeFileNameOrThrow(rawFileName)

        val requiredSpace = expectedSizeBytes + minFreeHeadroomBytes
        val freeBytes = getAvailableBytes()
        if (expectedSizeBytes > 0L && freeBytes < requiredSpace) {
            throw InsufficientStorageException("Kapasitas penyimpanan tidak mencukupi.")
        }

        val resolvedFinalName = when (duplicatePolicy) {
            DuplicateFilePolicy.AUTO_RENAME ->
                FileNameSanitizer.nextDuplicateName(safeName) { fileExists(it) }
            DuplicateFilePolicy.SKIP -> safeName
            DuplicateFilePolicy.OVERWRITE_EXPLICIT -> safeName
        }

        val finalFile = File(canonicalBase, resolvedFinalName).canonicalFile
        if (!isInsideBaseDir(canonicalBase, finalFile)) {
            throw SecurityException("Percobaan path traversal diblokir.")
        }

        if (duplicatePolicy == DuplicateFilePolicy.SKIP && finalFile.exists()) {
            return SkippedWriteHandle(resolvedFinalName)
        }

        val safeTempName = ".sharelish_tmp_${FileNameSanitizer.sanitize(transferId)}_${FileNameSanitizer.sanitize(fileId)}.part"
        val tempFile = File(canonicalBase, safeTempName).canonicalFile
        if (!isInsideBaseDir(canonicalBase, tempFile)) {
            throw SecurityException("Lokasi file sementara tidak valid.")
        }

        if (tempFile.exists()) {
            tempFile.delete()
        }

        val fos = FileOutputStream(tempFile, false)
        val bos = BufferedOutputStream(fos, bufferSizeBytes.coerceAtLeast(4 * 1024))

        return object : StagedFileWriteHandle {
            override val plannedDisplayName: String = resolvedFinalName
            override val tempIdentifier: String = safeTempName
            private var closed = false
            private var committed = false

            override fun writeChunk(buffer: ByteArray, offset: Int, length: Int) {
                if (closed) throw IOException("Stream file sudah ditutup.")
                bos.write(buffer, offset, length)
            }

            override fun flushAndSync() {
                if (closed) return
                bos.flush()
                fos.fd.sync()
            }

            override fun commit(): FileCommitResult {
                if (committed) return FileCommitResult.Committed(resolvedFinalName)
                flushAndSync()
                closeQuietly()

                // Re-check for race conditions when using AUTO_RENAME
                val targetFile = if (duplicatePolicy == DuplicateFilePolicy.AUTO_RENAME && finalFile.exists()) {
                    val altName = FileNameSanitizer.nextDuplicateName(resolvedFinalName) { fileExists(it) }
                    File(canonicalBase, altName).canonicalFile
                } else {
                    finalFile
                }

                if (!isInsideBaseDir(canonicalBase, targetFile)) {
                    tempFile.delete()
                    throw SecurityException("Target penyimpanan di luar folder ShareLish.")
                }

                // Never delete an existing final file before the replacement is synced & safely swapped.
                val backupFile = if (duplicatePolicy == DuplicateFilePolicy.OVERWRITE_EXPLICIT && targetFile.exists()) {
                    val bak = File(canonicalBase, ".sharelish_bak_${FileNameSanitizer.sanitize(transferId)}_${targetFile.name}.bak").canonicalFile
                    if (!isInsideBaseDir(canonicalBase, bak)) {
                        throw SecurityException("Lokasi cadangan sementara tidak valid.")
                    }
                    if (bak.exists()) bak.delete()
                    if (!targetFile.renameTo(bak)) {
                        throw AtomicCommitFailedException("Gagal menyiapkan penggantian file lama secara aman.")
                    }
                    bak
                } else {
                    null
                }

                if (!tempFile.renameTo(targetFile)) {
                    if (backupFile != null && backupFile.exists() && !targetFile.exists()) {
                        backupFile.renameTo(targetFile)
                    }
                    throw AtomicCommitFailedException("Gagal memindahkan file terverifikasi ke tujuan akhir.")
                }
                if (backupFile != null && backupFile.exists()) {
                    runCatching { backupFile.delete() }
                }
                committed = true
                return FileCommitResult.Committed(targetFile.name)
            }

            override fun abort() {
                closeQuietly()
                if (!committed && tempFile.exists()) {
                    tempFile.delete()
                }
            }

            override fun close() {
                if (!committed) {
                    abort()
                } else {
                    closeQuietly()
                }
            }

            private fun closeQuietly() {
                if (!closed) {
                    closed = true
                    runCatching { bos.close() }
                    runCatching { fos.close() }
                }
            }
        }
    }

    internal fun resolveCanonicalStagingFile(transferId: String, fileId: String): File {
        val canonicalBase = ensureBaseDir()
        val safeTempName = ".sharelish_tmp_${FileNameSanitizer.sanitize(transferId)}_${FileNameSanitizer.sanitize(fileId)}.part"
        val tempFile = File(canonicalBase, safeTempName).canonicalFile
        if (!isInsideBaseDir(canonicalBase, tempFile)) {
            throw SecurityException("Lokasi file sementara tidak valid.")
        }
        return tempFile
    }

    override fun stagingFileExists(transferId: String, fileId: String): Boolean {
        return runCatching { resolveCanonicalStagingFile(transferId, fileId).isFile }.getOrDefault(false)
    }

    override fun getStagingFileSize(transferId: String, fileId: String): Long {
        return runCatching {
            val f = resolveCanonicalStagingFile(transferId, fileId)
            if (f.isFile) f.length() else -1L
        }.getOrDefault(-1L)
    }

    override fun deleteStagingFile(transferId: String, fileId: String): Boolean {
        return runCatching {
            val f = resolveCanonicalStagingFile(transferId, fileId)
            if (f.exists()) f.delete() else false
        }.getOrDefault(false)
    }

    override fun verifyAndInspectStagingChunks(
        transferId: String,
        fileId: String,
        expectedSizeBytes: Long,
        chunkSizeBytes: Int,
        expectedChunkHashes: List<String>,
        integrityVerifier: FileIntegrityVerifier
    ): StagingVerificationResult {
        val tempFile = runCatching { resolveCanonicalStagingFile(transferId, fileId) }.getOrNull()
            ?: return StagingVerificationResult(false, -1L, false, emptySet(), emptySet(), 0L)
        if (!tempFile.exists() || !tempFile.isFile) {
            return StagingVerificationResult(false, -1L, false, emptySet(), emptySet(), 0L)
        }
        val actualSize = tempFile.length()
        if (actualSize > expectedSizeBytes) {
            return StagingVerificationResult(
                exists = true,
                actualSizeBytes = actualSize,
                exceedsExpectedSize = true,
                validChunkIndices = emptySet(),
                corruptedChunkIndices = emptySet(),
                verifiedBytes = 0L
            )
        }
        if (expectedSizeBytes == 0L) {
            return StagingVerificationResult(
                exists = true,
                actualSizeBytes = 0L,
                exceedsExpectedSize = false,
                validChunkIndices = emptySet(),
                corruptedChunkIndices = emptySet(),
                verifiedBytes = 0L
            )
        }

        val totalChunks = ResumableFileMetadata.computeChunkCount(expectedSizeBytes, chunkSizeBytes)
        val validIndices = LinkedHashSet<Int>()
        val corruptedIndices = LinkedHashSet<Int>()
        var verifiedBytes = 0L
        val buffer = ByteArray(chunkSizeBytes.coerceAtLeast(4 * 1024))

        try {
            RandomAccessFile(tempFile, "r").use { raf ->
                for (chunkIdx in 0 until totalChunks) {
                    val offset = chunkIdx.toLong() * chunkSizeBytes.toLong()
                    val expectedChunkLen = minOf(chunkSizeBytes.toLong(), expectedSizeBytes - offset).toInt()
                    if (offset + expectedChunkLen > actualSize) {
                        // Chunk not yet completely written to disk; sender will transmit it.
                        continue
                    }
                    val expectedHash = expectedChunkHashes.getOrNull(chunkIdx).orEmpty()
                    if (expectedHash.isEmpty()) {
                        // Never blindly trust bytes on disk without a matching SHA-256 checkpoint.
                        corruptedIndices.add(chunkIdx)
                        continue
                    }
                    raf.seek(offset)
                    raf.readFully(buffer, 0, expectedChunkLen)
                    val actualHash = integrityVerifier.computeChunkSha256Hex(buffer, 0, expectedChunkLen)
                    if (integrityVerifier.verifySha256Hex(expectedHash, actualHash)) {
                        validIndices.add(chunkIdx)
                        verifiedBytes += expectedChunkLen
                    } else {
                        corruptedIndices.add(chunkIdx)
                    }
                }
            }
        } catch (_: IOException) {
            // If disk read fails during verification, distrust unverified chunks rather than crashing.
            val unverified = (0 until totalChunks).filterNot { it in validIndices }
            corruptedIndices.addAll(unverified)
        }

        return StagingVerificationResult(
            exists = true,
            actualSizeBytes = actualSize,
            exceedsExpectedSize = false,
            validChunkIndices = validIndices,
            corruptedChunkIndices = corruptedIndices,
            verifiedBytes = verifiedBytes
        )
    }

    override fun openResumableStagedFile(
        transferId: String,
        fileId: String,
        rawFileName: String,
        expectedSizeBytes: Long,
        mimeType: String,
        duplicatePolicy: DuplicateFilePolicy,
        bufferSizeBytes: Int
    ): ResumableStagedFileWriteHandle {
        val canonicalBase = ensureBaseDir()
        val safeName = FileNameSanitizer.validateSafeFileNameOrThrow(rawFileName)

        val tempFile = resolveCanonicalStagingFile(transferId, fileId)
        val existingBytes = if (tempFile.isFile) tempFile.length() else 0L
        if (existingBytes > expectedSizeBytes) {
            throw IOException("Ukuran file staging melebihi ukuran file yang diharapkan.")
        }

        val remainingNeeded = (expectedSizeBytes - existingBytes).coerceAtLeast(0L)
        val freeBytes = getAvailableBytes()
        if (remainingNeeded > 0L && freeBytes < remainingNeeded + minFreeHeadroomBytes) {
            throw InsufficientStorageException("Kapasitas penyimpanan tidak mencukupi.")
        }

        val resolvedFinalName = when (duplicatePolicy) {
            DuplicateFilePolicy.AUTO_RENAME ->
                FileNameSanitizer.nextDuplicateName(safeName) { fileExists(it) }
            DuplicateFilePolicy.SKIP -> safeName
            DuplicateFilePolicy.OVERWRITE_EXPLICIT -> safeName
        }

        val finalFile = File(canonicalBase, resolvedFinalName).canonicalFile
        if (!isInsideBaseDir(canonicalBase, finalFile)) {
            throw SecurityException("Percobaan path traversal diblokir.")
        }

        val raf = RandomAccessFile(tempFile, "rw")
        var writeCursor = raf.length()

        return object : ResumableStagedFileWriteHandle {
            override val plannedDisplayName: String = resolvedFinalName
            override val tempIdentifier: String = tempFile.name
            private var closed = false
            private var committed = false
            private var paused = false

            override fun writeChunk(buffer: ByteArray, offset: Int, length: Int) {
                writeChunkAt(writeCursor, buffer, offset, length)
                writeCursor += length
            }

            override fun writeChunkAt(offsetBytes: Long, buffer: ByteArray, offset: Int, length: Int) {
                if (closed) throw IOException("Stream file staging sudah ditutup.")
                if (offsetBytes < 0L || length < 0 || offsetBytes + length > expectedSizeBytes) {
                    throw IOException("Offset chunk di luar batas ukuran file yang diharapkan.")
                }
                raf.seek(offsetBytes)
                raf.write(buffer, offset, length)
                if (offsetBytes + length > writeCursor) {
                    writeCursor = offsetBytes + length
                }
            }

            override fun currentStagedLength(): Long {
                if (closed) return if (tempFile.isFile) tempFile.length() else 0L
                return raf.length()
            }

            override fun flushAndSync() {
                if (!closed) {
                    raf.fd.sync()
                }
            }

            override fun computeFinalSha256(bufferSizeBytes: Int): String {
                flushAndSync()
                val verifier = FileIntegrityVerifier()
                val digest = verifier.createSha256Digest()
                val buf = ByteArray(bufferSizeBytes.coerceIn(
                    FileIntegrityVerifier.MIN_BUFFER_SIZE_BYTES,
                    FileIntegrityVerifier.MAX_BUFFER_SIZE_BYTES
                ))
                var totalRead = 0L
                val length = raf.length()
                raf.seek(0L)
                while (totalRead < length) {
                    val toRead = minOf(buf.size.toLong(), length - totalRead).toInt()
                    val read = raf.read(buf, 0, toRead)
                    if (read <= 0) break
                    digest.update(buf, 0, read)
                    totalRead += read
                }
                if (totalRead != expectedSizeBytes) {
                    throw IOException("Ukuran file staging tidak sesuai ($totalRead != $expectedSizeBytes).")
                }
                return verifier.finalizeHex(digest)
            }

            override fun pauseAndPreserve() {
                if (closed) return
                paused = true
                flushAndSync()
                closeQuietly()
            }

            override fun commit(): FileCommitResult {
                if (committed) return FileCommitResult.Committed(resolvedFinalName)
                flushAndSync()
                closeQuietly()

                val targetFile = if (duplicatePolicy == DuplicateFilePolicy.AUTO_RENAME && finalFile.exists()) {
                    val altName = FileNameSanitizer.nextDuplicateName(resolvedFinalName) { fileExists(it) }
                    File(canonicalBase, altName).canonicalFile
                } else {
                    finalFile
                }

                if (!isInsideBaseDir(canonicalBase, targetFile)) {
                    throw SecurityException("Target penyimpanan di luar folder ShareLish.")
                }

                // Swap existing file aside to .bak only during explicit overwrite so a failed rename
                // never loses the user's previous file or the newly verified `.part` staging file.
                val backupFile = if (duplicatePolicy == DuplicateFilePolicy.OVERWRITE_EXPLICIT && targetFile.exists()) {
                    val bak = File(canonicalBase, ".sharelish_bak_${FileNameSanitizer.sanitize(transferId)}_${targetFile.name}.bak").canonicalFile
                    if (!isInsideBaseDir(canonicalBase, bak)) {
                        throw SecurityException("Lokasi cadangan sementara tidak valid.")
                    }
                    if (bak.exists()) bak.delete()
                    if (!targetFile.renameTo(bak)) {
                        throw AtomicCommitFailedException("Gagal menyiapkan penggantian file lama secara aman.")
                    }
                    bak
                } else {
                    null
                }

                if (!tempFile.renameTo(targetFile)) {
                    if (backupFile != null && backupFile.exists() && !targetFile.exists()) {
                        backupFile.renameTo(targetFile)
                    }
                    throw AtomicCommitFailedException("Gagal memindahkan file terverifikasi ke tujuan akhir.")
                }
                if (backupFile != null && backupFile.exists()) {
                    runCatching { backupFile.delete() }
                }
                committed = true
                return FileCommitResult.Committed(targetFile.name)
            }

            override fun abort() {
                closeQuietly()
                if (!committed && tempFile.exists()) {
                    tempFile.delete()
                }
            }

            override fun close() {
                if (committed || paused) {
                    closeQuietly()
                } else {
                    // Default safe behavior for resumable handle: preserve staging on unexpected close.
                    pauseAndPreserve()
                }
            }

            private fun closeQuietly() {
                if (!closed) {
                    closed = true
                    runCatching { raf.close() }
                }
            }
        }
    }

    private fun isInsideBaseDir(baseCanonical: File, targetCanonical: File): Boolean {
        val basePrefix = if (baseCanonical.path.endsWith(File.separator)) {
            baseCanonical.path
        } else {
            baseCanonical.path + File.separator
        }
        return targetCanonical.path.startsWith(basePrefix)
    }
}

class InsufficientStorageException(message: String) : IOException(message)
class AtomicCommitFailedException(message: String, cause: Throwable? = null) : IOException(message, cause)
class MediaStorePublishException(message: String, cause: Throwable? = null) : IOException(message, cause)

private class SkippedWriteHandle(
    override val plannedDisplayName: String
) : StagedFileWriteHandle {
    override val tempIdentifier: String = ""
    override fun writeChunk(buffer: ByteArray, offset: Int, length: Int) = Unit
    override fun flushAndSync() = Unit
    override fun commit(): FileCommitResult = FileCommitResult.Skipped(plannedDisplayName)
    override fun abort() = Unit
    override fun close() = Unit
}

/**
 * Android storage writer supporting user-selected [StorageFolderOption]:
 * - API 29+ Downloads/Documents use MediaStore with `IS_PENDING = 1` until SHA-256 verification succeeds
 *   (zero broad storage permissions required!).
 * - App-specific folder (or API 26–28 fallback) uses [LocalDirectoryStorageTarget] with hidden `.part` staging.
 */
class AndroidShareLishStorageTarget(
    private val context: Context,
    private val folderOptionProvider: () -> StorageFolderOption,
    private val availableBytesProvider: (() -> Long)? = null
) : FileStreamWriter {

    private fun appSpecificTarget(): LocalDirectoryStorageTarget {
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        val dir = File(base, "ShareLish")
        return LocalDirectoryStorageTarget(
            baseDirectory = dir,
            label = StorageFolderOption.APP_SPECIFIC.relativeDisplayPath
        )
    }

    override fun storageLabel(): String = folderOptionProvider().relativeDisplayPath

    override fun cleanupOrphanedStagingFiles(activeTransferIds: Set<String>): Int {
        return runCatching { appSpecificTarget().cleanupOrphanedStagingFiles(activeTransferIds) }
            .getOrDefault(0)
    }

    override fun stagingFileExists(transferId: String, fileId: String): Boolean =
        appSpecificTarget().stagingFileExists(transferId, fileId)

    override fun getStagingFileSize(transferId: String, fileId: String): Long =
        appSpecificTarget().getStagingFileSize(transferId, fileId)

    override fun deleteStagingFile(transferId: String, fileId: String): Boolean =
        appSpecificTarget().deleteStagingFile(transferId, fileId)

    override fun verifyAndInspectStagingChunks(
        transferId: String,
        fileId: String,
        expectedSizeBytes: Long,
        chunkSizeBytes: Int,
        expectedChunkHashes: List<String>,
        integrityVerifier: FileIntegrityVerifier
    ): StagingVerificationResult = appSpecificTarget().verifyAndInspectStagingChunks(
        transferId = transferId,
        fileId = fileId,
        expectedSizeBytes = expectedSizeBytes,
        chunkSizeBytes = chunkSizeBytes,
        expectedChunkHashes = expectedChunkHashes,
        integrityVerifier = integrityVerifier
    )

    override fun openResumableStagedFile(
        transferId: String,
        fileId: String,
        rawFileName: String,
        expectedSizeBytes: Long,
        mimeType: String,
        duplicatePolicy: DuplicateFilePolicy,
        bufferSizeBytes: Int
    ): ResumableStagedFileWriteHandle {
        val option = folderOptionProvider()
        val stagingTarget = appSpecificTarget()
        val innerHandle = stagingTarget.openResumableStagedFile(
            transferId = transferId,
            fileId = fileId,
            rawFileName = rawFileName,
            expectedSizeBytes = expectedSizeBytes,
            mimeType = mimeType,
            duplicatePolicy = duplicatePolicy,
            bufferSizeBytes = bufferSizeBytes
        )
        if (!shouldUseMediaStore(option)) {
            return innerHandle
        }

        // For MediaStore (API 29+), stage & verify chunks inside app-specific `.part`, then publish
        // atomically into MediaStore IS_PENDING = 1 -> 0 strictly AFTER full-file SHA-256 verification.
        val stagingFile = stagingTarget.resolveCanonicalStagingFile(transferId, fileId)
        val safeName = FileNameSanitizer.validateSafeFileNameOrThrow(rawFileName)
        return object : ResumableStagedFileWriteHandle {
            override val plannedDisplayName: String = innerHandle.plannedDisplayName
            override val tempIdentifier: String = innerHandle.tempIdentifier
            private var committed = false

            override fun writeChunk(buffer: ByteArray, offset: Int, length: Int) =
                innerHandle.writeChunk(buffer, offset, length)

            override fun writeChunkAt(offsetBytes: Long, buffer: ByteArray, offset: Int, length: Int) =
                innerHandle.writeChunkAt(offsetBytes, buffer, offset, length)

            override fun currentStagedLength(): Long = innerHandle.currentStagedLength()

            override fun flushAndSync() = innerHandle.flushAndSync()

            override fun computeFinalSha256(bufferSizeBytes: Int): String =
                innerHandle.computeFinalSha256(bufferSizeBytes)

            override fun pauseAndPreserve() = innerHandle.pauseAndPreserve()

            override fun commit(): FileCommitResult {
                if (committed) return FileCommitResult.Committed(plannedDisplayName)
                innerHandle.pauseAndPreserve()

                // Verify free space before copying verified staging into MediaStore so publish cannot fail half-way.
                val neededForPublish = stagingFile.length().coerceAtLeast(0L) + FileStreamWriter.MIN_FREE_SPACE_HEADROOM_BYTES
                if (stagingFile.length() > 0L && getAvailableBytes() < neededForPublish) {
                    throw InsufficientStorageException("Ruang penyimpanan tidak cukup untuk memublikasikan file terverifikasi.")
                }

                val existingUri = findMediaStoreUri(option, safeName)
                val finalDisplayName = when (duplicatePolicy) {
                    DuplicateFilePolicy.AUTO_RENAME ->
                        FileNameSanitizer.nextDuplicateName(safeName) { findMediaStoreUri(option, it) != null }
                    DuplicateFilePolicy.SKIP -> {
                        if (existingUri != null) {
                            stagingFile.delete()
                            committed = true
                            return FileCommitResult.Skipped(safeName)
                        }
                        safeName
                    }
                    DuplicateFilePolicy.OVERWRITE_EXPLICIT -> safeName
                }

                val collectionUri = mediaStoreCollectionUri(option)
                val relativePath = mediaStoreRelativePath(option)
                val resolvedMime = resolveMimeType(finalDisplayName, mimeType)
                val stagedSizeBytes = stagingFile.length().coerceAtLeast(0L)
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, finalDisplayName)
                    put(MediaStore.MediaColumns.MIME_TYPE, resolvedMime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val pendingUri = try {
                    resolver.insert(collectionUri, values)
                } catch (e: RuntimeException) {
                    ShareLishDiagnostics.record(
                        DiagnosticCategory.TRANSFER,
                        DiagnosticLevel.ERROR,
                        "MEDIASTORE_PUBLISH_FAILED",
                        "stage=insert folder=${option.storageKey} type=${e.javaClass.simpleName}"
                    )
                    throw MediaStorePublishException(
                        "Gagal menyiapkan file tujuan di penyimpanan perangkat (${e.javaClass.simpleName}).",
                        e
                    )
                } ?: run {
                    ShareLishDiagnostics.record(
                        DiagnosticCategory.TRANSFER,
                        DiagnosticLevel.ERROR,
                        "MEDIASTORE_PUBLISH_FAILED",
                        "stage=insert_null folder=${option.storageKey}"
                    )
                    throw MediaStorePublishException("Gagal menyiapkan file tujuan di penyimpanan perangkat.")
                }
                try {
                    resolver.openOutputStream(pendingUri, "w")?.use { outStream ->
                        FileInputStream(stagingFile).use { inStream ->
                            val buf = ByteArray(bufferSizeBytes.coerceAtLeast(16 * 1024))
                            while (true) {
                                val read = inStream.read(buf)
                                if (read <= 0) break
                                outStream.write(buf, 0, read)
                            }
                            outStream.flush()
                            if (outStream is FileOutputStream) {
                                runCatching { outStream.fd.sync() }
                            }
                        }
                    } ?: throw MediaStorePublishException("Gagal membuka stream MediaStore tujuan.")

                    val publishValues = ContentValues().apply {
                        put(MediaStore.MediaColumns.IS_PENDING, 0)
                    }
                    val updated = resolver.update(pendingUri, publishValues, null, null)
                    if (updated <= 0) {
                        throw MediaStorePublishException("Gagal memublikasikan file terverifikasi ke folder tujuan.")
                    }
                    val verifiedRow = verifyAndScanPublishedMediaStoreRow(
                        resolver = resolver,
                        publishedUri = pendingUri,
                        expectedSizeBytes = stagedSizeBytes,
                        mimeType = resolvedMime,
                        option = option
                    )
                    ShareLishDiagnostics.record(
                        DiagnosticCategory.TRANSFER,
                        DiagnosticLevel.OK,
                        "MEDIASTORE_PUBLISH_OK",
                        "folder=${option.storageKey} size=$stagedSizeBytes verifiedRow=$verifiedRow"
                    )
                } catch (e: Throwable) {
                    // Delete ONLY the pending row; preserve verified `.part` staging and NEVER touch existing final files.
                    runCatching { resolver.delete(pendingUri, null, null) }
                    ShareLishDiagnostics.record(
                        DiagnosticCategory.TRANSFER,
                        DiagnosticLevel.ERROR,
                        "MEDIASTORE_PUBLISH_FAILED",
                        "stage=publish folder=${option.storageKey} type=${e.javaClass.simpleName}"
                    )
                    if (e is MediaStorePublishException || e is InsufficientStorageException) throw e
                    throw MediaStorePublishException("Publikasi ke folder tujuan gagal: ${e.message ?: "kesalahan penyimpanan"}", e)
                }
                // Only remove previously existing file after the new verified row is safely published.
                if (duplicatePolicy == DuplicateFilePolicy.OVERWRITE_EXPLICIT && existingUri != null && existingUri != pendingUri) {
                    runCatching { resolver.delete(existingUri, null, null) }
                }
                stagingFile.delete()
                committed = true
                return FileCommitResult.Committed(finalDisplayName)
            }

            override fun abort() = innerHandle.abort()

            override fun close() = innerHandle.close()
        }
    }

    override fun getAvailableBytes(): Long {
        if (availableBytesProvider != null) {
            return availableBytesProvider.invoke().coerceAtLeast(0L)
        }
        return runCatching {
            val base = context.getExternalFilesDir(null) ?: context.filesDir
            val stat = StatFs(base.absolutePath)
            stat.availableBytes
        }.getOrDefault(0L)
    }

    override fun fileExists(safeFileName: String): Boolean {
        val option = folderOptionProvider()
        return if (shouldUseMediaStore(option)) {
            findMediaStoreUri(option, safeFileName) != null
        } else {
            appSpecificTarget().fileExists(safeFileName)
        }
    }

    override fun openStagedFile(
        transferId: String,
        fileId: String,
        rawFileName: String,
        expectedSizeBytes: Long,
        mimeType: String,
        duplicatePolicy: DuplicateFilePolicy,
        bufferSizeBytes: Int
    ): StagedFileWriteHandle {
        val option = folderOptionProvider()
        if (!shouldUseMediaStore(option)) {
            return appSpecificTarget().openStagedFile(
                transferId = transferId,
                fileId = fileId,
                rawFileName = rawFileName,
                expectedSizeBytes = expectedSizeBytes,
                mimeType = mimeType,
                duplicatePolicy = duplicatePolicy,
                bufferSizeBytes = bufferSizeBytes
            )
        }

        val safeName = FileNameSanitizer.validateSafeFileNameOrThrow(rawFileName)
        val freeBytes = getAvailableBytes()
        if (expectedSizeBytes > 0L && freeBytes < expectedSizeBytes + FileStreamWriter.MIN_FREE_SPACE_HEADROOM_BYTES) {
            throw InsufficientStorageException("Kapasitas penyimpanan tidak mencukupi.")
        }

        val existingUri = findMediaStoreUri(option, safeName)
        if (duplicatePolicy == DuplicateFilePolicy.SKIP && existingUri != null) {
            return SkippedWriteHandle(safeName)
        }

        val finalDisplayName = when (duplicatePolicy) {
            DuplicateFilePolicy.AUTO_RENAME ->
                FileNameSanitizer.nextDuplicateName(safeName) { findMediaStoreUri(option, it) != null }
            DuplicateFilePolicy.SKIP -> safeName
            DuplicateFilePolicy.OVERWRITE_EXPLICIT -> safeName
        }

        val collectionUri = mediaStoreCollectionUri(option)
        val relativePath = mediaStoreRelativePath(option)
        val resolvedMime = resolveMimeType(finalDisplayName, mimeType)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, finalDisplayName)
            put(MediaStore.MediaColumns.MIME_TYPE, resolvedMime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val resolver = context.contentResolver
        val pendingUri = try {
            resolver.insert(collectionUri, values)
        } catch (e: RuntimeException) {
            ShareLishDiagnostics.record(
                DiagnosticCategory.TRANSFER,
                DiagnosticLevel.ERROR,
                "MEDIASTORE_PUBLISH_FAILED",
                "stage=insert folder=${option.storageKey} type=${e.javaClass.simpleName}"
            )
            throw MediaStorePublishException(
                "Gagal menyiapkan file tujuan di penyimpanan perangkat (${e.javaClass.simpleName}).",
                e
            )
        } ?: run {
            ShareLishDiagnostics.record(
                DiagnosticCategory.TRANSFER,
                DiagnosticLevel.ERROR,
                "MEDIASTORE_PUBLISH_FAILED",
                "stage=insert_null folder=${option.storageKey}"
            )
            throw MediaStorePublishException("Gagal menyiapkan file tujuan di penyimpanan perangkat.")
        }
        val rawOutput = try {
            resolver.openOutputStream(pendingUri, "w")
        } catch (e: Exception) {
            runCatching { resolver.delete(pendingUri, null, null) }
            ShareLishDiagnostics.record(
                DiagnosticCategory.TRANSFER,
                DiagnosticLevel.ERROR,
                "MEDIASTORE_PUBLISH_FAILED",
                "stage=open_stream folder=${option.storageKey} type=${e.javaClass.simpleName}"
            )
            throw MediaStorePublishException(
                "Gagal membuka stream penulisan file (${e.javaClass.simpleName}).",
                e
            )
        } ?: run {
            runCatching { resolver.delete(pendingUri, null, null) }
            ShareLishDiagnostics.record(
                DiagnosticCategory.TRANSFER,
                DiagnosticLevel.ERROR,
                "MEDIASTORE_PUBLISH_FAILED",
                "stage=open_stream_null folder=${option.storageKey}"
            )
            throw MediaStorePublishException("Gagal membuka stream penulisan file.")
        }
        val bos = BufferedOutputStream(rawOutput, bufferSizeBytes.coerceAtLeast(4 * 1024))

        return object : StagedFileWriteHandle {
            override val plannedDisplayName: String = finalDisplayName
            override val tempIdentifier: String = pendingUri.toString()
            private var closed = false
            private var committed = false

            override fun writeChunk(buffer: ByteArray, offset: Int, length: Int) {
                if (closed) throw IOException("Stream file sudah ditutup.")
                bos.write(buffer, offset, length)
            }

            override fun flushAndSync() {
                if (!closed) {
                    bos.flush()
                    if (rawOutput is FileOutputStream) {
                        runCatching { rawOutput.fd.sync() }
                    }
                }
            }

            override fun commit(): FileCommitResult {
                if (committed) return FileCommitResult.Committed(finalDisplayName)
                flushAndSync()
                closeQuietly()
                val publishValues = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                val updated = try {
                    resolver.update(pendingUri, publishValues, null, null)
                } catch (e: RuntimeException) {
                    runCatching { resolver.delete(pendingUri, null, null) }
                    ShareLishDiagnostics.record(
                        DiagnosticCategory.TRANSFER,
                        DiagnosticLevel.ERROR,
                        "MEDIASTORE_PUBLISH_FAILED",
                        "stage=update folder=${option.storageKey} type=${e.javaClass.simpleName}"
                    )
                    throw MediaStorePublishException(
                        "Gagal menyelesaikan penyimpanan file di folder tujuan (${e.javaClass.simpleName}).",
                        e
                    )
                }
                if (updated <= 0) {
                    runCatching { resolver.delete(pendingUri, null, null) }
                    ShareLishDiagnostics.record(
                        DiagnosticCategory.TRANSFER,
                        DiagnosticLevel.ERROR,
                        "MEDIASTORE_PUBLISH_FAILED",
                        "stage=update_zero folder=${option.storageKey}"
                    )
                    throw MediaStorePublishException("Gagal menyelesaikan penyimpanan file di folder tujuan.")
                }
                val verifiedRow = try {
                    verifyAndScanPublishedMediaStoreRow(
                        resolver = resolver,
                        publishedUri = pendingUri,
                        expectedSizeBytes = expectedSizeBytes,
                        mimeType = resolvedMime,
                        option = option
                    )
                } catch (e: MediaStorePublishException) {
                    runCatching { resolver.delete(pendingUri, null, null) }
                    ShareLishDiagnostics.record(
                        DiagnosticCategory.TRANSFER,
                        DiagnosticLevel.ERROR,
                        "MEDIASTORE_PUBLISH_FAILED",
                        "stage=verify_row folder=${option.storageKey} type=${e.javaClass.simpleName}"
                    )
                    throw e
                }
                ShareLishDiagnostics.record(
                    DiagnosticCategory.TRANSFER,
                    DiagnosticLevel.OK,
                    "MEDIASTORE_PUBLISH_OK",
                    "folder=${option.storageKey} size=$expectedSizeBytes verifiedRow=$verifiedRow"
                )
                if (duplicatePolicy == DuplicateFilePolicy.OVERWRITE_EXPLICIT && existingUri != null && existingUri != pendingUri) {
                    runCatching { resolver.delete(existingUri, null, null) }
                }
                committed = true
                return FileCommitResult.Committed(finalDisplayName)
            }

            override fun abort() {
                closeQuietly()
                if (!committed) {
                    runCatching { resolver.delete(pendingUri, null, null) }
                }
            }

            override fun close() {
                if (!committed) abort() else closeQuietly()
            }

            private fun closeQuietly() {
                if (!closed) {
                    closed = true
                    runCatching { bos.close() }
                    runCatching { rawOutput.close() }
                }
            }
        }
    }

    private fun shouldUseMediaStore(option: StorageFolderOption): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            (option == StorageFolderOption.DOWNLOADS || option == StorageFolderOption.DOCUMENTS)
    }

    private fun mediaStoreCollectionUri(option: StorageFolderOption): Uri {
        return if (option == StorageFolderOption.DOWNLOADS) {
            MediaStore.Downloads.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }
    }

    private fun mediaStoreRelativePath(option: StorageFolderOption): String {
        val rootDir = when (option) {
            StorageFolderOption.DOWNLOADS -> Environment.DIRECTORY_DOWNLOADS
            StorageFolderOption.DOCUMENTS -> Environment.DIRECTORY_DOCUMENTS
            StorageFolderOption.APP_SPECIFIC -> Environment.DIRECTORY_DOWNLOADS
        }
        return "$rootDir/ShareLish/"
    }

    private fun verifyAndScanPublishedMediaStoreRow(
        resolver: ContentResolver,
        publishedUri: Uri,
        expectedSizeBytes: Long,
        mimeType: String,
        option: StorageFolderOption
    ): Boolean {
        val projection = arrayOf(
            MediaStore.MediaColumns.IS_PENDING,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATA
        )
        var verified = false
        var resolvedPath: String? = null
        val cursor = try {
            resolver.query(publishedUri, projection, null, null, null)
        } catch (_: RuntimeException) {
            // Some OEM providers restrict reading _data; treat post-update query failures gracefully.
            return false
        }
        cursor?.use { c ->
            if (c.moveToFirst()) {
                val pendingIdx = c.getColumnIndex(MediaStore.MediaColumns.IS_PENDING)
                if (pendingIdx >= 0 && !c.isNull(pendingIdx)) {
                    val isPending = c.getInt(pendingIdx)
                    if (isPending != 0) {
                        throw MediaStorePublishException(
                            "File masih tertunda (IS_PENDING=$isPending) di folder ${option.relativeDisplayPath}."
                        )
                    }
                }
                val sizeIdx = c.getColumnIndex(MediaStore.MediaColumns.SIZE)
                if (sizeIdx >= 0 && !c.isNull(sizeIdx)) {
                    val actualSize = c.getLong(sizeIdx)
                    if (expectedSizeBytes > 0L && actualSize >= 0L && actualSize != expectedSizeBytes) {
                        throw MediaStorePublishException(
                            "Ukuran file di folder ${option.relativeDisplayPath} tidak cocok ($actualSize != $expectedSizeBytes)."
                        )
                    }
                }
                val dataIdx = c.getColumnIndex(MediaStore.MediaColumns.DATA)
                if (dataIdx >= 0 && !c.isNull(dataIdx)) {
                    resolvedPath = c.getString(dataIdx)?.takeIf { it.isNotBlank() }
                }
                verified = true
            }
        }
        if (resolvedPath != null) {
            runCatching {
                MediaScannerConnection.scanFile(context, arrayOf(resolvedPath), arrayOf(mimeType), null)
            }
        }
        return verified
    }

    private fun resolveMimeType(fileName: String, rawMimeType: String): String {
        val trimmed = rawMimeType.trim()
        if (trimmed.isNotEmpty() && !trimmed.equals("application/octet-stream", ignoreCase = true)) {
            return trimmed
        }
        val ext = fileName.substringAfterLast('.', missingDelimiterValue = "")
            .lowercase(Locale.ROOT)
        if (ext.isNotEmpty()) {
            val inferred = runCatching {
                MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            }.getOrNull()
            if (!inferred.isNullOrBlank()) return inferred
        }
        return "application/octet-stream"
    }

    private fun findMediaStoreUri(option: StorageFolderOption, fileName: String): Uri? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val collection = mediaStoreCollectionUri(option)
        val relativeWithSlash = mediaStoreRelativePath(option)
        val relativeWithoutSlash = relativeWithSlash.trimEnd('/')
        val projection = arrayOf(MediaStore.MediaColumns._ID)
        val selection = "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND " +
            "(${MediaStore.MediaColumns.RELATIVE_PATH} = ? OR ${MediaStore.MediaColumns.RELATIVE_PATH} = ?)"
        val args = arrayOf(fileName, relativeWithSlash, relativeWithoutSlash)
        return runCatching {
            context.contentResolver.query(collection, projection, selection, args, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val id = cursor.getLong(0)
                    Uri.withAppendedPath(collection, id.toString())
                } else null
            }
        }.getOrNull()
    }
}

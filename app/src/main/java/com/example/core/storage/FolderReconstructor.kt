package com.example.core.storage

import com.example.core.transfer.DuplicateFilePolicy
import com.example.core.transfer.FolderEntryType
import com.example.core.transfer.FolderManifestEntry
import com.example.core.transfer.FolderPathValidator
import com.example.core.transfer.FolderTransferManifest
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

data class FolderFileOutcome(
    val entryId: String,
    val relativePath: String,
    val status: FolderFileStatus,
    val savedRelativePath: String? = null,
    val verifiedBytes: Long = 0L,
    val errorMessage: String? = null
)

enum class FolderFileStatus {
    VERIFIED_COMMITTED,
    SKIPPED,
    FAILED
}

data class FolderReconstructionSummary(
    val rootDirectoryPath: String,
    val createdDirectories: Int,
    val fileOutcomes: List<FolderFileOutcome>
) {
    val committedFiles: List<FolderFileOutcome>
        get() = fileOutcomes.filter { it.status == FolderFileStatus.VERIFIED_COMMITTED }

    val skippedFiles: List<FolderFileOutcome>
        get() = fileOutcomes.filter { it.status == FolderFileStatus.SKIPPED }

    val failedFiles: List<FolderFileOutcome>
        get() = fileOutcomes.filter { it.status == FolderFileStatus.FAILED }

    val hasPartialFailure: Boolean get() = failedFiles.isNotEmpty()
    val totalVerifiedBytes: Long get() = committedFiles.sumOf { it.verifiedBytes }
}

/**
 * Safe receiver-side folder reconstructor inside a user-chosen [destinationBaseDir].
 *
 * Security & Reliability Guarantees:
 * - Independently validates the full [FolderTransferManifest] before creating any folder or file.
 * - Canonical path containment strictly prevents escaping [destinationBaseDir].
 * - Preserves empty directories cleanly.
 * - Streams each file into an isolated staging `.part` file with SHA-256 verification and `fd.sync()`.
 * - Applies [DuplicateFilePolicy] (`AUTO_RENAME`, `SKIP`, `OVERWRITE_EXPLICIT` with `.bak` rollback).
 * - Failure on one file NEVER deletes or corrupts previously verified files.
 */
class FolderReconstructor(
    private val destinationBaseDir: File,
    private val integrityVerifier: FileIntegrityVerifier = FileIntegrityVerifier(),
    private val bufferSizeBytes: Int = 64 * 1024
) {
    private val canonicalBase: File by lazy {
        if (!destinationBaseDir.exists() && !destinationBaseDir.mkdirs()) {
            throw IOException("Tidak dapat membuat folder tujuan.")
        }
        destinationBaseDir.canonicalFile
    }

    /**
     * Resolves and strictly validates the root target directory and creates all declared
     * directories (including empty subdirectories).
     */
    fun prepareDirectoryStructure(
        rawManifest: FolderTransferManifest
    ): Pair<File, Int> {
        val manifest = FolderPathValidator.validateManifest(rawManifest).getOrThrow()
        val rootDir = resolveContainedChild(canonicalBase, manifest.rootFolderName)
        ensureDirectory(rootDir)

        var createdDirs = 1
        // Collect explicit directories AND parent directories implied by file paths
        val dirsToCreate = LinkedHashSet<String>()
        manifest.directoryEntries.forEach { dirsToCreate.add(it.relativePath) }
        manifest.fileEntries.forEach { entry ->
            val lastSlash = entry.relativePath.lastIndexOf('/')
            if (lastSlash > 0) {
                dirsToCreate.add(entry.relativePath.substring(0, lastSlash))
            }
        }

        dirsToCreate.sortedBy { it.count { ch -> ch == '/' } }.forEach { relDir ->
            val targetDir = resolveContainedChild(rootDir, relDir)
            if (!targetDir.exists()) {
                ensureDirectory(targetDir)
                createdDirs++
            } else if (!targetDir.isDirectory) {
                throw IOException("Konflik direktori dengan file yang sudah ada: $relDir")
            }
        }
        return rootDir to createdDirs
    }

    /**
     * Reconstructs a single file entry from [sourceStream] into [rootDir] with staging,
     * streaming SHA-256 verification, `fd.sync()`, and atomic commit per [duplicatePolicy].
     */
    fun writeAndVerifyFile(
        rootDir: File,
        transferId: String,
        entry: FolderManifestEntry,
        sourceStream: InputStream,
        expectedSha256Hex: String?,
        duplicatePolicy: DuplicateFilePolicy
    ): FolderFileOutcome {
        require(entry.type == FolderEntryType.FILE) { "Entri harus bertipe FILE." }
        val safeRel = try {
            FolderPathValidator.normalizeAndValidateRelativePath(entry.relativePath)
        } catch (e: Exception) {
            return FolderFileOutcome(
                entryId = entry.entryId,
                relativePath = entry.relativePath,
                status = FolderFileStatus.FAILED,
                errorMessage = e.message ?: "Path relatif tidak valid."
            )
        }

        val canonicalRoot = rootDir.canonicalFile
        ensureContained(canonicalBase, canonicalRoot)

        val targetFile = try {
            resolveContainedChild(canonicalRoot, safeRel)
        } catch (e: Exception) {
            return FolderFileOutcome(
                entryId = entry.entryId,
                relativePath = safeRel,
                status = FolderFileStatus.FAILED,
                errorMessage = e.message ?: "Lokasi tujuan berada di luar folder root."
            )
        }

        val parentDir = targetFile.parentFile ?: canonicalRoot
        if (!parentDir.exists() && !parentDir.mkdirs()) {
            return FolderFileOutcome(
                entryId = entry.entryId,
                relativePath = safeRel,
                status = FolderFileStatus.FAILED,
                errorMessage = "Gagal membuat subfolder tujuan."
            )
        }

        // Conflict resolution before staging
        val resolvedTarget = when {
            !targetFile.exists() -> targetFile
            duplicatePolicy == DuplicateFilePolicy.SKIP -> {
                return FolderFileOutcome(
                    entryId = entry.entryId,
                    relativePath = safeRel,
                    status = FolderFileStatus.SKIPPED,
                    savedRelativePath = safeRel,
                    verifiedBytes = 0L
                )
            }
            duplicatePolicy == DuplicateFilePolicy.AUTO_RENAME -> uniqueSiblingFile(targetFile)
            duplicatePolicy == DuplicateFilePolicy.OVERWRITE_EXPLICIT -> targetFile
            else -> uniqueSiblingFile(targetFile)
        }

        val safeTransferId = transferId.filter { it.isLetterOrDigit() || it == '_' || it == '-' }.ifBlank { "folder" }
        val safeEntryId = entry.entryId.filter { it.isLetterOrDigit() || it == '_' || it == '-' }.ifBlank { "entry" }
        val stagingFile = resolveContainedChild(parentDir, ".sharelish_tmp_${safeTransferId}_${safeEntryId}.part")
        var backupFile: File? = null

        return try {
            val digest = integrityVerifier.createSha256Digest()
            val buffer = ByteArray(bufferSizeBytes.coerceIn(4 * 1024, 256 * 1024))
            var totalRead = 0L

            FileOutputStream(stagingFile, false).use { fos ->
                while (true) {
                    val read = sourceStream.read(buffer)
                    if (read == -1) break
                    totalRead += read
                    if (totalRead > entry.sizeBytes) {
                        throw IOException("Ukuran data melebihi manifest untuk $safeRel.")
                    }
                    fos.write(buffer, 0, read)
                    digest.update(buffer, 0, read)
                }
                fos.flush()
                fos.fd.sync()
            }

            if (totalRead != entry.sizeBytes) {
                throw IOException("Ukuran file tidak cocok (diterima $totalRead, seharusnya ${entry.sizeBytes}).")
            }

            val actualSha = integrityVerifier.finalizeHex(digest)
            val expectedNormalized = expectedSha256Hex?.trim()?.lowercase().orEmpty()
                .ifBlank { entry.sha256Fingerprint.trim().lowercase() }
            if (expectedNormalized.isNotEmpty() &&
                !MessageDigest.isEqual(
                    expectedNormalized.toByteArray(Charsets.US_ASCII),
                    actualSha.toByteArray(Charsets.US_ASCII)
                )
            ) {
                throw IOException("Verifikasi SHA-256 gagal untuk $safeRel.")
            }

            // Atomic commit with backup/rollback when OVERWRITE_EXPLICIT replaces an existing file
            if (duplicatePolicy == DuplicateFilePolicy.OVERWRITE_EXPLICIT && resolvedTarget.exists()) {
                val bak = resolveContainedChild(parentDir, ".sharelish_bak_${safeTransferId}_${safeEntryId}.bak")
                if (bak.exists()) bak.delete()
                if (!resolvedTarget.renameTo(bak)) {
                    throw IOException("Gagal mencadangkan file lama sebelum menimpa.")
                }
                backupFile = bak
            }

            if (!stagingFile.renameTo(resolvedTarget)) {
                backupFile?.let { bak ->
                    if (!resolvedTarget.exists()) bak.renameTo(resolvedTarget)
                }
                throw IOException("Gagal memindahkan file terverifikasi ke lokasi akhir.")
            }

            backupFile?.let { runCatching { it.delete() } }

            val finalRel = resolvedTarget.canonicalFile.toRelativeString(canonicalRoot).replace(File.separatorChar, '/')
            FolderFileOutcome(
                entryId = entry.entryId,
                relativePath = safeRel,
                status = FolderFileStatus.VERIFIED_COMMITTED,
                savedRelativePath = finalRel,
                verifiedBytes = totalRead
            )
        } catch (e: Exception) {
            runCatching { stagingFile.delete() }
            backupFile?.let { bak ->
                if (!resolvedTarget.exists() && bak.exists()) {
                    runCatching { bak.renameTo(resolvedTarget) }
                }
            }
            FolderFileOutcome(
                entryId = entry.entryId,
                relativePath = safeRel,
                status = FolderFileStatus.FAILED,
                errorMessage = e.message ?: "Gagal menyimpan file."
            )
        }
    }

    /**
     * Removes any leftover `.sharelish_tmp_<transferId>_*.part` staging files inside [rootDir]
     * without touching any verified committed files.
     */
    fun cleanupStagingForTransfer(rootDir: File, transferId: String) {
        val safeTransferId = transferId.filter { it.isLetterOrDigit() || it == '_' || it == '-' }
        if (safeTransferId.isBlank() || !rootDir.isDirectory) return
        val prefix = ".sharelish_tmp_${safeTransferId}_"
        rootDir.walkTopDown().forEach { file ->
            if (file.isFile && file.name.startsWith(prefix) && file.name.endsWith(".part")) {
                runCatching { file.delete() }
            }
        }
    }

    private fun resolveContainedChild(base: File, relativePath: String): File {
        val canonicalParent = base.canonicalFile
        val candidate = File(canonicalParent, relativePath).canonicalFile
        ensureContained(canonicalParent, candidate)
        return candidate
    }

    private fun ensureContained(base: File, candidate: File) {
        val basePath = base.canonicalPath
        val candPath = candidate.canonicalPath
        if (candPath != basePath && !candPath.startsWith(basePath + File.separator)) {
            throw SecurityException("Akses path keluar dari direktori tujuan ditolak.")
        }
    }

    private fun ensureDirectory(dir: File) {
        if (!dir.exists() && !dir.mkdirs()) {
            throw IOException("Gagal membuat direktori: ${dir.name}")
        }
        if (!dir.isDirectory) {
            throw IOException("Path tujuan bukan direktori: ${dir.name}")
        }
    }

    private fun uniqueSiblingFile(existing: File): File {
        val parent = existing.parentFile ?: return existing
        val name = existing.name
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var counter = 1
        while (counter < 10_000) {
            val candidate = File(parent, "$stem ($counter)$ext")
            if (!candidate.exists()) return candidate
            counter++
        }
        return File(parent, "${stem}_${System.currentTimeMillis()}$ext")
    }
}

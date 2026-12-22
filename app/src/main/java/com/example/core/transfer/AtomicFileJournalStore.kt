package com.example.core.transfer

import com.example.core.storage.FileNameSanitizer
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Diagnostic outcome when reading a journal from disk.
 */
sealed interface JournalLoadResult {
    data class Loaded(
        val journal: ActiveTransferJournal,
        val recoveredFromBackup: Boolean = false,
        val migratedFromLegacyVersion: Int? = null
    ) : JournalLoadResult

    data object Missing : JournalLoadResult
    data class Corrupted(val reason: String) : JournalLoadResult
}

/**
 * Optional failure-injection hook used strictly for automated crash-consistency tests.
 */
fun interface JournalWriteHook {
    @Throws(IOException::class)
    fun beforeCommitTempFile(tempFile: File, targetFile: File)
}

/**
 * Crash-consistent, file-backed [TransferRecoveryStore] (Stage 4C).
 *
 * Guarantees:
 * - Writes every journal to a temporary `.tmp` file, calls `fd.sync()`, then atomically swaps it into place.
 * - Keeps a `.bak` copy of the previously verified journal so an abrupt crash or interrupted write
 *   never leaves an unreadable or half-written journal without fallback recovery.
 * - Verifies trailing SHA-256 checksum via [ResumeJournalCodec] v2 on every read and safely migrates v1.
 * - Stores NO private keys, NO TLS session tokens, NO passwords, and NO raw IP/port endpoints.
 * - Serializes writes per store instance with a lock so concurrent updates never race.
 */
class AtomicFileJournalStore(
    private val journalDirectory: File,
    private val writeHook: JournalWriteHook? = null
) : TransferRecoveryStore {

    private val lock = ReentrantLock()

    private fun ensureDir(): File {
        if (!journalDirectory.exists() && !journalDirectory.mkdirs()) {
            throw IOException("Gagal membuat direktori jurnal pemulihan ShareLish.")
        }
        return journalDirectory.canonicalFile
    }

    private fun isInsideDir(base: File, target: File): Boolean {
        val prefix = if (base.path.endsWith(File.separator)) base.path else base.path + File.separator
        return target.path.startsWith(prefix)
    }

    private fun resolveFile(name: String): File {
        val base = ensureDir()
        val safeName = FileNameSanitizer.sanitize(name)
        val file = File(base, safeName).canonicalFile
        if (!isInsideDir(base, file)) {
            throw SecurityException("Lokasi file jurnal di luar folder aman.")
        }
        return file
    }

    private fun activeJournalFile(): File = resolveFile(ACTIVE_JOURNAL_FILE)

    private fun resumableJournalFile(transferId: String): File {
        val safeId = FileNameSanitizer.sanitize(transferId)
        return resolveFile("${RESUMABLE_PREFIX}${safeId}$JOURNAL_EXT")
    }

    private fun backupFileOf(target: File): File = File(target.parentFile, "${target.name}$BAK_EXT")

    private fun tempFileOf(target: File): File = File(target.parentFile, "${target.name}$TMP_EXT")

    @Throws(IOException::class)
    private fun writeAtomically(target: File, journal: ActiveTransferJournal) {
        val base = ensureDir()
        val canonicalTarget = target.canonicalFile
        if (!isInsideDir(base, canonicalTarget)) {
            throw SecurityException("Lokasi penulisan jurnal tidak valid.")
        }
        val payloadBytes = ResumeJournalCodec.encodeBytes(journal)
        val tempFile = tempFileOf(canonicalTarget)
        val backupFile = backupFileOf(canonicalTarget)

        // 1. Write complete payload to temp file and sync to disk before touching target.
        FileOutputStream(tempFile, false).use { fos ->
            fos.write(payloadBytes)
            fos.flush()
            fos.fd.sync()
        }

        // Optional test hook to simulate process death / power loss mid-write.
        writeHook?.beforeCommitTempFile(tempFile, canonicalTarget)

        // 2. Preserve previous valid journal as .bak before swapping in the new version.
        if (canonicalTarget.exists() && canonicalTarget.isFile) {
            if (backupFile.exists()) backupFile.delete()
            if (!canonicalTarget.renameTo(backupFile)) {
                // Fallback copy if rename fails on certain filesystems.
                FileInputStream(canonicalTarget).use { input ->
                    FileOutputStream(backupFile, false).use { output ->
                        input.copyTo(output)
                        output.flush()
                        output.fd.sync()
                    }
                }
            }
        }

        // 3. Atomic swap of synced temp file into target path.
        if (!tempFile.renameTo(canonicalTarget)) {
            // Attempt to restore previous valid journal immediately.
            if (backupFile.exists() && !canonicalTarget.exists()) {
                backupFile.renameTo(canonicalTarget)
            }
            throw IOException("Gagal mengganti file jurnal secara atomik.")
        }
    }

    fun loadWithDiagnostics(target: File): JournalLoadResult {
        val primaryDecode = readAndDecode(target)
        if (primaryDecode is JournalDecodeResult.Success) {
            // Clean up any leftover .tmp file once a valid primary journal is confirmed.
            runCatching { tempFileOf(target).takeIf { it.exists() }?.delete() }
            return JournalLoadResult.Loaded(
                journal = primaryDecode.journal,
                recoveredFromBackup = false,
                migratedFromLegacyVersion = primaryDecode.migratedFromVersion
            )
        }

        val backupFile = backupFileOf(target)
        val backupDecode = readAndDecode(backupFile)
        if (backupDecode is JournalDecodeResult.Success) {
            // Restore valid backup into primary slot defensively.
            runCatching {
                val restoredTemp = tempFileOf(target)
                FileInputStream(backupFile).use { input ->
                    FileOutputStream(restoredTemp, false).use { output ->
                        input.copyTo(output)
                        output.flush()
                        output.fd.sync()
                    }
                }
                if (target.exists()) target.delete()
                restoredTemp.renameTo(target)
            }
            return JournalLoadResult.Loaded(
                journal = backupDecode.journal,
                recoveredFromBackup = true,
                migratedFromLegacyVersion = backupDecode.migratedFromVersion
            )
        }

        return if (!target.exists() && !backupFile.exists()) {
            JournalLoadResult.Missing
        } else {
            val reason = (primaryDecode as? JournalDecodeResult.Corrupted)?.reason
                ?: "File jurnal utama dan cadangan rusak."
            JournalLoadResult.Corrupted(reason)
        }
    }

    private fun readAndDecode(file: File): JournalDecodeResult {
        if (!file.exists() || !file.isFile) return JournalDecodeResult.Empty
        val bytes = runCatching { file.readBytes() }.getOrElse {
            return JournalDecodeResult.Corrupted("Gagal membaca file jurnal: ${it.message}")
        }
        return ResumeJournalCodec.decodeBytesWithDiagnostics(bytes)
    }

    fun cleanupLeftoverTempFiles(): Int = lock.withLock {
        val dir = runCatching { ensureDir() }.getOrNull() ?: return@withLock 0
        val files = dir.listFiles() ?: return@withLock 0
        var removed = 0
        for (file in files) {
            if (file.isFile && file.name.endsWith(TMP_EXT)) {
                if (file.delete()) removed++
            }
        }
        removed
    }

    override suspend fun saveActiveJournal(journal: ActiveTransferJournal) = lock.withLock {
        writeAtomically(activeJournalFile(), journal)
    }

    override suspend fun readActiveJournal(): ActiveTransferJournal? = lock.withLock {
        when (val res = loadWithDiagnostics(activeJournalFile())) {
            is JournalLoadResult.Loaded -> res.journal
            else -> null
        }
    }

    override suspend fun clearActiveJournal() = lock.withLock {
        val target = activeJournalFile()
        runCatching { target.delete() }
        runCatching { backupFileOf(target).delete() }
        runCatching { tempFileOf(target).delete() }
        Unit
    }

    override suspend fun saveResumableJournal(journal: ActiveTransferJournal) = lock.withLock {
        writeAtomically(resumableJournalFile(journal.transferId), journal)
    }

    override suspend fun readResumableJournal(transferId: String): ActiveTransferJournal? = lock.withLock {
        when (val res = loadWithDiagnostics(resumableJournalFile(transferId))) {
            is JournalLoadResult.Loaded -> res.journal
            else -> null
        }
    }

    fun readResumableDiagnostics(transferId: String): JournalLoadResult = lock.withLock {
        loadWithDiagnostics(resumableJournalFile(transferId))
    }

    override suspend fun readAllResumableJournals(): List<ActiveTransferJournal> = lock.withLock {
        val dir = runCatching { ensureDir() }.getOrNull() ?: return@withLock emptyList()
        val files = dir.listFiles() ?: return@withLock emptyList()
        val seenIds = HashSet<String>()
        val results = ArrayList<ActiveTransferJournal>()
        for (file in files) {
            if (!file.isFile || !file.name.startsWith(RESUMABLE_PREFIX)) continue
            if (!file.name.endsWith(JOURNAL_EXT)) continue
            val loaded = loadWithDiagnostics(file) as? JournalLoadResult.Loaded ?: continue
            if (seenIds.add(loaded.journal.transferId)) {
                results.add(loaded.journal)
            }
        }
        results.sortedByDescending { it.lastUpdatedAtMillis }
    }

    override suspend fun removeResumableJournal(transferId: String) = lock.withLock {
        val target = resumableJournalFile(transferId)
        runCatching { target.delete() }
        runCatching { backupFileOf(target).delete() }
        runCatching { tempFileOf(target).delete() }
        val activeTarget = activeJournalFile()
        val active = (loadWithDiagnostics(activeTarget) as? JournalLoadResult.Loaded)?.journal
        if (active?.transferId == transferId) {
            runCatching { activeTarget.delete() }
            runCatching { backupFileOf(activeTarget).delete() }
            runCatching { tempFileOf(activeTarget).delete() }
        }
        Unit
    }

    /**
     * Quick safety audit helper verifying persisted journal bytes contain no obvious secret/IP markers.
     */
    fun rawJournalTextForAudit(transferId: String): String = lock.withLock {
        val target = resumableJournalFile(transferId)
        if (!target.exists()) return@withLock ""
        String(target.readBytes(), StandardCharsets.ISO_8859_1)
    }

    companion object {
        private const val ACTIVE_JOURNAL_FILE = "active_transfer.slrj"
        private const val RESUMABLE_PREFIX = "resumable_"
        private const val JOURNAL_EXT = ".slrj"
        private const val TMP_EXT = ".tmp"
        private const val BAK_EXT = ".bak"
    }
}

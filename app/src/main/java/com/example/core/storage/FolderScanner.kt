package com.example.core.storage

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.example.core.transfer.FolderEntryType
import com.example.core.transfer.FolderManifestEntry
import com.example.core.transfer.FolderPathValidator
import com.example.core.transfer.FolderScanSummary
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * Abstraction over a folder tree node so scanning logic works identically on Android SAF
 * (`DocumentsContract`) and local directories in JVM unit tests.
 */
interface FolderNode {
    val name: String
    val referenceId: String
    val isDirectory: Boolean
    val isReadable: Boolean
    val isVirtualOrSymlink: Boolean
    val sizeBytes: Long
    val lastModifiedMillis: Long
    val mimeType: String
    val canonicalKey: String

    fun listChildren(): List<FolderNode>
}

sealed interface FolderScanResult {
    data class Success(val summary: FolderScanSummary) : FolderScanResult
    data object PermissionRevoked : FolderScanResult
    data class Failed(val reason: String) : FolderScanResult
}

/**
 * Scans a [FolderNode] tree into a validated, deterministic [FolderScanSummary].
 *
 * Safeguards:
 * - Skips symlinks & virtual provider documents (never follows links outside source root).
 * - Detects directory cycles via [visitedCanonicalKeys].
 * - Enforces depth, entry count, and path-length limits matching [FolderPathValidator].
 * - Handles unreadable children gracefully without aborting the entire folder scan.
 * - Preserves empty directories explicitly as [FolderEntryType.DIRECTORY] entries.
 */
class FolderScanner(
    private val maxEntries: Int = FolderPathValidator.MAX_ENTRIES,
    private val maxDepth: Int = FolderPathValidator.MAX_DEPTH
) {
    fun scan(root: FolderNode): FolderScanResult {
        return try {
            if (!root.isReadable || !root.isDirectory) {
                return FolderScanResult.PermissionRevoked
            }

            val rootName = FolderPathValidator.sanitizeRootFolderName(root.name)
            val entries = ArrayList<FolderManifestEntry>()
            val visitedDirs = HashSet<String>()
            val unreadableSamples = ArrayList<String>()
            var unreadableCount = 0
            var skippedUnsupported = 0
            var fileCount = 0
            var dirCount = 0
            var totalBytes = 0L
            var seq = 0

            fun nextEntryId(isDir: Boolean): String {
                seq++
                return if (isDir) "d$seq" else "f$seq"
            }

            fun traverse(node: FolderNode, parentRelativePath: String, depth: Int) {
                if (depth > maxDepth) {
                    throw IllegalStateException("Kedalaman folder melebihi batas maksimum ($maxDepth).")
                }
                if (!visitedDirs.add(node.canonicalKey)) {
                    // Cycle / symlink loop guard
                    skippedUnsupported++
                    return
                }
                val children = try {
                    node.listChildren().sortedBy { it.name }
                } catch (_: SecurityException) {
                    throw PermissionRevokedSignal()
                } catch (_: Exception) {
                    unreadableCount++
                    if (unreadableSamples.size < 5) {
                        unreadableSamples.add(node.name)
                    }
                    return
                }

                for (child in children) {
                    if (entries.size >= maxEntries) {
                        throw IllegalStateException("Jumlah item folder melebihi batas maksimum ($maxEntries).")
                    }
                    if (child.isVirtualOrSymlink) {
                        skippedUnsupported++
                        continue
                    }
                    val childRel = if (parentRelativePath.isEmpty()) {
                        child.name
                    } else {
                        "$parentRelativePath/${child.name}"
                    }
                    val normalizedRel = try {
                        FolderPathValidator.normalizeAndValidateRelativePath(
                            rawPath = childRel,
                            maxDepth = maxDepth
                        )
                    } catch (_: Exception) {
                        unreadableCount++
                        if (unreadableSamples.size < 5) unreadableSamples.add(child.name)
                        continue
                    }

                    if (!child.isReadable) {
                        unreadableCount++
                        if (unreadableSamples.size < 5) unreadableSamples.add(normalizedRel)
                        continue
                    }

                    if (child.isDirectory) {
                        dirCount++
                        entries.add(
                            FolderManifestEntry(
                                entryId = nextEntryId(isDir = true),
                                relativePath = normalizedRel,
                                type = FolderEntryType.DIRECTORY,
                                sizeBytes = 0L,
                                mimeType = FolderManifestEntry.MIME_DIRECTORY,
                                sourceRef = child.referenceId,
                                sourceLastModifiedMillis = child.lastModifiedMillis
                            )
                        )
                        traverse(child, normalizedRel, depth + 1)
                    } else {
                        val safeSize = child.sizeBytes.coerceAtLeast(0L)
                        fileCount++
                        totalBytes += safeSize
                        entries.add(
                            FolderManifestEntry(
                                entryId = nextEntryId(isDir = false),
                                relativePath = normalizedRel,
                                type = FolderEntryType.FILE,
                                sizeBytes = safeSize,
                                mimeType = child.mimeType.ifBlank { FolderManifestEntry.DEFAULT_MIME_TYPE },
                                sourceRef = child.referenceId,
                                sourceLastModifiedMillis = child.lastModifiedMillis
                            )
                        )
                    }
                }
            }

            traverse(root, parentRelativePath = "", depth = 1)

            FolderScanResult.Success(
                FolderScanSummary(
                    rootUri = root.referenceId,
                    rootFolderName = rootName,
                    entries = entries,
                    fileCount = fileCount,
                    directoryCount = dirCount,
                    totalSizeBytes = totalBytes,
                    unreadableCount = unreadableCount,
                    unreadableSampleNames = unreadableSamples,
                    skippedUnsupportedCount = skippedUnsupported
                )
            )
        } catch (_: PermissionRevokedSignal) {
            FolderScanResult.PermissionRevoked
        } catch (_: SecurityException) {
            FolderScanResult.PermissionRevoked
        } catch (e: Exception) {
            FolderScanResult.Failed(e.message ?: "Gagal memindai folder sumber.")
        }
    }

    /**
     * Checks whether any file in [entries] changed size or lastModified timestamp compared
     * to a live rescan of [root]. Avoids expensive re-hashing when unchanged.
     */
    fun detectSourceChanges(root: FolderNode, entries: List<FolderManifestEntry>): List<String> {
        val currentScan = when (val res = scan(root)) {
            is FolderScanResult.Success -> res.summary.entries
            else -> return entries.filter { it.type == FolderEntryType.FILE }.map { it.relativePath }
        }
        val currentByPath = currentScan
            .filter { it.type == FolderEntryType.FILE }
            .associateBy { it.relativePath }

        return entries
            .filter { it.type == FolderEntryType.FILE }
            .filter { expected ->
                val live = currentByPath[expected.relativePath]
                live == null ||
                    live.sizeBytes != expected.sizeBytes ||
                    (expected.sourceLastModifiedMillis > 0L &&
                        live.sourceLastModifiedMillis > 0L &&
                        live.sourceLastModifiedMillis != expected.sourceLastModifiedMillis)
            }
            .map { it.relativePath }
    }

    private class PermissionRevokedSignal : RuntimeException()
}

/**
 * Pure-JVM [FolderNode] implementation backed by [java.io.File].
 * Explicitly detects symbolic links via NIO [Files.isSymbolicLink] so links are never followed.
 */
class LocalFileFolderNode(
    private val file: File
) : FolderNode {
    override val name: String get() = file.name
    override val referenceId: String get() = file.absolutePath
    override val isDirectory: Boolean get() = file.isDirectory
    override val isReadable: Boolean get() = file.exists() && file.canRead()
    override val isVirtualOrSymlink: Boolean
        get() = runCatching { Files.isSymbolicLink(file.toPath()) }.getOrDefault(false) ||
            (!Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                !Files.isDirectory(file.toPath(), LinkOption.NOFOLLOW_LINKS))
    override val sizeBytes: Long get() = if (file.isFile) file.length() else 0L
    override val lastModifiedMillis: Long get() = file.lastModified()
    override val mimeType: String
        get() = if (file.isDirectory) FolderManifestEntry.MIME_DIRECTORY else FolderManifestEntry.DEFAULT_MIME_TYPE
    override val canonicalKey: String
        get() = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)

    override fun listChildren(): List<FolderNode> {
        val children = file.listFiles() ?: return emptyList()
        return children.map { LocalFileFolderNode(it) }
    }
}

/**
 * Fast Android SAF tree node backed directly by `DocumentsContract` cursor queries
 * (avoids slow N+1 `DocumentFile.listFiles()` overhead on large folders).
 * Skips virtual documents and never requires broad storage permissions.
 */
class AndroidSafFolderScanner(
    private val context: Context,
    private val scanner: FolderScanner = FolderScanner()
) {
    fun scanTreeUri(treeUri: Uri): FolderScanResult {
        return try {
            val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val rootDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)
            val meta = querySingleDocument(rootDocUri)
                ?: return FolderScanResult.PermissionRevoked

            val rootNode = SafNode(
                context = context,
                treeUri = treeUri,
                documentId = rootDocId,
                name = meta.name,
                isDirectory = meta.isDirectory,
                isReadable = true,
                isVirtualOrSymlink = meta.isVirtual,
                sizeBytes = meta.sizeBytes,
                lastModifiedMillis = meta.lastModifiedMillis,
                mimeType = meta.mimeType
            )
            scanner.scan(rootNode)
        } catch (_: SecurityException) {
            FolderScanResult.PermissionRevoked
        } catch (e: Exception) {
            FolderScanResult.Failed(e.message ?: "Tidak dapat membaca folder SAF.")
        }
    }

    private data class DocMeta(
        val name: String,
        val isDirectory: Boolean,
        val isVirtual: Boolean,
        val sizeBytes: Long,
        val lastModifiedMillis: Long,
        val mimeType: String
    )

    private fun querySingleDocument(docUri: Uri): DocMeta? {
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            DocumentsContract.Document.COLUMN_FLAGS
        )
        return context.contentResolver.query(docUri, projection, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val name = cursor.getString(0).orEmpty()
            val mime = cursor.getString(1).orEmpty()
            val size = if (cursor.isNull(2)) 0L else cursor.getLong(2).coerceAtLeast(0L)
            val lastMod = if (cursor.isNull(3)) 0L else cursor.getLong(3)
            val flags = if (cursor.isNull(4)) 0 else cursor.getInt(4)
            val isVirtual = (flags and DocumentsContract.Document.FLAG_VIRTUAL_DOCUMENT) != 0
            DocMeta(
                name = name,
                isDirectory = mime == DocumentsContract.Document.MIME_TYPE_DIR,
                isVirtual = isVirtual,
                sizeBytes = size,
                lastModifiedMillis = lastMod,
                mimeType = mime
            )
        }
    }

    private class SafNode(
        private val context: Context,
        private val treeUri: Uri,
        private val documentId: String,
        override val name: String,
        override val isDirectory: Boolean,
        override val isReadable: Boolean,
        override val isVirtualOrSymlink: Boolean,
        override val sizeBytes: Long,
        override val lastModifiedMillis: Long,
        override val mimeType: String
    ) : FolderNode {
        override val referenceId: String
            get() = DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId).toString()

        override val canonicalKey: String
            get() = "${treeUri.authority}|$documentId"

        override fun listChildren(): List<FolderNode> {
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, documentId)
            val projection = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                DocumentsContract.Document.COLUMN_FLAGS
            )
            val results = ArrayList<FolderNode>()
            context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    val childDocId = cursor.getString(0) ?: continue
                    val childName = cursor.getString(1).orEmpty()
                    val mime = cursor.getString(2).orEmpty()
                    val size = if (cursor.isNull(3)) 0L else cursor.getLong(3).coerceAtLeast(0L)
                    val lastMod = if (cursor.isNull(4)) 0L else cursor.getLong(4)
                    val flags = if (cursor.isNull(5)) 0 else cursor.getInt(5)
                    val isVirtual = (flags and DocumentsContract.Document.FLAG_VIRTUAL_DOCUMENT) != 0
                    val isDir = mime == DocumentsContract.Document.MIME_TYPE_DIR
                    results.add(
                        SafNode(
                            context = context,
                            treeUri = treeUri,
                            documentId = childDocId,
                            name = childName,
                            isDirectory = isDir,
                            isReadable = true,
                            isVirtualOrSymlink = isVirtual,
                            sizeBytes = size,
                            lastModifiedMillis = lastMod,
                            mimeType = mime
                        )
                    )
                }
            }
            return results
        }
    }
}

package com.example.core.transfer

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import com.example.core.storage.FileNameSanitizer
import java.util.UUID

/**
 * Extracts metadata (name, size, MIME type) from Android Storage Access Framework URIs
 * without loading any file bytes into RAM and without restricting file extensions.
 */
class AndroidFileSelectionHelper(
    private val context: Context
) {
    fun resolveSelectedFiles(uris: List<Uri>): List<SelectedLocalFile> {
        val resolver = context.contentResolver
        return uris.mapNotNull { uri ->
            // Best-effort persistable read permission when supported by provider
            runCatching {
                resolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }

            var displayName: String? = null
            var sizeBytes = -1L

            runCatching {
                resolver.query(
                    uri,
                    arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                    null,
                    null,
                    null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                            displayName = cursor.getString(nameIdx)
                        }
                        val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                            sizeBytes = cursor.getLong(sizeIdx)
                        }
                    }
                }
            }

            // Fallback to openAssetFileDescriptor for size if provider didn't supply OpenableColumns.SIZE
            if (sizeBytes < 0L) {
                sizeBytes = runCatching {
                    resolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                        afd.length.takeIf { it >= 0L } ?: -1L
                    } ?: -1L
                }.getOrDefault(-1L)
            }

            // Skip unreadable/unknown-length virtual streams that cannot be safely manifested
            if (sizeBytes < 0L) return@mapNotNull null

            val safeName = FileNameSanitizer.sanitize(
                displayName ?: uri.lastPathSegment ?: "file_sharelish"
            )
            val mimeType = runCatching { resolver.getType(uri) }.getOrNull()
                ?.take(TransferManifestCodec.MAX_MIME_LENGTH)
                ?: "application/octet-stream"

            SelectedLocalFile(
                fileId = UUID.randomUUID().toString().replace("-", "").take(12),
                uriString = uri.toString(),
                displayName = safeName,
                sizeBytes = sizeBytes,
                mimeType = mimeType
            )
        }
    }
}

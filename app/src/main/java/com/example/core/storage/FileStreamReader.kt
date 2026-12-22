package com.example.core.storage

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile

class SourcePermissionRevokedException(message: String, cause: Throwable? = null) : IOException(message, cause)

data class SourceFileMetadata(
    val exists: Boolean,
    val sizeBytes: Long,
    val lastModifiedMillis: Long = 0L,
    val permissionRevoked: Boolean = false
)

/**
 * Abstraction for opening a source file as a bounded buffered stream.
 * Never exposes `readAllBytes()` to prevent OutOfMemoryError on large files.
 */
interface FileStreamReader {
    @Throws(IOException::class)
    fun openBufferedStream(sourceRef: String, bufferSizeBytes: Int = DEFAULT_BUFFER_BYTES): BufferedInputStream

    fun inspectSource(sourceRef: String): SourceFileMetadata =
        SourceFileMetadata(exists = false, sizeBytes = -1L, lastModifiedMillis = 0L)

    @Throws(IOException::class)
    fun readChunkAt(
        sourceRef: String,
        offsetBytes: Long,
        length: Int,
        destination: ByteArray
    ): Int {
        openBufferedStream(sourceRef, length.coerceAtLeast(4 * 1024)).use { stream ->
            var skipped = 0L
            while (skipped < offsetBytes) {
                val n = stream.skip(offsetBytes - skipped)
                if (n <= 0L) {
                    if (stream.read() < 0) return -1
                    skipped += 1L
                } else {
                    skipped += n
                }
            }
            var total = 0
            while (total < length) {
                val read = stream.read(destination, total, length - total)
                if (read <= 0) break
                total += read
            }
            return if (total == 0) -1 else total
        }
    }

    companion object {
        const val DEFAULT_BUFFER_BYTES = 64 * 1024
    }
}

/**
 * Pure JVM implementation reading from local filesystem paths (used in unit/loopback tests).
 */
class LocalFileStreamReader : FileStreamReader {
    override fun openBufferedStream(sourceRef: String, bufferSizeBytes: Int): BufferedInputStream {
        val file = File(sourceRef)
        if (!file.exists() || !file.isFile) {
            throw FileNotFoundException("File sumber tidak tersedia: ${file.name}")
        }
        if (!file.canRead()) {
            throw SourcePermissionRevokedException("Izin baca file sumber tidak tersedia: ${file.name}")
        }
        return BufferedInputStream(FileInputStream(file), bufferSizeBytes.coerceAtLeast(4 * 1024))
    }

    override fun inspectSource(sourceRef: String): SourceFileMetadata {
        val file = File(sourceRef)
        if (!file.exists() || !file.isFile) {
            return SourceFileMetadata(exists = false, sizeBytes = -1L, lastModifiedMillis = 0L)
        }
        if (!file.canRead()) {
            return SourceFileMetadata(exists = true, sizeBytes = -1L, lastModifiedMillis = 0L, permissionRevoked = true)
        }
        return SourceFileMetadata(
            exists = true,
            sizeBytes = file.length(),
            lastModifiedMillis = file.lastModified()
        )
    }

    override fun readChunkAt(
        sourceRef: String,
        offsetBytes: Long,
        length: Int,
        destination: ByteArray
    ): Int {
        val file = File(sourceRef)
        if (!file.exists() || !file.isFile) {
            throw FileNotFoundException("File sumber tidak tersedia: ${file.name}")
        }
        if (!file.canRead()) {
            throw SourcePermissionRevokedException("Izin baca file sumber tidak tersedia: ${file.name}")
        }
        RandomAccessFile(file, "r").use { raf ->
            if (offsetBytes >= raf.length()) return -1
            raf.seek(offsetBytes)
            val toRead = minOf(length.toLong(), raf.length() - offsetBytes).toInt()
            raf.readFully(destination, 0, toRead)
            return toRead
        }
    }
}

/**
 * Android SAF ContentResolver implementation reading content:// URIs incrementally without RAM buffering.
 */
class AndroidSafFileStreamReader(
    private val context: Context
) : FileStreamReader {
    override fun openBufferedStream(sourceRef: String, bufferSizeBytes: Int): BufferedInputStream {
        val uri = Uri.parse(sourceRef)
        val rawStream: InputStream = try {
            context.contentResolver.openInputStream(uri)
        } catch (e: SecurityException) {
            throw SourcePermissionRevokedException("Izin baca file sumber sudah dicabut.", e)
        } catch (e: FileNotFoundException) {
            throw FileNotFoundException("File sumber tidak lagi ditemukan.")
        } ?: throw FileNotFoundException("File sumber tidak dapat dibuka.")

        return BufferedInputStream(rawStream, bufferSizeBytes.coerceAtLeast(4 * 1024))
    }

    override fun inspectSource(sourceRef: String): SourceFileMetadata {
        val uri = Uri.parse(sourceRef)
        val projection = arrayOf(
            android.provider.OpenableColumns.SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
        return try {
            context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use SourceFileMetadata(false, -1L, 0L)
                val sizeIdx = cursor.getColumnIndex(android.provider.OpenableColumns.SIZE)
                val modIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                val size = if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) cursor.getLong(sizeIdx) else -1L
                val lastMod = if (modIdx >= 0 && !cursor.isNull(modIdx)) cursor.getLong(modIdx) else 0L
                SourceFileMetadata(exists = true, sizeBytes = size, lastModifiedMillis = lastMod)
            } ?: SourceFileMetadata(false, -1L, 0L)
        } catch (_: SecurityException) {
            SourceFileMetadata(exists = true, sizeBytes = -1L, lastModifiedMillis = 0L, permissionRevoked = true)
        } catch (_: Throwable) {
            SourceFileMetadata(false, -1L, 0L)
        }
    }
}

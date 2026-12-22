package com.example.core.transfer

import com.example.core.network.tcp.ProtocolErrorCode
import com.example.core.network.tcp.ProtocolException
import com.example.core.network.tcp.TransferProtocol
import com.example.core.storage.FileIntegrityVerifier
import com.example.core.storage.FileNameSanitizer
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.nio.charset.StandardCharsets

/**
 * Single file entry inside a versioned [TransferManifest].
 * [expectedSha256] may be empty if computed lazily during streaming and finalized at FILE_END.
 */
data class TransferFileEntry(
    val fileId: String,
    val fileName: String,
    val sizeBytes: Long,
    val mimeType: String,
    val relativePath: String = "",
    val expectedSha256: String = ""
)

/**
 * Pre-transfer manifest transmitted over the framed TCP channel before any file bytes are sent.
 */
data class TransferManifest(
    val transferId: String,
    val sessionId: String,
    val files: List<TransferFileEntry>
) {
    val fileCount: Int get() = files.size
    val totalBytes: Long get() = files.sumOf { it.sizeBytes }
}

/**
 * Strict validator and binary serializer for [TransferManifest].
 */
object TransferManifestCodec {
    const val MAX_FILES_PER_TRANSFER = 500
    const val MAX_SINGLE_FILE_BYTES = 10L * 1024L * 1024L * 1024L // 10 GiB policy cap
    const val MAX_TOTAL_TRANSFER_BYTES = 50L * 1024L * 1024L * 1024L // 50 GiB policy cap
    const val MAX_ID_LENGTH = 64
    const val MAX_MIME_LENGTH = 128
    const val MAX_RELATIVE_PATH_LENGTH = 180
    const val MAX_MANIFEST_BYTES = 128 * 1024 // 128 KiB cap

    private val shaVerifier = FileIntegrityVerifier()

    fun validate(manifest: TransferManifest): Result<Unit> = runCatching {
        require(manifest.transferId.isNotBlank() && manifest.transferId.length <= MAX_ID_LENGTH) {
            "Transfer ID tidak valid."
        }
        require(manifest.sessionId.isNotBlank() && manifest.sessionId.length <= MAX_ID_LENGTH) {
            "Session ID tidak valid."
        }
        require(manifest.files.isNotEmpty()) {
            "Daftar file tidak boleh kosong."
        }
        require(manifest.files.size <= MAX_FILES_PER_TRANSFER) {
            "Jumlah file melebihi batas maksimum ($MAX_FILES_PER_TRANSFER file)."
        }

        val seenIds = HashSet<String>(manifest.files.size)
        var runningTotal = 0L

        for (entry in manifest.files) {
            require(entry.fileId.isNotBlank() && entry.fileId.length <= MAX_ID_LENGTH) {
                "File ID tidak valid."
            }
            require(seenIds.add(entry.fileId)) {
                "File ID duplikat ditemukan dalam manifest."
            }

            // Strictly block path traversal, separators, control chars, and excessive length.
            FileNameSanitizer.validateSafeFileNameOrThrow(entry.fileName)

            require(entry.sizeBytes >= 0L) {
                "Ukuran file tidak boleh negatif."
            }
            require(entry.sizeBytes <= MAX_SINGLE_FILE_BYTES) {
                "Ukuran file '${entry.fileName}' melebihi batas kebijakan aplikasi."
            }

            require(entry.mimeType.length <= MAX_MIME_LENGTH) {
                "MIME type terlalu panjang."
            }

            if (entry.relativePath.isNotEmpty()) {
                require(entry.relativePath.length <= MAX_RELATIVE_PATH_LENGTH) {
                    "Identitas relatif terlalu panjang."
                }
                require(!FileNameSanitizer.containsPathTraversal(entry.relativePath)) {
                    "Identitas relatif mengandung path traversal tidak aman."
                }
            }

            if (entry.expectedSha256.isNotEmpty()) {
                require(shaVerifier.isValidSha256Hex(entry.expectedSha256)) {
                    "Format checksum SHA-256 tidak valid."
                }
            }

            if (Long.MAX_VALUE - runningTotal < entry.sizeBytes) {
                throw IllegalArgumentException("Total ukuran transfer tidak valid.")
            }
            runningTotal += entry.sizeBytes
        }

        require(runningTotal <= MAX_TOTAL_TRANSFER_BYTES) {
            "Total ukuran transfer melebihi batas kebijakan aplikasi."
        }
    }

    fun encode(manifest: TransferManifest): ByteArray {
        validate(manifest).getOrElse { error ->
            throw ProtocolException(
                ProtocolErrorCode.MALFORMED_PAYLOAD,
                error.message ?: "Manifest tidak valid.",
                error
            )
        }

        val baos = ByteArrayOutputStream()
        val dos = DataOutputStream(baos)
        writeUtf8(dos, manifest.transferId, MAX_ID_LENGTH * 2)
        writeUtf8(dos, manifest.sessionId, MAX_ID_LENGTH * 2)
        dos.writeInt(manifest.files.size)

        for (entry in manifest.files) {
            writeUtf8(dos, entry.fileId, MAX_ID_LENGTH * 2)
            writeUtf8(dos, entry.fileName, FileNameSanitizer.MAX_FILENAME_UTF8_BYTES)
            dos.writeLong(entry.sizeBytes)
            writeUtf8(dos, entry.mimeType, MAX_MIME_LENGTH * 2)
            writeUtf8(dos, entry.relativePath, MAX_RELATIVE_PATH_LENGTH * 2)
            writeUtf8(dos, entry.expectedSha256, FileIntegrityVerifier.SHA256_HEX_LENGTH)
        }
        dos.flush()

        val bytes = baos.toByteArray()
        if (bytes.size > MAX_MANIFEST_BYTES || bytes.size > TransferProtocol.MAX_PAYLOAD_BYTES) {
            throw ProtocolException(
                ProtocolErrorCode.PAYLOAD_TOO_LARGE,
                "Ukuran manifest melebihi batas yang diizinkan."
            )
        }
        return bytes
    }

    fun decode(payload: ByteArray): TransferManifest {
        if (payload.size > MAX_MANIFEST_BYTES) {
            throw ProtocolException(
                ProtocolErrorCode.PAYLOAD_TOO_LARGE,
                "Ukuran manifest melebihi batas maksimum."
            )
        }
        val dis = DataInputStream(ByteArrayInputStream(payload))
        return try {
            val transferId = readUtf8(dis, MAX_ID_LENGTH * 2)
            val sessionId = readUtf8(dis, MAX_ID_LENGTH * 2)
            val count = dis.readInt()
            if (count <= 0 || count > MAX_FILES_PER_TRANSFER) {
                throw ProtocolException(
                    ProtocolErrorCode.MALFORMED_PAYLOAD,
                    "Jumlah file manifest tidak valid: $count"
                )
            }
            val files = buildList(count) {
                repeat(count) {
                    val fileId = readUtf8(dis, MAX_ID_LENGTH * 2)
                    val fileName = readUtf8(dis, FileNameSanitizer.MAX_FILENAME_UTF8_BYTES)
                    val sizeBytes = dis.readLong()
                    val mimeType = readUtf8(dis, MAX_MIME_LENGTH * 2)
                    val relativePath = readUtf8(dis, MAX_RELATIVE_PATH_LENGTH * 2)
                    val expectedSha256 = readUtf8(dis, FileIntegrityVerifier.SHA256_HEX_LENGTH)
                    add(
                        TransferFileEntry(
                            fileId = fileId,
                            fileName = fileName,
                            sizeBytes = sizeBytes,
                            mimeType = mimeType,
                            relativePath = relativePath,
                            expectedSha256 = expectedSha256
                        )
                    )
                }
            }
            if (dis.available() != 0) {
                throw ProtocolException(
                    ProtocolErrorCode.MALFORMED_PAYLOAD,
                    "Byte tambahan tidak terduga pada manifest."
                )
            }
            val manifest = TransferManifest(
                transferId = transferId,
                sessionId = sessionId,
                files = files
            )
            validate(manifest).getOrElse { err ->
                throw ProtocolException(
                    ProtocolErrorCode.MALFORMED_PAYLOAD,
                    err.message ?: "Isi manifest tidak valid.",
                    err
                )
            }
            manifest
        } catch (e: ProtocolException) {
            throw e
        } catch (e: EOFException) {
            throw ProtocolException(ProtocolErrorCode.MALFORMED_PAYLOAD, "Manifest terpotong.", e)
        }
    }

    private fun writeUtf8(dos: DataOutputStream, value: String, maxBytes: Int) {
        val bytes = value.toByteArray(StandardCharsets.UTF_8)
        if (bytes.size > maxBytes) {
            throw ProtocolException(
                ProtocolErrorCode.PAYLOAD_TOO_LARGE,
                "Field manifest melebihi batas byte."
            )
        }
        dos.writeInt(bytes.size)
        dos.write(bytes)
    }

    private fun readUtf8(dis: DataInputStream, maxBytes: Int): String {
        val length = dis.readInt()
        if (length < 0 || length > maxBytes) {
            throw ProtocolException(
                ProtocolErrorCode.MALFORMED_PAYLOAD,
                "Panjang field manifest tidak valid: $length"
            )
        }
        val bytes = ByteArray(length)
        dis.readFully(bytes)
        return String(bytes, StandardCharsets.UTF_8)
    }
}

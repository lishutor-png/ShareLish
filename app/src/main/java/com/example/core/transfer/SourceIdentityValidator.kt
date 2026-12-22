package com.example.core.transfer

import com.example.core.storage.FileIntegrityVerifier
import com.example.core.storage.FileStreamReader
import com.example.core.storage.SourcePermissionRevokedException
import java.io.IOException

enum class SourceIdentityStatus {
    VALID,
    UNAVAILABLE,
    PERMISSION_REVOKED,
    SIZE_CHANGED,
    CONTENT_CHANGED,
    UNVERIFIABLE
}

data class SourceIdentityResult(
    val status: SourceIdentityStatus,
    val message: String,
    val verifiedFullSha256: String? = null,
    val usedFullFileRehash: Boolean = false
) {
    val isValid: Boolean get() = status == SourceIdentityStatus.VALID

    fun toResumeErrorCode(): ResumeErrorCode = when (status) {
        SourceIdentityStatus.VALID -> ResumeErrorCode.IO_ERROR
        SourceIdentityStatus.UNAVAILABLE -> ResumeErrorCode.SOURCE_UNAVAILABLE
        SourceIdentityStatus.PERMISSION_REVOKED -> ResumeErrorCode.SOURCE_PERMISSION_REVOKED
        SourceIdentityStatus.SIZE_CHANGED,
        SourceIdentityStatus.CONTENT_CHANGED -> ResumeErrorCode.SOURCE_CHANGED
        SourceIdentityStatus.UNVERIFIABLE -> ResumeErrorCode.SOURCE_UNVERIFIABLE
    }
}

/**
 * Strengthened sender-side source file identity validator (Stage 4C).
 *
 * Rules:
 * - Never relies solely on filename, SAF URI, size, or last-modified timestamp.
 * - Detects revoked SAF permissions explicitly (`PERMISSION_REVOKED`).
 * - Always detects size changes (`SIZE_CHANGED`).
 * - When chunk hashes or full-file SHA-256 are recorded:
 *   - Re-verifies sampled/existing chunk hashes via `readChunkAt` first to catch same-size tampering
 *     even when the filesystem timestamp did NOT change — without forcing a full-file re-hash on
 *     every resume attempt.
 *   - When `lastModifiedMillis` changed (or no chunk hashes exist yet while a full SHA-256 is pinned),
 *     performs full-file SHA-256 verification. If the content still matches the pinned fingerprint,
 *     resume is allowed! If it differs, resume is rejected (`CONTENT_CHANGED`).
 * - If timestamp changed and NO content fingerprint (neither full SHA-256 nor chunk hashes) exists,
 *   returns `UNVERIFIABLE` so the user is offered a fresh transfer instead of risking mixed data.
 */
class SourceIdentityValidator(
    private val integrityVerifier: FileIntegrityVerifier = FileIntegrityVerifier()
) {
    fun validate(
        file: ResumableFileMetadata,
        streamReader: FileStreamReader
    ): SourceIdentityResult {
        val meta = streamReader.inspectSource(file.sourceRef)
        if (meta.permissionRevoked) {
            return SourceIdentityResult(
                status = SourceIdentityStatus.PERMISSION_REVOKED,
                message = "Izin akses ke file '${file.sanitizedFileName}' telah dicabut. Pilih ulang file untuk memulai transfer baru."
            )
        }
        if (!meta.exists) {
            return SourceIdentityResult(
                status = SourceIdentityStatus.UNAVAILABLE,
                message = "File sumber '${file.sanitizedFileName}' tidak lagi tersedia."
            )
        }
        if (meta.sizeBytes != file.sizeBytes) {
            return SourceIdentityResult(
                status = SourceIdentityStatus.SIZE_CHANGED,
                message = "Ukuran file sumber '${file.sanitizedFileName}' telah berubah."
            )
        }

        val timestampChanged = file.sourceLastModifiedMillis > 0L &&
            meta.lastModifiedMillis > 0L &&
            meta.lastModifiedMillis != file.sourceLastModifiedMillis

        val hasFullFingerprint = file.sourceFingerprintSha256.isNotEmpty() &&
            integrityVerifier.isValidSha256Hex(file.sourceFingerprintSha256)

        val indexedChunkHashes = file.verifiedChunkHashes
            .mapIndexedNotNull { idx, hash ->
                if (hash.isNotEmpty() && integrityVerifier.isValidSha256Hex(hash)) idx to hash else null
            }

        // Fast path: if timestamp didn't change and we have chunk hashes, re-verify sampled/recorded chunks
        // to detect same-size silent tampering without paying full-file re-hash cost when huge.
        if (!timestampChanged && indexedChunkHashes.isNotEmpty()) {
            val indicesToCheck = selectRepresentativeChunks(indexedChunkHashes, maxSamples = 16)
            val buf = ByteArray(file.chunkSizeBytes.coerceAtLeast(4 * 1024))
            for ((chunkIdx, expectedHash) in indicesToCheck) {
                val offset = chunkIdx.toLong() * file.chunkSizeBytes.toLong()
                val expectedLen = minOf(file.chunkSizeBytes.toLong(), file.sizeBytes - offset).toInt()
                val read = try {
                    streamReader.readChunkAt(file.sourceRef, offset, expectedLen, buf)
                } catch (e: SourcePermissionRevokedException) {
                    return SourceIdentityResult(
                        status = SourceIdentityStatus.PERMISSION_REVOKED,
                        message = "Izin baca file '${file.sanitizedFileName}' telah dicabut."
                    )
                } catch (e: IOException) {
                    return SourceIdentityResult(
                        status = SourceIdentityStatus.UNAVAILABLE,
                        message = "File sumber '${file.sanitizedFileName}' tidak dapat dibaca."
                    )
                }
                if (read != expectedLen) {
                    return SourceIdentityResult(
                        status = SourceIdentityStatus.SIZE_CHANGED,
                        message = "Ukuran file sumber '${file.sanitizedFileName}' berubah saat diverifikasi."
                    )
                }
                val actualHash = integrityVerifier.computeChunkSha256Hex(buf, 0, read)
                if (!integrityVerifier.verifySha256Hex(expectedHash, actualHash)) {
                    return SourceIdentityResult(
                        status = SourceIdentityStatus.CONTENT_CHANGED,
                        message = "Isi file sumber '${file.sanitizedFileName}' telah berubah meski ukurannya sama."
                    )
                }
            }
            return SourceIdentityResult(
                status = SourceIdentityStatus.VALID,
                message = "OK",
                verifiedFullSha256 = file.sourceFingerprintSha256.takeIf { it.isNotEmpty() },
                usedFullFileRehash = false
            )
        }

        // If full fingerprint exists (timestamp changed OR no chunk hashes available), compute full SHA-256 once.
        if (hasFullFingerprint) {
            val actualFullSha = try {
                streamReader.openBufferedStream(file.sourceRef, file.chunkSizeBytes).use { stream ->
                    integrityVerifier.computeSha256(stream, file.chunkSizeBytes).second
                }
            } catch (e: SourcePermissionRevokedException) {
                return SourceIdentityResult(
                    status = SourceIdentityStatus.PERMISSION_REVOKED,
                    message = "Izin baca file '${file.sanitizedFileName}' telah dicabut."
                )
            } catch (e: IOException) {
                return SourceIdentityResult(
                    status = SourceIdentityStatus.UNAVAILABLE,
                    message = "Gagal membaca ulang file sumber '${file.sanitizedFileName}'."
                )
            }
            return if (integrityVerifier.verifySha256Hex(file.sourceFingerprintSha256, actualFullSha)) {
                SourceIdentityResult(
                    status = SourceIdentityStatus.VALID,
                    message = "OK",
                    verifiedFullSha256 = actualFullSha,
                    usedFullFileRehash = true
                )
            } else {
                SourceIdentityResult(
                    status = SourceIdentityStatus.CONTENT_CHANGED,
                    message = "Isi file sumber '${file.sanitizedFileName}' tidak cocok dengan sidik jari SHA-256 awal."
                )
            }
        }

        // Timestamp changed with NO content fingerprint or chunk hashes -> cannot guarantee identity.
        if (timestampChanged) {
            if (indexedChunkHashes.isNotEmpty()) {
                // Verify ALL recorded chunk hashes if present, still reject since unrecorded tail may differ.
                val buf = ByteArray(file.chunkSizeBytes.coerceAtLeast(4 * 1024))
                for ((chunkIdx, expectedHash) in indexedChunkHashes) {
                    val offset = chunkIdx.toLong() * file.chunkSizeBytes.toLong()
                    val expectedLen = minOf(file.chunkSizeBytes.toLong(), file.sizeBytes - offset).toInt()
                    val read = try {
                        streamReader.readChunkAt(file.sourceRef, offset, expectedLen, buf)
                    } catch (e: SourcePermissionRevokedException) {
                        return SourceIdentityResult(
                            status = SourceIdentityStatus.PERMISSION_REVOKED,
                            message = "Izin baca file '${file.sanitizedFileName}' telah dicabut."
                        )
                    } catch (e: IOException) {
                        return SourceIdentityResult(
                            status = SourceIdentityStatus.UNAVAILABLE,
                            message = "File sumber '${file.sanitizedFileName}' tidak dapat dibaca."
                        )
                    }
                    if (read != expectedLen) {
                        return SourceIdentityResult(
                            status = SourceIdentityStatus.SIZE_CHANGED,
                            message = "Ukuran file sumber '${file.sanitizedFileName}' berubah."
                        )
                    }
                    val actualHash = integrityVerifier.computeChunkSha256Hex(buf, 0, read)
                    if (!integrityVerifier.verifySha256Hex(expectedHash, actualHash)) {
                        return SourceIdentityResult(
                            status = SourceIdentityStatus.CONTENT_CHANGED,
                            message = "Isi file sumber '${file.sanitizedFileName}' berubah setelah waktu modifikasi berubah."
                        )
                    }
                }
            }
            return SourceIdentityResult(
                status = SourceIdentityStatus.UNVERIFIABLE,
                message = "Waktu modifikasi file '${file.sanitizedFileName}' berubah dan sidik jari konten belum tersedia. Mulai transfer baru agar aman."
            )
        }

        // No timestamp change, no full fingerprint, no chunk hashes recorded yet (0 verified chunks):
        // Safe to start/continue from chunk 0 because receiver will verify full SHA-256 before commit.
        return SourceIdentityResult(
            status = SourceIdentityStatus.VALID,
            message = "OK",
            verifiedFullSha256 = null,
            usedFullFileRehash = false
        )
    }

    private fun selectRepresentativeChunks(
        entries: List<Pair<Int, String>>,
        maxSamples: Int
    ): List<Pair<Int, String>> {
        if (entries.size <= maxSamples) return entries
        val selected = LinkedHashMap<Int, String>()
        selected[entries.first().first] = entries.first().second
        selected[entries.last().first] = entries.last().second
        val step = (entries.size - 1).toDouble() / (maxSamples - 1).toDouble()
        for (i in 1 until maxSamples - 1) {
            val idx = (i * step).toInt().coerceIn(0, entries.lastIndex)
            selected[entries[idx].first] = entries[idx].second
        }
        return selected.entries.map { it.key to it.value }
    }
}

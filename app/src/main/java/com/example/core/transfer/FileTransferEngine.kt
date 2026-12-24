package com.example.core.transfer

import com.example.core.diagnostics.DiagnosticCategory
import com.example.core.diagnostics.DiagnosticLevel
import com.example.core.diagnostics.ShareLishDiagnostics
import com.example.core.network.tcp.FrameReadBuffer
import com.example.core.network.tcp.FrameWriteBuffer
import com.example.core.network.tcp.ProtocolErrorCode
import com.example.core.network.tcp.ProtocolException
import com.example.core.network.tcp.ProtocolFrame
import com.example.core.network.tcp.ProtocolMessageType
import com.example.core.network.tcp.TransferProtocol
import com.example.core.storage.FileCommitResult
import com.example.core.storage.FileIntegrityVerifier
import com.example.core.storage.FileNameSanitizer
import com.example.core.storage.FileStreamReader
import com.example.core.storage.FileStreamWriter
import com.example.core.storage.InsufficientStorageException
import com.example.core.storage.MediaStorePublishException
import com.example.domain.model.TransferDirection
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.UUID

data class TransferConfig(
    val chunkSizeBytes: Int = DEFAULT_CHUNK_SIZE_BYTES,
    val progressThrottleMs: Long = DEFAULT_PROGRESS_THROTTLE_MS,
    val minFreeSpaceHeadroomBytes: Long = FileStreamWriter.MIN_FREE_SPACE_HEADROOM_BYTES
) {
    val boundedChunkSize: Int = chunkSizeBytes.coerceIn(MIN_CHUNK_SIZE_BYTES, MAX_CHUNK_SIZE_BYTES)

    companion object {
        const val MIN_CHUNK_SIZE_BYTES = 4 * 1024
        const val DEFAULT_CHUNK_SIZE_BYTES = 64 * 1024
        const val MAX_CHUNK_SIZE_BYTES = 256 * 1024
        const val DEFAULT_PROGRESS_THROTTLE_MS = 100L
    }
}

data class TransferApprovalDecision(
    val approved: Boolean,
    val duplicatePolicy: DuplicateFilePolicy = DuplicateFilePolicy.AUTO_RENAME,
    val rejectReason: String = "Permintaan transfer file ditolak penerima."
)

/**
 * Real buffered streaming engine for ShareLish v1 framed TCP connections.
 *
 * Guarantees:
 * - Zero `readAllBytes()` calls; constant bounded buffer RAM even for multi-gigabyte files.
 * - Streaming SHA-256 computed simultaneously during send & receive (single I/O pass).
 * - Files marked COMPLETED ONLY after receiver confirms exact byte size + SHA-256 + final commit.
 * - Incomplete/corrupted/cancelled temp files are aborted & cleaned up automatically.
 * - Never logs raw session tokens or secret material.
 */
class FileTransferEngine(
    private val integrityVerifier: FileIntegrityVerifier = FileIntegrityVerifier(),
    private val config: TransferConfig = TransferConfig(),
    private val nanoClock: () -> Long = { System.nanoTime() },
    private val schedulingStrategy: TransferSchedulingStrategy = SequentialTransferStrategy(),
    private val performanceRecorder: TransferPerformanceRecorder? = null
) {
    /**
     * Sender flow:
     * 1. Build & validate manifest.
     * 2. Send TRANSFER_MANIFEST and wait for explicit TRANSFER_APPROVE / TRANSFER_REJECT.
     * 3. Stream each file in bounded chunks computing SHA-256 on the fly.
     * 4. Wait for receiver FILE_VERIFIED confirmation per file before marking COMPLETED.
     */
    suspend fun sendFiles(
        input: InputStream,
        output: OutputStream,
        localDeviceId: String,
        sessionId: String,
        peerName: String,
        selectedFiles: List<SelectedLocalFile>,
        streamReader: FileStreamReader,
        cancellationManager: TransferCancellationManager,
        onStateChanged: (TransferSessionState) -> Unit,
        precomputedShaByFileId: Map<String, String> = emptyMap(),
        transferId: String = UUID.randomUUID().toString().replace("-", "").take(16),
        isTlsEncrypted: Boolean = false,
        tlsProtocol: String = ""
    ): TransferSessionState {
        val generation = cancellationManager.startNewTransfer()
        val sessionStartNanos = nanoClock()

        val manifestEntries = selectedFiles.map { file ->
            TransferFileEntry(
                fileId = file.fileId,
                fileName = FileNameSanitizer.sanitize(file.displayName),
                sizeBytes = file.sizeBytes,
                mimeType = file.mimeType.ifBlank { "application/octet-stream" },
                expectedSha256 = precomputedShaByFileId[file.fileId].orEmpty()
            )
        }
        val manifest = TransferManifest(
            transferId = transferId,
            sessionId = sessionId,
            files = manifestEntries
        )

        onStateChanged(
            TransferSessionState.PreparingManifest(
                fileCount = manifest.fileCount,
                totalBytes = manifest.totalBytes
            )
        )

        val encodedManifest = try {
            TransferManifestCodec.encode(manifest)
        } catch (e: ProtocolException) {
            return TransferSessionState.Failed(
                peerName = peerName,
                errorCode = TransferErrorCode.MANIFEST_INVALID,
                message = e.message ?: "Daftar file tidak valid.",
                completedFileCount = 0,
                totalFileCount = selectedFiles.size
            ).also(onStateChanged)
        }

        // Send TRANSFER_MANIFEST
        try {
            TransferProtocol.writeFrame(
                output,
                ProtocolFrame(
                    type = ProtocolMessageType.TRANSFER_MANIFEST,
                    deviceId = localDeviceId,
                    sessionId = sessionId,
                    requestId = transferId,
                    payload = encodedManifest
                )
            )
        } catch (e: IOException) {
            return TransferSessionState.Failed(
                peerName = peerName,
                errorCode = TransferErrorCode.DISCONNECTED,
                message = "Koneksi terputus saat mengirim daftar file.",
                completedFileCount = 0,
                totalFileCount = manifest.fileCount
            ).also(onStateChanged)
        }

        onStateChanged(
            TransferSessionState.AwaitingManifestApproval(
                manifest = manifest,
                peerName = peerName,
                isIncoming = false
            )
        )

        // Wait for explicit receiver decision on manifest
        val decisionFrame = try {
            TransferProtocol.readFrame(input)
        } catch (e: IOException) {
            return TransferSessionState.Failed(
                peerName = peerName,
                errorCode = TransferErrorCode.DISCONNECTED,
                message = "Koneksi terputus saat menunggu persetujuan penerima.",
                completedFileCount = 0,
                totalFileCount = manifest.fileCount
            ).also(onStateChanged)
        }

        if (cancellationManager.isCancelled(generation)) {
            sendCancelBestEffort(output, localDeviceId, sessionId, transferId, cancellationManager.cancelReason)
            return TransferSessionState.Cancelled(
                peerName = peerName,
                reason = cancellationManager.cancelReason.ifBlank { "Transfer dibatalkan pengirim." },
                completedFileCount = 0,
                totalFileCount = manifest.fileCount
            ).also(onStateChanged)
        }

        when (decisionFrame.type) {
            ProtocolMessageType.TRANSFER_REJECT -> {
                val reason = runCatching {
                    TransferProtocol.decodeFields(decisionFrame.payload, 1)[0]
                }.getOrDefault("Penerima menolak daftar file.")
                return TransferSessionState.Rejected(peerName, reason).also(onStateChanged)
            }

            ProtocolMessageType.TRANSFER_CANCEL -> {
                val reason = runCatching {
                    TransferProtocol.decodeFields(decisionFrame.payload, 1)[0]
                }.getOrDefault("Penerima membatalkan transfer.")
                return TransferSessionState.Cancelled(peerName, reason, 0, manifest.fileCount)
                    .also(onStateChanged)
            }

            ProtocolMessageType.TRANSFER_APPROVE -> Unit

            else -> {
                return TransferSessionState.Failed(
                    peerName = peerName,
                    errorCode = TransferErrorCode.PROTOCOL_ERROR,
                    message = "Respons persetujuan manifest tidak valid.",
                    completedFileCount = 0,
                    totalFileCount = manifest.fileCount
                ).also(onStateChanged)
            }
        }

        // Strictly separate manifest + human approval wait from payload transfer throughput
        val manifestAndApprovalMillis = ((nanoClock() - sessionStartNanos) / 1_000_000L).coerceAtLeast(0L)
        val orderedFiles = schedulingStrategy.orderFiles(manifest.files)

        // Prepare live progress tracking
        val fileProgressList = orderedFiles.map {
            TransferFileProgress(
                fileId = it.fileId,
                fileName = it.fileName,
                totalBytes = it.sizeBytes,
                bytesTransferred = 0L,
                status = TransferFileStatus.PENDING
            )
        }.toMutableList()
        val fileMetricsList = ArrayList<FileTransferMetrics>(orderedFiles.size)
        val sourceByFileId = selectedFiles.associateBy { it.fileId }
        val totalBytesAll = manifest.totalBytes
        var totalSentAll = 0L
        var totalPayloadNanos = 0L
        var totalVerifyNanos = 0L
        var completedCount = 0
        var skippedCount = 0
        var lastEmitNanos = 0L
        val buffer = ByteArray(config.boundedChunkSize)
        val writeBuffer = FrameWriteBuffer(config.boundedChunkSize + 512)
        val localDeviceIdBytes = localDeviceId.toByteArray(StandardCharsets.UTF_8)
        val sessionIdBytes = sessionId.toByteArray(StandardCharsets.UTF_8)
        val transferIdBytes = transferId.toByteArray(StandardCharsets.UTF_8)
        val throttleNanos = config.progressThrottleMs * 1_000_000L

        for ((index, entry) in orderedFiles.withIndex()) {
            if (cancellationManager.isCancelled(generation)) {
                sendCancelBestEffort(output, localDeviceId, sessionId, transferId, cancellationManager.cancelReason)
                return TransferSessionState.Cancelled(
                    peerName = peerName,
                    reason = cancellationManager.cancelReason.ifBlank { "Transfer dibatalkan pengirim." },
                    completedFileCount = completedCount,
                    totalFileCount = manifest.fileCount
                ).also(onStateChanged)
            }

            val source = sourceByFileId[entry.fileId] ?: return failSender(
                output, localDeviceId, sessionId, transferId, peerName,
                TransferErrorCode.SOURCE_UNREADABLE, "File sumber tidak ditemukan.",
                completedCount, manifest.fileCount, onStateChanged
            )

            // Open source stream strictly before sending FILE_START so unreadable sources fail cleanly
            val bufferedInput = try {
                streamReader.openBufferedStream(source.uriString, config.boundedChunkSize)
            } catch (e: IOException) {
                sendFileErrorBestEffort(
                    output, localDeviceId, sessionId, transferId, entry.fileId,
                    TransferErrorCode.SOURCE_UNREADABLE, e.message ?: "File sumber tidak dapat dibaca."
                )
                return TransferSessionState.Failed(
                    peerName = peerName,
                    errorCode = TransferErrorCode.SOURCE_UNREADABLE,
                    message = "File '${entry.fileName}' tidak lagi dapat dibaca.",
                    completedFileCount = completedCount,
                    totalFileCount = manifest.fileCount
                ).also(onStateChanged)
            }

            fileProgressList[index] = fileProgressList[index].copy(status = TransferFileStatus.TRANSFERRING)
            val digest = integrityVerifier.createSha256Digest()
            val fileIdBytes = entry.fileId.toByteArray(StandardCharsets.UTF_8)
            var fileBytesSent = 0L
            var chunkIndex = 0L
            val filePayloadStartNanos = nanoClock()
            var fileVerifyStartNanos = 0L

            try {
                // Send FILE_START
                TransferProtocol.writeFrame(
                    output,
                    ProtocolFrame(
                        type = ProtocolMessageType.FILE_START,
                        deviceId = localDeviceId,
                        sessionId = sessionId,
                        requestId = transferId,
                        payload = TransferProtocol.encodeFields(
                            entry.fileId,
                            entry.sizeBytes.toString(),
                            entry.expectedSha256
                        )
                    )
                )

                bufferedInput.use { stream ->
                    while (true) {
                        if (cancellationManager.isCancelled(generation)) {
                            sendCancelBestEffort(
                                output, localDeviceId, sessionId, transferId,
                                cancellationManager.cancelReason
                            )
                            return TransferSessionState.Cancelled(
                                peerName = peerName,
                                reason = cancellationManager.cancelReason.ifBlank { "Transfer dibatalkan pengirim." },
                                completedFileCount = completedCount,
                                totalFileCount = manifest.fileCount
                            ).also(onStateChanged)
                        }

                        val readCount = stream.read(buffer)
                        if (readCount <= 0) break

                        digest.update(buffer, 0, readCount)
                        writeBuffer.writeFileChunkFrame(
                            output = output,
                            deviceIdBytes = localDeviceIdBytes,
                            sessionIdBytes = sessionIdBytes,
                            requestIdBytes = transferIdBytes,
                            fileIdBytes = fileIdBytes,
                            chunkIndex = chunkIndex++,
                            data = buffer,
                            dataLength = readCount,
                            flush = false
                        )

                        fileBytesSent += readCount
                        totalSentAll += readCount

                        val nowNanos = nanoClock()
                        if (nowNanos - lastEmitNanos >= throttleNanos || fileBytesSent == entry.sizeBytes) {
                            lastEmitNanos = nowNanos
                            fileProgressList[index] = fileProgressList[index].copy(
                                bytesTransferred = fileBytesSent,
                                status = TransferFileStatus.TRANSFERRING
                            )
                            val elapsedPayloadNanos = totalPayloadNanos + (nowNanos - filePayloadStartNanos)
                            onStateChanged(
                                TransferSessionState.Transferring(
                                    buildProgress(
                                        transferId = transferId,
                                        direction = TransferDirection.SENT,
                                        peerName = peerName,
                                        currentIndex = index,
                                        totalFileCount = manifest.fileCount,
                                        currentFileName = entry.fileName,
                                        currentFileTotalBytes = entry.sizeBytes,
                                        currentFileBytes = fileBytesSent,
                                        totalBytes = totalBytesAll,
                                        totalBytesTransferred = totalSentAll,
                                        elapsedPayloadNanos = elapsedPayloadNanos,
                                        files = fileProgressList.toList()
                                    )
                                )
                            )
                        }
                    }
                }

                val filePayloadNanos = (nanoClock() - filePayloadStartNanos).coerceAtLeast(1L)
                totalPayloadNanos += filePayloadNanos
                fileVerifyStartNanos = nanoClock()
                val computedSha256 = integrityVerifier.finalizeHex(digest)

                // Send FILE_END with final computed SHA-256 (also flushes tail bytes)
                TransferProtocol.writeFrame(
                    output,
                    ProtocolFrame(
                        type = ProtocolMessageType.FILE_END,
                        deviceId = localDeviceId,
                        sessionId = sessionId,
                        requestId = transferId,
                        payload = TransferProtocol.encodeFields(
                            entry.fileId,
                            fileBytesSent.toString(),
                            computedSha256
                        )
                    )
                )

                fileProgressList[index] = fileProgressList[index].copy(
                    bytesTransferred = fileBytesSent,
                    status = TransferFileStatus.VERIFYING
                )
                onStateChanged(
                    TransferSessionState.Verifying(
                        buildProgress(
                            transferId = transferId,
                            direction = TransferDirection.SENT,
                            peerName = peerName,
                            currentIndex = index,
                            totalFileCount = manifest.fileCount,
                            currentFileName = entry.fileName,
                            currentFileTotalBytes = entry.sizeBytes,
                            currentFileBytes = fileBytesSent,
                            totalBytes = totalBytesAll,
                            totalBytesTransferred = totalSentAll,
                            elapsedPayloadNanos = totalPayloadNanos,
                            files = fileProgressList.toList()
                        )
                    )
                )

                // Wait for explicit receiver verification BEFORE marking COMPLETED
                val verifyFrame = TransferProtocol.readFrame(input)
                val fileVerifyNanos = (nanoClock() - fileVerifyStartNanos).coerceAtLeast(0L)
                totalVerifyNanos += fileVerifyNanos

                when (verifyFrame.type) {
                    ProtocolMessageType.FILE_VERIFIED -> {
                        val fields = try {
                            TransferProtocol.decodeFields(verifyFrame.payload, 3)
                        } catch (e: ProtocolException) {
                            ShareLishDiagnostics.recordNonFatal(
                                DiagnosticCategory.TRANSFER,
                                "FileTransferEngine.send.verify",
                                e,
                                "SEND_VERIFY_MALFORMED"
                            )
                            return TransferSessionState.Failed(
                                peerName = peerName,
                                errorCode = TransferErrorCode.PROTOCOL_ERROR,
                                message = "Konfirmasi verifikasi penerima tidak valid.",
                                completedFileCount = completedCount,
                                totalFileCount = manifest.fileCount
                            ).also(onStateChanged)
                        }
                        val verifiedFileId = fields[0]
                        val savedName = fields[1]
                        val statusTag = fields[2]
                        if (verifiedFileId != entry.fileId) {
                            return TransferSessionState.Failed(
                                peerName = peerName,
                                errorCode = TransferErrorCode.PROTOCOL_ERROR,
                                message = "ID verifikasi file tidak sesuai.",
                                completedFileCount = completedCount,
                                totalFileCount = manifest.fileCount
                            ).also(onStateChanged)
                        }
                        val status = if (statusTag == "SKIPPED") {
                            skippedCount++
                            TransferFileStatus.SKIPPED
                        } else {
                            TransferFileStatus.VERIFIED_COMPLETED
                        }
                        fileProgressList[index] = fileProgressList[index].copy(
                            status = status,
                            verifiedSha256 = computedSha256,
                            savedDisplayName = savedName.ifBlank { entry.fileName }
                        )
                        fileMetricsList.add(
                            FileTransferMetrics(
                                fileId = entry.fileId,
                                byteSize = fileBytesSent,
                                payloadTransferMillis = (filePayloadNanos / 1_000_000L).coerceAtLeast(0L),
                                sha256VerificationMillis = (fileVerifyNanos / 1_000_000L).coerceAtLeast(0L),
                                status = status
                            )
                        )
                        completedCount++
                    }

                    ProtocolMessageType.TRANSFER_CANCEL -> {
                        val reason = runCatching {
                            TransferProtocol.decodeFields(verifyFrame.payload, 1)[0]
                        }.getOrDefault("Transfer dibatalkan penerima.")
                        return TransferSessionState.Cancelled(
                            peerName = peerName,
                            reason = reason,
                            completedFileCount = completedCount,
                            totalFileCount = manifest.fileCount
                        ).also(onStateChanged)
                    }

                    ProtocolMessageType.FILE_ERROR -> {
                        val fields = runCatching {
                            TransferProtocol.decodeFields(verifyFrame.payload, 3)
                        }.getOrNull()
                        val code = fields?.getOrNull(1)
                            ?.let { runCatching { TransferErrorCode.valueOf(it) }.getOrNull() }
                            ?: TransferErrorCode.IO_ERROR
                        val errorMsg = fields?.getOrNull(2).orEmpty().ifBlank { "Penerima melaporkan kegagalan penulisan file." }
                        fileProgressList[index] = fileProgressList[index].copy(
                            status = TransferFileStatus.FAILED,
                            errorMessage = errorMsg
                        )
                        return TransferSessionState.Failed(
                            peerName = peerName,
                            errorCode = code,
                            message = errorMsg,
                            completedFileCount = completedCount,
                            totalFileCount = manifest.fileCount
                        ).also(onStateChanged)
                    }

                    else -> {
                        return TransferSessionState.Failed(
                            peerName = peerName,
                            errorCode = TransferErrorCode.PROTOCOL_ERROR,
                            message = "Penerima tidak mengonfirmasi verifikasi integritas file.",
                            completedFileCount = completedCount,
                            totalFileCount = manifest.fileCount
                        ).also(onStateChanged)
                    }
                }
            } catch (e: IOException) {
                runCatching { bufferedInput.close() }
                return TransferSessionState.Failed(
                    peerName = peerName,
                    errorCode = if (cancellationManager.isCancelled(generation)) {
                        TransferErrorCode.CANCELLED_BY_SENDER
                    } else {
                        TransferErrorCode.DISCONNECTED
                    },
                    message = "Koneksi terputus saat mengirim '${entry.fileName}'.",
                    completedFileCount = completedCount,
                    totalFileCount = manifest.fileCount
                ).also(onStateChanged)
            }
        }

        val totalSessionMillis = ((nanoClock() - sessionStartNanos) / 1_000_000L).coerceAtLeast(1L)
        val payloadTransferMillis = (totalPayloadNanos / 1_000_000L).coerceAtLeast(1L)
        val verifyMillis = (totalVerifyNanos / 1_000_000L).coerceAtLeast(0L)
        performanceRecorder?.record(
            TransferPerformanceMetrics(
                transferId = transferId,
                executionMode = schedulingStrategy.mode,
                bufferSizeBytes = config.boundedChunkSize,
                totalFileCount = manifest.fileCount,
                succeededFileCount = completedCount - skippedCount,
                skippedFileCount = skippedCount,
                failedFileCount = 0,
                totalPayloadBytes = totalSentAll,
                connectionPrepMillis = 0L,
                manifestAndApprovalMillis = manifestAndApprovalMillis,
                payloadTransferMillis = payloadTransferMillis,
                sha256VerificationMillis = verifyMillis,
                totalSessionMillis = totalSessionMillis,
                isTlsEncrypted = isTlsEncrypted,
                tlsProtocol = tlsProtocol,
                fileMetrics = fileMetricsList
            )
        )
        return TransferSessionState.Completed(
            transferId = transferId,
            direction = TransferDirection.SENT,
            peerName = peerName,
            totalBytes = totalSentAll,
            files = fileProgressList.toList(),
            durationMillis = payloadTransferMillis
        ).also(onStateChanged)
    }

    /**
     * Receiver handler for a single incoming [TRANSFER_MANIFEST] frame.
     */
    suspend fun receiveTransfer(
        manifestFrame: ProtocolFrame,
        input: InputStream,
        output: OutputStream,
        localDeviceId: String,
        sessionId: String,
        peerName: String,
        storageWriter: FileStreamWriter,
        cancellationManager: TransferCancellationManager,
        onRequestApproval: suspend (IncomingTransferOffer) -> TransferApprovalDecision,
        onStateChanged: (TransferSessionState) -> Unit,
        isTlsEncrypted: Boolean = false,
        tlsProtocol: String = ""
    ): TransferSessionState {
        val generation = cancellationManager.startNewTransfer()
        val sessionStartNanos = nanoClock()
        val manifest = try {
            TransferManifestCodec.decode(manifestFrame.payload)
        } catch (e: ProtocolException) {
            sendRejectBestEffort(output, localDeviceId, sessionId, manifestFrame.requestId, e.message ?: "Manifest tidak valid.")
            val errorCode = if ((e.message ?: "").contains("path traversal", ignoreCase = true)) {
                TransferErrorCode.PATH_TRAVERSAL_BLOCKED
            } else {
                TransferErrorCode.MANIFEST_INVALID
            }
            return TransferSessionState.Failed(
                peerName = peerName,
                errorCode = errorCode,
                message = e.message ?: "Manifest transfer ditolak karena tidak valid.",
                completedFileCount = 0,
                totalFileCount = 0
            ).also(onStateChanged)
        }

        val availableBytes = storageWriter.getAvailableBytes()
        val requiredBytes = manifest.totalBytes + config.minFreeSpaceHeadroomBytes
        val hasEnoughSpace = availableBytes >= requiredBytes

        onStateChanged(
            TransferSessionState.AwaitingManifestApproval(
                manifest = manifest,
                peerName = peerName,
                isIncoming = true,
                hasSufficientStorage = hasEnoughSpace,
                availableStorageBytes = availableBytes
            )
        )

        val decision = onRequestApproval(
            IncomingTransferOffer(
                manifest = manifest,
                peerName = peerName,
                availableStorageBytes = availableBytes,
                hasSufficientStorage = hasEnoughSpace
            )
        )

        if (!decision.approved) {
            sendRejectBestEffort(output, localDeviceId, sessionId, manifest.transferId, decision.rejectReason)
            return TransferSessionState.Rejected(peerName, decision.rejectReason).also(onStateChanged)
        }

        if (!hasEnoughSpace) {
            val msg = "Kapasitas penyimpanan tidak cukup untuk menerima semua file."
            sendRejectBestEffort(output, localDeviceId, sessionId, manifest.transferId, msg)
            return TransferSessionState.Failed(
                peerName = peerName,
                errorCode = TransferErrorCode.STORAGE_FULL,
                message = msg,
                completedFileCount = 0,
                totalFileCount = manifest.fileCount
            ).also(onStateChanged)
        }

        try {
            TransferProtocol.writeFrame(
                output,
                ProtocolFrame(
                    type = ProtocolMessageType.TRANSFER_APPROVE,
                    deviceId = localDeviceId,
                    sessionId = sessionId,
                    requestId = manifest.transferId,
                    payload = TransferProtocol.encodeFields(decision.duplicatePolicy.name)
                )
            )
        } catch (e: IOException) {
            return TransferSessionState.Failed(
                peerName = peerName,
                errorCode = TransferErrorCode.DISCONNECTED,
                message = "Koneksi terputus saat menyetujui daftar file.",
                completedFileCount = 0,
                totalFileCount = manifest.fileCount
            ).also(onStateChanged)
        }

        val manifestAndApprovalMillis = ((nanoClock() - sessionStartNanos) / 1_000_000L).coerceAtLeast(0L)
        val orderedFiles = schedulingStrategy.orderFiles(manifest.files)
        val fileProgressList = orderedFiles.map {
            TransferFileProgress(
                fileId = it.fileId,
                fileName = it.fileName,
                totalBytes = it.sizeBytes,
                bytesTransferred = 0L,
                status = TransferFileStatus.PENDING
            )
        }.toMutableList()
        val fileMetricsList = ArrayList<FileTransferMetrics>(orderedFiles.size)
        val readBuffer = FrameReadBuffer(config.boundedChunkSize + 512)
        val throttleNanos = config.progressThrottleMs * 1_000_000L
        var totalReceivedAll = 0L
        var totalPayloadNanos = 0L
        var totalVerifyNanos = 0L
        var completedCount = 0
        var skippedCount = 0
        var lastEmitNanos = 0L

        for ((index, entry) in orderedFiles.withIndex()) {
            if (cancellationManager.isCancelled(generation)) {
                sendCancelBestEffort(output, localDeviceId, sessionId, manifest.transferId, cancellationManager.cancelReason)
                return TransferSessionState.Cancelled(
                    peerName = peerName,
                    reason = cancellationManager.cancelReason.ifBlank { "Transfer dibatalkan penerima." },
                    completedFileCount = completedCount,
                    totalFileCount = manifest.fileCount
                ).also(onStateChanged)
            }

            val startFrame = try {
                TransferProtocol.readFrame(input)
            } catch (e: IOException) {
                return TransferSessionState.Failed(
                    peerName = peerName,
                    errorCode = TransferErrorCode.DISCONNECTED,
                    message = "Koneksi terputus saat menunggu '${entry.fileName}'.",
                    completedFileCount = completedCount,
                    totalFileCount = manifest.fileCount
                ).also(onStateChanged)
            }

            when (startFrame.type) {
                ProtocolMessageType.TRANSFER_CANCEL -> {
                    val reason = runCatching {
                        TransferProtocol.decodeFields(startFrame.payload, 1)[0]
                    }.getOrDefault("Transfer dibatalkan pengirim.")
                    return TransferSessionState.Cancelled(peerName, reason, completedCount, manifest.fileCount)
                        .also(onStateChanged)
                }

                ProtocolMessageType.FILE_ERROR -> {
                    val fields = runCatching {
                        TransferProtocol.decodeFields(startFrame.payload, 3)
                    }.getOrNull()
                    val code = fields?.getOrNull(1)
                        ?.let { runCatching { TransferErrorCode.valueOf(it) }.getOrNull() }
                        ?: TransferErrorCode.SOURCE_UNREADABLE
                    val errorMsg = fields?.getOrNull(2).orEmpty().ifBlank { "Pengirim melaporkan kesalahan file." }
                    return TransferSessionState.Failed(
                        peerName = peerName,
                        errorCode = code,
                        message = errorMsg,
                        completedFileCount = completedCount,
                        totalFileCount = manifest.fileCount
                    ).also(onStateChanged)
                }

                ProtocolMessageType.FILE_START -> Unit

                else -> {
                    sendFileErrorBestEffort(
                        output, localDeviceId, sessionId, manifest.transferId, entry.fileId,
                        TransferErrorCode.PROTOCOL_ERROR, "Diharapkan frame FILE_START."
                    )
                    return TransferSessionState.Failed(
                        peerName = peerName,
                        errorCode = TransferErrorCode.PROTOCOL_ERROR,
                        message = "Protokol transfer tidak sesuai.",
                        completedFileCount = completedCount,
                        totalFileCount = manifest.fileCount
                    ).also(onStateChanged)
                }
            }

            val stagedHandle = try {
                storageWriter.openStagedFile(
                    transferId = manifest.transferId,
                    fileId = entry.fileId,
                    rawFileName = entry.fileName,
                    expectedSizeBytes = entry.sizeBytes,
                    mimeType = entry.mimeType,
                    duplicatePolicy = decision.duplicatePolicy,
                    bufferSizeBytes = config.boundedChunkSize
                )
            } catch (e: InsufficientStorageException) {
                sendFileErrorBestEffort(
                    output, localDeviceId, sessionId, manifest.transferId, entry.fileId,
                    TransferErrorCode.STORAGE_FULL, e.message ?: "Penyimpanan penuh."
                )
                return TransferSessionState.Failed(
                    peerName = peerName,
                    errorCode = TransferErrorCode.STORAGE_FULL,
                    message = e.message ?: "Kapasitas penyimpanan penuh.",
                    completedFileCount = completedCount,
                    totalFileCount = manifest.fileCount
                ).also(onStateChanged)
            } catch (e: SecurityException) {
                sendFileErrorBestEffort(
                    output, localDeviceId, sessionId, manifest.transferId, entry.fileId,
                    TransferErrorCode.PATH_TRAVERSAL_BLOCKED, "Nama file tidak aman."
                )
                return TransferSessionState.Failed(
                    peerName = peerName,
                    errorCode = TransferErrorCode.PATH_TRAVERSAL_BLOCKED,
                    message = "Percobaan path traversal diblokir.",
                    completedFileCount = completedCount,
                    totalFileCount = manifest.fileCount
                ).also(onStateChanged)
            } catch (e: IOException) {
                ShareLishDiagnostics.recordNonFatal(
                    DiagnosticCategory.TRANSFER,
                    "FileTransferEngine.openStaged",
                    e,
                    "RECV_OPEN_IO_ERR"
                )
                sendFileErrorBestEffort(
                    output, localDeviceId, sessionId, manifest.transferId, entry.fileId,
                    TransferErrorCode.IO_ERROR, e.message ?: "Gagal membuka file tujuan."
                )
                return TransferSessionState.Failed(
                    peerName = peerName,
                    errorCode = TransferErrorCode.IO_ERROR,
                    message = e.message ?: "Gagal menyiapkan file penyimpanan.",
                    completedFileCount = completedCount,
                    totalFileCount = manifest.fileCount
                ).also(onStateChanged)
            } catch (e: RuntimeException) {
                ShareLishDiagnostics.recordNonFatal(
                    DiagnosticCategory.TRANSFER,
                    "FileTransferEngine.openStaged",
                    e,
                    "RECV_OPEN_RUNTIME_ERR"
                )
                val msg = "Gagal menyiapkan penyimpanan untuk '${entry.fileName}' (${e.javaClass.simpleName})."
                sendFileErrorBestEffort(
                    output, localDeviceId, sessionId, manifest.transferId, entry.fileId,
                    TransferErrorCode.IO_ERROR, msg
                )
                return TransferSessionState.Failed(
                    peerName = peerName,
                    errorCode = TransferErrorCode.IO_ERROR,
                    message = msg,
                    completedFileCount = completedCount,
                    totalFileCount = manifest.fileCount
                ).also(onStateChanged)
            }

            val digest = integrityVerifier.createSha256Digest()
            val expectedFileIdBytes = entry.fileId.toByteArray(StandardCharsets.UTF_8)
            var receivedForFile = 0L
            var expectedEndSha = entry.expectedSha256
            var expectedChunkIndex = 0L
            val filePayloadStartNanos = nanoClock()
            fileProgressList[index] = fileProgressList[index].copy(status = TransferFileStatus.TRANSFERRING)

            try {
                while (true) {
                    if (cancellationManager.isCancelled(generation)) {
                        stagedHandle.abort()
                        sendCancelBestEffort(output, localDeviceId, sessionId, manifest.transferId, cancellationManager.cancelReason)
                        return TransferSessionState.Cancelled(
                            peerName = peerName,
                            reason = cancellationManager.cancelReason.ifBlank { "Transfer dibatalkan penerima." },
                            completedFileCount = completedCount,
                            totalFileCount = manifest.fileCount
                        ).also(onStateChanged)
                    }

                    val frame = readBuffer.readNext(input)
                    when (frame.type) {
                        ProtocolMessageType.FILE_CHUNK -> {
                            val chunkBody = frame.body
                            val payloadOff = frame.payloadOffset
                            val payloadLen = frame.payloadLength
                            if (payloadLen < 16) {
                                stagedHandle.abort()
                                throw ProtocolException(ProtocolErrorCode.MALFORMED_PAYLOAD, "Truncated chunk payload")
                            }
                            var pos = payloadOff
                            val idLen = TransferProtocol.readIntFrom(chunkBody, pos)
                            pos += 4
                            if (idLen < 0 || idLen > TransferManifestCodec.MAX_ID_LENGTH * 2 || pos + idLen + 12 > payloadOff + payloadLen) {
                                stagedHandle.abort()
                                throw ProtocolException(ProtocolErrorCode.MALFORMED_PAYLOAD, "Invalid chunk fileId length")
                            }
                            val idMatches = idLen == expectedFileIdBytes.size &&
                                byteSpanEquals(chunkBody, pos, expectedFileIdBytes)
                            pos += idLen
                            val chunkIndex = TransferProtocol.readLongFrom(chunkBody, pos)
                            pos += 8
                            val dataLen = TransferProtocol.readIntFrom(chunkBody, pos)
                            pos += 4
                            if (dataLen < 0 || dataLen > TransferConfig.MAX_CHUNK_SIZE_BYTES) {
                                stagedHandle.abort()
                                throw ProtocolException(ProtocolErrorCode.PAYLOAD_TOO_LARGE, "Invalid chunk length: $dataLen")
                            }
                            if (pos + dataLen != payloadOff + payloadLen) {
                                stagedHandle.abort()
                                throw ProtocolException(ProtocolErrorCode.MALFORMED_PAYLOAD, "Unexpected trailing chunk bytes")
                            }
                            if (!idMatches || chunkIndex != expectedChunkIndex) {
                                stagedHandle.abort()
                                sendFileErrorBestEffort(
                                    output, localDeviceId, sessionId, manifest.transferId, entry.fileId,
                                    TransferErrorCode.PROTOCOL_ERROR, "Urutan chunk file tidak valid."
                                )
                                return TransferSessionState.Failed(
                                    peerName = peerName,
                                    errorCode = TransferErrorCode.PROTOCOL_ERROR,
                                    message = "Data file rusak atau tidak berurutan.",
                                    completedFileCount = completedCount,
                                    totalFileCount = manifest.fileCount
                                ).also(onStateChanged)
                            }
                            expectedChunkIndex++
                            if (receivedForFile + dataLen > entry.sizeBytes) {
                                stagedHandle.abort()
                                sendFileErrorBestEffort(
                                    output, localDeviceId, sessionId, manifest.transferId, entry.fileId,
                                    TransferErrorCode.SIZE_MISMATCH, "Ukuran data melebihi manifest."
                                )
                                return TransferSessionState.Failed(
                                    peerName = peerName,
                                    errorCode = TransferErrorCode.SIZE_MISMATCH,
                                    message = "Ukuran file melebihi yang diumumkan.",
                                    completedFileCount = completedCount,
                                    totalFileCount = manifest.fileCount
                                ).also(onStateChanged)
                            }

                            stagedHandle.writeChunk(chunkBody, pos, dataLen)
                            digest.update(chunkBody, pos, dataLen)
                            receivedForFile += dataLen
                            totalReceivedAll += dataLen

                            val nowNanos = nanoClock()
                            if (nowNanos - lastEmitNanos >= throttleNanos || receivedForFile == entry.sizeBytes) {
                                lastEmitNanos = nowNanos
                                fileProgressList[index] = fileProgressList[index].copy(
                                    bytesTransferred = receivedForFile,
                                    status = TransferFileStatus.TRANSFERRING
                                )
                                val elapsedPayloadNanos = totalPayloadNanos + (nowNanos - filePayloadStartNanos)
                                onStateChanged(
                                    TransferSessionState.Transferring(
                                        buildProgress(
                                            transferId = manifest.transferId,
                                            direction = TransferDirection.RECEIVED,
                                            peerName = peerName,
                                            currentIndex = index,
                                            totalFileCount = manifest.fileCount,
                                            currentFileName = entry.fileName,
                                            currentFileTotalBytes = entry.sizeBytes,
                                            currentFileBytes = receivedForFile,
                                            totalBytes = manifest.totalBytes,
                                            totalBytesTransferred = totalReceivedAll,
                                            elapsedPayloadNanos = elapsedPayloadNanos,
                                            files = fileProgressList.toList()
                                        )
                                    )
                                )
                            }
                        }

                        ProtocolMessageType.FILE_END -> {
                            val fields = TransferProtocol.decodeFields(frame.copyPayload(), 3)
                            if (fields[0] != entry.fileId) {
                                stagedHandle.abort()
                                sendFileErrorBestEffort(
                                    output, localDeviceId, sessionId, manifest.transferId, entry.fileId,
                                    TransferErrorCode.PROTOCOL_ERROR, "File ID penutup tidak sesuai."
                                )
                                return TransferSessionState.Failed(
                                    peerName = peerName,
                                    errorCode = TransferErrorCode.PROTOCOL_ERROR,
                                    message = "Identitas akhir file tidak valid.",
                                    completedFileCount = completedCount,
                                    totalFileCount = manifest.fileCount
                                ).also(onStateChanged)
                            }
                            expectedEndSha = fields[2].ifBlank { expectedEndSha }
                            break
                        }

                        ProtocolMessageType.TRANSFER_CANCEL -> {
                            stagedHandle.abort()
                            val reason = runCatching {
                                TransferProtocol.decodeFields(frame.copyPayload(), 1)[0]
                            }.getOrDefault("Transfer dibatalkan pengirim.")
                            return TransferSessionState.Cancelled(
                                peerName = peerName,
                                reason = reason,
                                completedFileCount = completedCount,
                                totalFileCount = manifest.fileCount
                            ).also(onStateChanged)
                        }

                        else -> {
                            stagedHandle.abort()
                            sendFileErrorBestEffort(
                                output, localDeviceId, sessionId, manifest.transferId, entry.fileId,
                                TransferErrorCode.PROTOCOL_ERROR, "Frame tidak terduga saat transfer."
                            )
                            return TransferSessionState.Failed(
                                peerName = peerName,
                                errorCode = TransferErrorCode.PROTOCOL_ERROR,
                                message = "Format aliran data tidak valid.",
                                completedFileCount = completedCount,
                                totalFileCount = manifest.fileCount
                            ).also(onStateChanged)
                        }
                    }
                }

                val filePayloadNanos = (nanoClock() - filePayloadStartNanos).coerceAtLeast(1L)
                totalPayloadNanos += filePayloadNanos
                val fileVerifyStartNanos = nanoClock()

                // Step: Verify exact byte count AND SHA-256 BEFORE committing temp file
                fileProgressList[index] = fileProgressList[index].copy(
                    bytesTransferred = receivedForFile,
                    status = TransferFileStatus.VERIFYING
                )
                onStateChanged(
                    TransferSessionState.Verifying(
                        buildProgress(
                            transferId = manifest.transferId,
                            direction = TransferDirection.RECEIVED,
                            peerName = peerName,
                            currentIndex = index,
                            totalFileCount = manifest.fileCount,
                            currentFileName = entry.fileName,
                            currentFileTotalBytes = entry.sizeBytes,
                            currentFileBytes = receivedForFile,
                            totalBytes = manifest.totalBytes,
                            totalBytesTransferred = totalReceivedAll,
                            elapsedPayloadNanos = totalPayloadNanos,
                            files = fileProgressList.toList()
                        )
                    )
                )

                if (receivedForFile != entry.sizeBytes) {
                    stagedHandle.abort()
                    val msg = "Ukuran file tidak cocok ($receivedForFile != ${entry.sizeBytes})."
                    sendFileErrorBestEffort(
                        output, localDeviceId, sessionId, manifest.transferId, entry.fileId,
                        TransferErrorCode.SIZE_MISMATCH, msg
                    )
                    return TransferSessionState.Failed(
                        peerName = peerName,
                        errorCode = TransferErrorCode.SIZE_MISMATCH,
                        message = msg,
                        completedFileCount = completedCount,
                        totalFileCount = manifest.fileCount
                    ).also(onStateChanged)
                }

                val actualSha256 = integrityVerifier.finalizeHex(digest)
                val manifestShaOk = entry.expectedSha256.isEmpty() ||
                    integrityVerifier.verifySha256Hex(entry.expectedSha256, actualSha256)
                val endShaOk = expectedEndSha.isNotEmpty() &&
                    integrityVerifier.verifySha256Hex(expectedEndSha, actualSha256)

                if (!manifestShaOk || !endShaOk) {
                    stagedHandle.abort()
                    val msg = "Verifikasi checksum SHA-256 gagal. File sementara telah dihapus."
                    sendFileErrorBestEffort(
                        output, localDeviceId, sessionId, manifest.transferId, entry.fileId,
                        TransferErrorCode.SHA256_MISMATCH, msg
                    )
                    return TransferSessionState.Failed(
                        peerName = peerName,
                        errorCode = TransferErrorCode.SHA256_MISMATCH,
                        message = msg,
                        completedFileCount = completedCount,
                        totalFileCount = manifest.fileCount
                    ).also(onStateChanged)
                }

                // Atomic commit temp -> final file ONLY after size & SHA-256 match
                val commitResult = stagedHandle.commit()
                val savedName = when (commitResult) {
                    is FileCommitResult.Committed -> commitResult.savedDisplayName
                    is FileCommitResult.Skipped -> commitResult.displayName
                }
                val statusTag = if (commitResult is FileCommitResult.Skipped) "SKIPPED" else "COMMITTED"

                TransferProtocol.writeFrame(
                    output,
                    ProtocolFrame(
                        type = ProtocolMessageType.FILE_VERIFIED,
                        deviceId = localDeviceId,
                        sessionId = sessionId,
                        requestId = manifest.transferId,
                        payload = TransferProtocol.encodeFields(entry.fileId, savedName, statusTag)
                    )
                )

                val fileVerifyNanos = (nanoClock() - fileVerifyStartNanos).coerceAtLeast(0L)
                totalVerifyNanos += fileVerifyNanos
                val status = if (commitResult is FileCommitResult.Skipped) {
                    skippedCount++
                    TransferFileStatus.SKIPPED
                } else {
                    TransferFileStatus.VERIFIED_COMPLETED
                }
                fileProgressList[index] = fileProgressList[index].copy(
                    status = status,
                    verifiedSha256 = actualSha256,
                    savedDisplayName = savedName
                )
                fileMetricsList.add(
                    FileTransferMetrics(
                        fileId = entry.fileId,
                        byteSize = receivedForFile,
                        payloadTransferMillis = (filePayloadNanos / 1_000_000L).coerceAtLeast(0L),
                        sha256VerificationMillis = (fileVerifyNanos / 1_000_000L).coerceAtLeast(0L),
                        status = status
                    )
                )
                completedCount++
            } catch (e: MediaStorePublishException) {
                stagedHandle.abort()
                ShareLishDiagnostics.record(
                    DiagnosticCategory.TRANSFER,
                    DiagnosticLevel.ERROR,
                    "STORAGE_PUBLISH_FAILED",
                    "type=${e.javaClass.simpleName} target=${storageWriter.storageLabel()}"
                )
                val msg = e.message ?: "Gagal menyimpan file terverifikasi ke ${storageWriter.storageLabel()}."
                sendFileErrorBestEffort(
                    output, localDeviceId, sessionId, manifest.transferId, entry.fileId,
                    TransferErrorCode.IO_ERROR, msg
                )
                return TransferSessionState.Failed(
                    peerName = peerName,
                    errorCode = TransferErrorCode.IO_ERROR,
                    message = msg,
                    completedFileCount = completedCount,
                    totalFileCount = manifest.fileCount
                ).also(onStateChanged)
            } catch (e: IOException) {
                stagedHandle.abort()
                val isStorageError = e is InsufficientStorageException ||
                    (e.message?.contains("ENOSPC", ignoreCase = true) == true) ||
                    (e.message?.contains("space", ignoreCase = true) == true)
                val code = if (isStorageError) TransferErrorCode.STORAGE_FULL else TransferErrorCode.DISCONNECTED
                val message = if (isStorageError) {
                    "Penyimpanan penuh. File sementara telah dibersihkan."
                } else {
                    "Koneksi terputus saat menerima '${entry.fileName}'. File sementara telah dihapus."
                }
                return TransferSessionState.Failed(
                    peerName = peerName,
                    errorCode = code,
                    message = message,
                    completedFileCount = completedCount,
                    totalFileCount = manifest.fileCount
                ).also(onStateChanged)
            } catch (e: ProtocolException) {
                stagedHandle.abort()
                ShareLishDiagnostics.recordNonFatal(
                    DiagnosticCategory.TRANSFER,
                    "FileTransferEngine.receive",
                    e,
                    "RECV_PROTOCOL_ERR"
                )
                return TransferSessionState.Failed(
                    peerName = peerName,
                    errorCode = TransferErrorCode.PROTOCOL_ERROR,
                    message = "Data frame rusak saat menerima '${entry.fileName}'.",
                    completedFileCount = completedCount,
                    totalFileCount = manifest.fileCount
                ).also(onStateChanged)
            } catch (e: SecurityException) {
                stagedHandle.abort()
                ShareLishDiagnostics.recordNonFatal(
                    DiagnosticCategory.TRANSFER,
                    "FileTransferEngine.receive",
                    e,
                    "RECV_SECURITY_ERR"
                )
                val msg = "Akses penyimpanan ditolak saat menyimpan '${entry.fileName}'."
                sendFileErrorBestEffort(
                    output, localDeviceId, sessionId, manifest.transferId, entry.fileId,
                    TransferErrorCode.PATH_TRAVERSAL_BLOCKED, msg
                )
                return TransferSessionState.Failed(
                    peerName = peerName,
                    errorCode = TransferErrorCode.PATH_TRAVERSAL_BLOCKED,
                    message = msg,
                    completedFileCount = completedCount,
                    totalFileCount = manifest.fileCount
                ).also(onStateChanged)
            } catch (e: RuntimeException) {
                stagedHandle.abort()
                ShareLishDiagnostics.recordNonFatal(
                    DiagnosticCategory.TRANSFER,
                    "FileTransferEngine.receive",
                    e,
                    "RECV_RUNTIME_ERR"
                )
                val msg = "Gagal memproses '${entry.fileName}' (${e.javaClass.simpleName}). File sementara telah dihapus."
                sendFileErrorBestEffort(
                    output, localDeviceId, sessionId, manifest.transferId, entry.fileId,
                    TransferErrorCode.IO_ERROR, msg
                )
                return TransferSessionState.Failed(
                    peerName = peerName,
                    errorCode = TransferErrorCode.IO_ERROR,
                    message = msg,
                    completedFileCount = completedCount,
                    totalFileCount = manifest.fileCount
                ).also(onStateChanged)
            }
        }

        val totalSessionMillis = ((nanoClock() - sessionStartNanos) / 1_000_000L).coerceAtLeast(1L)
        val payloadTransferMillis = (totalPayloadNanos / 1_000_000L).coerceAtLeast(1L)
        val verifyMillis = (totalVerifyNanos / 1_000_000L).coerceAtLeast(0L)
        performanceRecorder?.record(
            TransferPerformanceMetrics(
                transferId = manifest.transferId,
                executionMode = schedulingStrategy.mode,
                bufferSizeBytes = config.boundedChunkSize,
                totalFileCount = manifest.fileCount,
                succeededFileCount = completedCount - skippedCount,
                skippedFileCount = skippedCount,
                failedFileCount = 0,
                totalPayloadBytes = totalReceivedAll,
                connectionPrepMillis = 0L,
                manifestAndApprovalMillis = manifestAndApprovalMillis,
                payloadTransferMillis = payloadTransferMillis,
                sha256VerificationMillis = verifyMillis,
                totalSessionMillis = totalSessionMillis,
                isTlsEncrypted = isTlsEncrypted,
                tlsProtocol = tlsProtocol,
                fileMetrics = fileMetricsList
            )
        )
        return TransferSessionState.Completed(
            transferId = manifest.transferId,
            direction = TransferDirection.RECEIVED,
            peerName = peerName,
            totalBytes = totalReceivedAll,
            files = fileProgressList.toList(),
            durationMillis = payloadTransferMillis
        ).also(onStateChanged)
    }

    private fun buildProgress(
        transferId: String,
        direction: TransferDirection,
        peerName: String,
        currentIndex: Int,
        totalFileCount: Int,
        currentFileName: String,
        currentFileTotalBytes: Long,
        currentFileBytes: Long,
        totalBytes: Long,
        totalBytesTransferred: Long,
        elapsedPayloadNanos: Long,
        files: List<TransferFileProgress>
    ): TransferProgress {
        val elapsedSec = elapsedPayloadNanos.coerceAtLeast(1L).toDouble() / 1_000_000_000.0
        val speedBps = if (elapsedSec > 0.001) totalBytesTransferred.toDouble() / elapsedSec else 0.0
        val remainingBytes = (totalBytes - totalBytesTransferred).coerceAtLeast(0L)
        val etaSeconds = if (speedBps > 1.0 && remainingBytes > 0L) {
            (remainingBytes.toDouble() / speedBps).toLong().coerceAtLeast(1L)
        } else if (remainingBytes == 0L) {
            0L
        } else {
            null
        }
        return TransferProgress(
            transferId = transferId,
            direction = direction,
            peerName = peerName,
            currentFileIndex = currentIndex,
            totalFileCount = totalFileCount,
            currentFileName = currentFileName,
            currentFileTotalBytes = currentFileTotalBytes,
            currentFileBytesTransferred = currentFileBytes,
            totalBytes = totalBytes,
            totalBytesTransferred = totalBytesTransferred,
            speedBytesPerSecond = speedBps,
            estimatedSecondsRemaining = etaSeconds,
            files = files
        )
    }

    private fun byteSpanEquals(buffer: ByteArray, offset: Int, expected: ByteArray): Boolean {
        for (i in expected.indices) {
            if (buffer[offset + i] != expected[i]) return false
        }
        return true
    }

    private fun failSender(
        output: OutputStream,
        localDeviceId: String,
        sessionId: String,
        transferId: String,
        peerName: String,
        errorCode: TransferErrorCode,
        message: String,
        completedCount: Int,
        totalCount: Int,
        onStateChanged: (TransferSessionState) -> Unit
    ): TransferSessionState {
        sendCancelBestEffort(output, localDeviceId, sessionId, transferId, message)
        return TransferSessionState.Failed(peerName, errorCode, message, completedCount, totalCount)
            .also(onStateChanged)
    }

    private fun sendRejectBestEffort(
        output: OutputStream,
        deviceId: String,
        sessionId: String,
        requestId: String,
        reason: String
    ) {
        runCatching {
            TransferProtocol.writeFrame(
                output,
                ProtocolFrame(
                    type = ProtocolMessageType.TRANSFER_REJECT,
                    deviceId = deviceId,
                    sessionId = sessionId,
                    requestId = requestId,
                    payload = TransferProtocol.encodeFields(reason)
                )
            )
        }
    }

    private fun sendCancelBestEffort(
        output: OutputStream,
        deviceId: String,
        sessionId: String,
        requestId: String,
        reason: String
    ) {
        runCatching {
            TransferProtocol.writeFrame(
                output,
                ProtocolFrame(
                    type = ProtocolMessageType.TRANSFER_CANCEL,
                    deviceId = deviceId,
                    sessionId = sessionId,
                    requestId = requestId,
                    payload = TransferProtocol.encodeFields(reason.ifBlank { "Transfer dibatalkan." })
                )
            )
        }
    }

    private fun sendFileErrorBestEffort(
        output: OutputStream,
        deviceId: String,
        sessionId: String,
        requestId: String,
        fileId: String,
        errorCode: TransferErrorCode,
        message: String
    ) {
        runCatching {
            TransferProtocol.writeFrame(
                output,
                ProtocolFrame(
                    type = ProtocolMessageType.FILE_ERROR,
                    deviceId = deviceId,
                    sessionId = sessionId,
                    requestId = requestId,
                    payload = TransferProtocol.encodeFields(fileId, errorCode.name, message)
                )
            )
        }
    }
}

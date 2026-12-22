package com.example.core.transfer

import com.example.core.network.tcp.ProtocolFrame
import com.example.core.network.tcp.ProtocolMessageType
import com.example.core.network.tcp.TransferProtocol
import com.example.core.queue.TransferQueueDirection
import com.example.core.queue.TransferQueueItem
import com.example.core.queue.TransferQueueJobType
import com.example.core.queue.TransferQueueManager
import com.example.core.queue.TransferQueueStatus
import com.example.core.storage.FileIntegrityVerifier
import com.example.core.storage.FolderFileOutcome
import com.example.core.storage.FolderFileStatus
import com.example.core.storage.FolderNode
import com.example.core.storage.FolderReconstructor
import com.example.core.storage.FolderReconstructionSummary
import com.example.core.storage.FolderScanner
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean

data class FolderTransferResult(
    val transferId: String,
    val status: FolderTransferStatus,
    val completedFileCount: Int,
    val skippedFileCount: Int,
    val failedFileCount: Int,
    val createdDirectoryCount: Int,
    val verifiedBytes: Long,
    val fileOutcomes: List<FolderFileOutcome> = emptyList(),
    val changedSourcePaths: List<String> = emptyList(),
    val errorMessage: String? = null
)

enum class FolderTransferStatus {
    COMPLETED,
    PAUSED_RESUMABLE,
    CANCELLED,
    PARTIAL_FAILURE,
    FAILED
}

/**
 * Streams a validated [FolderTransferManifest] (including nested subdirectories and empty folders)
 * over an already-authenticated mutual-TLS ShareLish session without enlarging [TransferProtocol.MAX_PAYLOAD_BYTES].
 *
 * Protocol flow (additive to v1, uses message types 28..29 + existing 14..21):
 * 1. Sender chunks [FolderManifestCodec] bytes across sequential `FOLDER_MANIFEST(28)` frames.
 * 2. Receiver reassembles, strictly validates via [FolderPathValidator.validateManifest],
 *    checks for already-verified files when resuming, and requests explicit user approval.
 * 3. Receiver replies with `TRANSFER_APPROVE(14)` or `TRANSFER_REJECT(15)`.
 * 4. On resume, receiver sends `FOLDER_RESUME_STATUS(29)` listing already-verified `entryId`s.
 * 5. Sender skips already-verified entries, checks source changes, and streams remaining files
 *    using bounded 64 KiB `FILE_START`/`FILE_CHUNK`/`FILE_END` frames.
 * 6. Receiver writes each file to staging with streaming SHA-256 + `fd.sync()` + atomic commit.
 *    A single file error NEVER deletes or corrupts previously verified files.
 */
class FolderTransferEngine(
    private val integrityVerifier: FileIntegrityVerifier = FileIntegrityVerifier(),
    private val folderScanner: FolderScanner = FolderScanner(),
    private val chunkSizeBytes: Int = 64 * 1024,
    private val manifestChunkSizeBytes: Int = 128 * 1024
) {
    /**
     * Sender-side folder transfer over an established [input]/[output] mutual-TLS stream pair.
     */
    suspend fun sendFolder(
        transferId: String,
        manifest: FolderTransferManifest,
        openFileStream: (FolderManifestEntry) -> InputStream,
        input: InputStream,
        output: OutputStream,
        deviceId: String,
        sessionId: String,
        peerDeviceId: String = "",
        peerDisplayName: String = "",
        sourceRootNode: FolderNode? = null,
        queueManager: TransferQueueManager? = null,
        cancelled: AtomicBoolean = AtomicBoolean(false),
        onProgress: (completedFiles: Int, totalFiles: Int, verifiedBytes: Long, totalBytes: Long) -> Unit = { _, _, _, _ -> }
    ): FolderTransferResult {
        val validated = FolderPathValidator.validateManifest(manifest).getOrElse { err ->
            return FolderTransferResult(
                transferId = transferId,
                status = FolderTransferStatus.FAILED,
                completedFileCount = 0,
                skippedFileCount = 0,
                failedFileCount = manifest.totalFileCount,
                createdDirectoryCount = 0,
                verifiedBytes = 0L,
                errorMessage = err.message ?: "Manifest folder tidak valid."
            )
        }

        // Detect live source changes before sending
        val changedBeforeSend = sourceRootNode?.let {
            folderScanner.detectSourceChanges(it, validated.entries)
        }.orEmpty()
        if (changedBeforeSend.isNotEmpty()) {
            return FolderTransferResult(
                transferId = transferId,
                status = FolderTransferStatus.FAILED,
                completedFileCount = 0,
                skippedFileCount = 0,
                failedFileCount = changedBeforeSend.size,
                createdDirectoryCount = 0,
                verifiedBytes = 0L,
                changedSourcePaths = changedBeforeSend,
                errorMessage = "File sumber berubah sebelum pengiriman (${changedBeforeSend.first()})."
            )
        }

        queueManager?.enqueue(
            TransferQueueItem(
                transferId = transferId,
                jobName = validated.rootFolderName,
                type = TransferQueueJobType.FOLDER,
                direction = TransferQueueDirection.SEND,
                totalItems = validated.totalFileCount,
                totalSizeBytes = validated.totalSizeBytes,
                createdAtMillis = System.currentTimeMillis(),
                peerDeviceId = peerDeviceId,
                peerDisplayName = peerDisplayName,
                sourceRef = sourceRootNode?.referenceId.orEmpty(),
                isResumable = true
            )
        )
        queueManager?.transitionStatus(transferId, TransferQueueStatus.PREPARING)
        queueManager?.transitionStatus(transferId, TransferQueueStatus.WAITING_FOR_APPROVAL)

        return try {
            // 1. Send chunked manifest (local sourceRef stripped on wire)
            val encoded = FolderManifestCodec.encode(validated, includeSourceRefs = false)
            writeChunkedManifest(output, deviceId, sessionId, transferId, encoded)

            // 2. Await explicit receiver approval
            val approval = TransferProtocol.readFrame(input)
            if (approval.type == ProtocolMessageType.TRANSFER_REJECT) {
                queueManager?.cancelJob(transferId, "Ditolak penerima.")
                return FolderTransferResult(
                    transferId = transferId,
                    status = FolderTransferStatus.CANCELLED,
                    completedFileCount = 0,
                    skippedFileCount = 0,
                    failedFileCount = 0,
                    createdDirectoryCount = validated.totalDirectoryCount,
                    verifiedBytes = 0L,
                    errorMessage = "Transfer folder ditolak oleh penerima."
                )
            }
            if (approval.type != ProtocolMessageType.TRANSFER_APPROVE) {
                throw IOException("Respon persetujuan penerima tidak valid: ${approval.type}")
            }

            // 3. Optional resume status frame telling sender which entryIds are already verified
            val validManifestFileIds = validated.fileEntries.mapTo(HashSet()) { it.entryId }
            val alreadyVerifiedIds = LinkedHashSet<String>()
            val nextHeader = TransferProtocol.readFrame(input)
            if (nextHeader.type == ProtocolMessageType.FOLDER_RESUME_STATUS) {
                decodeEntryIdList(nextHeader.payload)
                    .filter { it in validManifestFileIds }
                    .forEach { alreadyVerifiedIds.add(it) }
            } else if (nextHeader.type != ProtocolMessageType.FILE_START) {
                throw IOException("Header status folder tidak dikenal: ${nextHeader.type}")
            }

            queueManager?.transitionStatus(transferId, TransferQueueStatus.TRANSFERRING)

            val fileEntries = validated.fileEntries
            var completedCount = alreadyVerifiedIds.size.coerceAtMost(fileEntries.size)
            var skippedCount = completedCount
            var failedCount = 0
            var verifiedBytes = fileEntries
                .filter { it.entryId in alreadyVerifiedIds }
                .sumOf { it.sizeBytes }
            val outcomes = ArrayList<FolderFileOutcome>(fileEntries.size)
            val buffer = ByteArray(chunkSizeBytes.coerceIn(4 * 1024, 128 * 1024))
            val changedDuringTransfer = ArrayList<String>()

            for (entry in fileEntries) {
                if (entry.entryId in alreadyVerifiedIds) {
                    outcomes.add(
                        FolderFileOutcome(
                            entryId = entry.entryId,
                            relativePath = entry.relativePath,
                            status = FolderFileStatus.SKIPPED,
                            savedRelativePath = entry.relativePath,
                            verifiedBytes = entry.sizeBytes
                        )
                    )
                    continue
                }

                if (cancelled.get()) {
                    sendCancel(output, deviceId, sessionId, transferId)
                    queueManager?.cancelJob(transferId, "Dibatalkan pengirim.")
                    return FolderTransferResult(
                        transferId = transferId,
                        status = FolderTransferStatus.CANCELLED,
                        completedFileCount = completedCount,
                        skippedFileCount = skippedCount,
                        failedFileCount = failedCount,
                        createdDirectoryCount = validated.totalDirectoryCount,
                        verifiedBytes = verifiedBytes,
                        fileOutcomes = outcomes
                    )
                }

                if (queueManager?.isPauseRequested(transferId) == true) {
                    sendCancel(output, deviceId, sessionId, transferId)
                    queueManager?.transitionStatus(
                        transferId,
                        TransferQueueStatus.PAUSED,
                        errorMessage = "Dijeda setelah file selesai.",
                        isResumable = true
                    )
                    return FolderTransferResult(
                        transferId = transferId,
                        status = FolderTransferStatus.PAUSED_RESUMABLE,
                        completedFileCount = completedCount,
                        skippedFileCount = skippedCount,
                        failedFileCount = failedCount,
                        createdDirectoryCount = validated.totalDirectoryCount,
                        verifiedBytes = verifiedBytes,
                        fileOutcomes = outcomes
                    )
                }

                // Send FILE_START with entryId & declared size
                TransferProtocol.writeFrame(
                    output,
                    ProtocolFrame(
                        type = ProtocolMessageType.FILE_START,
                        deviceId = deviceId,
                        sessionId = sessionId,
                        requestId = transferId,
                        payload = TransferProtocol.encodeFields(entry.entryId, entry.sizeBytes.toString())
                    )
                )

                val digest = integrityVerifier.createSha256Digest()
                var sentBytes = 0L
                val streamResult = runCatching {
                    openFileStream(entry).use { fis ->
                        var chunkIdx = 0L
                        while (true) {
                            if (cancelled.get()) throw IOException("Transfer dibatalkan.")
                            val read = fis.read(buffer)
                            if (read == -1) break
                            sentBytes += read
                            if (sentBytes > entry.sizeBytes) {
                                throw IOException("Ukuran file sumber bertambah selama transfer: ${entry.relativePath}")
                            }
                            digest.update(buffer, 0, read)
                            TransferProtocol.writeFrame(
                                output,
                                ProtocolFrame(
                                    type = ProtocolMessageType.FILE_CHUNK,
                                    deviceId = deviceId,
                                    sessionId = sessionId,
                                    requestId = transferId,
                                    payload = encodeChunkPayload(entry.entryId, chunkIdx++, buffer, read)
                                )
                            )
                        }
                    }
                    if (sentBytes != entry.sizeBytes) {
                        throw IOException("Ukuran file sumber berubah selama transfer: ${entry.relativePath}")
                    }
                }

                if (streamResult.isFailure) {
                    val errMsg = streamResult.exceptionOrNull()?.message ?: "Gagal membaca file sumber."
                    changedDuringTransfer.add(entry.relativePath)
                    TransferProtocol.writeFrame(
                        output,
                        ProtocolFrame(
                            type = ProtocolMessageType.FILE_ERROR,
                            deviceId = deviceId,
                            sessionId = sessionId,
                            requestId = transferId,
                            payload = TransferProtocol.encodeFields(entry.entryId, errMsg.take(240))
                        )
                    )
                    failedCount++
                    outcomes.add(
                        FolderFileOutcome(
                            entryId = entry.entryId,
                            relativePath = entry.relativePath,
                            status = FolderFileStatus.FAILED,
                            errorMessage = errMsg
                        )
                    )
                    continue
                }

                val shaHex = integrityVerifier.finalizeHex(digest)
                TransferProtocol.writeFrame(
                    output,
                    ProtocolFrame(
                        type = ProtocolMessageType.FILE_END,
                        deviceId = deviceId,
                        sessionId = sessionId,
                        requestId = transferId,
                        payload = TransferProtocol.encodeFields(entry.entryId, sentBytes.toString(), shaHex)
                    )
                )

                val ack = TransferProtocol.readFrame(input)
                when (ack.type) {
                    ProtocolMessageType.FILE_VERIFIED -> {
                        completedCount++
                        verifiedBytes += sentBytes
                        outcomes.add(
                            FolderFileOutcome(
                                entryId = entry.entryId,
                                relativePath = entry.relativePath,
                                status = FolderFileStatus.VERIFIED_COMMITTED,
                                savedRelativePath = entry.relativePath,
                                verifiedBytes = sentBytes
                            )
                        )
                    }
                    ProtocolMessageType.FILE_ERROR -> {
                        failedCount++
                        val msg = runCatching { TransferProtocol.decodeFields(ack.payload).getOrNull(1) }
                            .getOrNull().orEmpty().ifBlank { "Verifikasi file gagal di penerima." }
                        outcomes.add(
                            FolderFileOutcome(
                                entryId = entry.entryId,
                                relativePath = entry.relativePath,
                                status = FolderFileStatus.FAILED,
                                errorMessage = msg
                            )
                        )
                    }
                    ProtocolMessageType.TRANSFER_CANCEL -> {
                        queueManager?.cancelJob(transferId, "Dibatalkan penerima.")
                        return FolderTransferResult(
                            transferId = transferId,
                            status = FolderTransferStatus.CANCELLED,
                            completedFileCount = completedCount,
                            skippedFileCount = skippedCount,
                            failedFileCount = failedCount,
                            createdDirectoryCount = validated.totalDirectoryCount,
                            verifiedBytes = verifiedBytes,
                            fileOutcomes = outcomes
                        )
                    }
                    else -> throw IOException("Balasan tidak valid dari penerima: ${ack.type}")
                }

                queueManager?.updateProgress(
                    transferId = transferId,
                    completedItems = completedCount,
                    failedItems = failedCount,
                    verifiedBytes = verifiedBytes
                )
                onProgress(completedCount, fileEntries.size, verifiedBytes, validated.totalSizeBytes)
            }

            val finalStatus = if (failedCount == 0) {
                queueManager?.transitionStatus(transferId, TransferQueueStatus.COMPLETED)
                FolderTransferStatus.COMPLETED
            } else {
                queueManager?.transitionStatus(
                    transferId,
                    TransferQueueStatus.FAILED,
                    errorMessage = "$failedCount file gagal dikirim.",
                    isResumable = true
                )
                FolderTransferStatus.PARTIAL_FAILURE
            }

            FolderTransferResult(
                transferId = transferId,
                status = finalStatus,
                completedFileCount = completedCount,
                skippedFileCount = skippedCount,
                failedFileCount = failedCount,
                createdDirectoryCount = validated.totalDirectoryCount,
                verifiedBytes = verifiedBytes,
                fileOutcomes = outcomes,
                changedSourcePaths = changedDuringTransfer
            )
        } catch (e: Exception) {
            queueManager?.transitionStatus(
                transferId,
                TransferQueueStatus.RESUMABLE,
                errorMessage = e.message ?: "Koneksi terputus saat mengirim folder.",
                isResumable = true
            )
            FolderTransferResult(
                transferId = transferId,
                status = FolderTransferStatus.PAUSED_RESUMABLE,
                completedFileCount = 0,
                skippedFileCount = 0,
                failedFileCount = validated.totalFileCount,
                createdDirectoryCount = validated.totalDirectoryCount,
                verifiedBytes = 0L,
                errorMessage = e.message ?: "Koneksi terputus saat mengirim folder."
            )
        }
    }

    /**
     * Receiver-side folder reconstruction over an established [input]/[output] mutual-TLS stream pair.
     * Supports resuming by advertising [alreadyVerifiedEntryIds] inside `FOLDER_RESUME_STATUS(29)`.
     */
    suspend fun receiveFolder(
        destinationBaseDir: File,
        input: InputStream,
        output: OutputStream,
        deviceId: String,
        sessionId: String,
        peerDeviceId: String = "",
        peerDisplayName: String = "",
        duplicatePolicy: DuplicateFilePolicy = DuplicateFilePolicy.AUTO_RENAME,
        alreadyVerifiedEntryIds: Set<String> = emptySet(),
        queueManager: TransferQueueManager? = null,
        approveManifest: suspend (FolderTransferManifest) -> Boolean = { true },
        onProgress: (completedFiles: Int, totalFiles: Int, verifiedBytes: Long, totalBytes: Long) -> Unit = { _, _, _, _ -> }
    ): FolderTransferResult {
        val reconstructor = FolderReconstructor(
            destinationBaseDir = destinationBaseDir,
            integrityVerifier = integrityVerifier,
            bufferSizeBytes = chunkSizeBytes
        )

        var transferId = "folder_rx"
        var rootDir: File? = null
        return try {
            // 1. Reassemble & independently validate remote manifest (never trust blindly over TLS)
            val (reqId, manifestBytes) = readChunkedManifest(input)
            transferId = reqId
            val manifest = FolderManifestCodec.decode(manifestBytes).getOrThrow()

            // 2. Ask receiver for explicit approval
            val approved = approveManifest(manifest)
            if (!approved) {
                TransferProtocol.writeFrame(
                    output,
                    ProtocolFrame(
                        type = ProtocolMessageType.TRANSFER_REJECT,
                        deviceId = deviceId,
                        sessionId = sessionId,
                        requestId = transferId
                    )
                )
                return FolderTransferResult(
                    transferId = transferId,
                    status = FolderTransferStatus.CANCELLED,
                    completedFileCount = 0,
                    skippedFileCount = 0,
                    failedFileCount = 0,
                    createdDirectoryCount = 0,
                    verifiedBytes = 0L,
                    errorMessage = "Pengiriman folder ditolak."
                )
            }

            // 3. Create safe contained directory hierarchy (including empty directories)
            val (createdRoot, createdDirCount) = reconstructor.prepareDirectoryStructure(manifest)
            rootDir = createdRoot

            queueManager?.enqueue(
                TransferQueueItem(
                    transferId = transferId,
                    jobName = manifest.rootFolderName,
                    type = TransferQueueJobType.FOLDER,
                    direction = TransferQueueDirection.RECEIVE,
                    totalItems = manifest.totalFileCount,
                    totalSizeBytes = manifest.totalSizeBytes,
                    createdAtMillis = System.currentTimeMillis(),
                    peerDeviceId = peerDeviceId,
                    peerDisplayName = peerDisplayName,
                    isResumable = true
                )
            )
            queueManager?.transitionStatus(transferId, TransferQueueStatus.PREPARING)
            queueManager?.transitionStatus(transferId, TransferQueueStatus.TRANSFERRING)

            TransferProtocol.writeFrame(
                output,
                ProtocolFrame(
                    type = ProtocolMessageType.TRANSFER_APPROVE,
                    deviceId = deviceId,
                    sessionId = sessionId,
                    requestId = transferId
                )
            )

            // 4. Advertise already-verified entryIds for resume (skips re-transferring them)
            val validVerifiedIds = manifest.fileEntries
                .map { it.entryId }
                .filter { it in alreadyVerifiedEntryIds }
            TransferProtocol.writeFrame(
                output,
                ProtocolFrame(
                    type = ProtocolMessageType.FOLDER_RESUME_STATUS,
                    deviceId = deviceId,
                    sessionId = sessionId,
                    requestId = transferId,
                    payload = encodeEntryIdList(validVerifiedIds)
                )
            )

            val outcomes = ArrayList<FolderFileOutcome>(manifest.totalFileCount)
            var completedCount = validVerifiedIds.size
            var skippedCount = validVerifiedIds.size
            var failedCount = 0
            var verifiedBytes = manifest.fileEntries
                .filter { it.entryId in validVerifiedIds }
                .sumOf { it.sizeBytes }

            val pendingEntries = manifest.fileEntries.filter { it.entryId !in validVerifiedIds }
            for (expectedEntry in pendingEntries) {
                val startFrame = TransferProtocol.readFrame(input)
                if (startFrame.type == ProtocolMessageType.TRANSFER_CANCEL) {
                    reconstructor.cleanupStagingForTransfer(createdRoot, transferId)
                    queueManager?.transitionStatus(
                        transferId,
                        TransferQueueStatus.PAUSED,
                        errorMessage = "Dijeda atau dibatalkan. File terverifikasi tetap aman.",
                        isResumable = true
                    )
                    return FolderTransferResult(
                        transferId = transferId,
                        status = FolderTransferStatus.PAUSED_RESUMABLE,
                        completedFileCount = completedCount,
                        skippedFileCount = skippedCount,
                        failedFileCount = failedCount,
                        createdDirectoryCount = createdDirCount,
                        verifiedBytes = verifiedBytes,
                        fileOutcomes = outcomes
                    )
                }
                if (startFrame.type != ProtocolMessageType.FILE_START) {
                    throw IOException("Diharapkan FILE_START tetapi menerima ${startFrame.type}")
                }
                val startFields = TransferProtocol.decodeFields(startFrame.payload, expectedCount = 2)
                if (startFields[0] != expectedEntry.entryId) {
                    throw IOException("Urutan file tidak cocok dengan manifest: ${startFields[0]}")
                }

                // Collect chunks into a bounded temp file inside createdRoot
                val safeTid = transferId.filter { it.isLetterOrDigit() || it == '_' || it == '-' }.ifBlank { "rx" }
                val safeEid = expectedEntry.entryId.filter { it.isLetterOrDigit() || it == '_' || it == '-' }.ifBlank { "entry" }
                val chunkTempFile = File(createdRoot, ".sharelish_rx_${safeTid}_${safeEid}.tmp")
                var receivedSha = ""
                var receivedChunkBytes = 0L
                var senderReportedError: String? = null
                try {
                    chunkTempFile.outputStream().use { tmpOut ->
                        while (true) {
                            val frame = TransferProtocol.readFrame(input)
                            when (frame.type) {
                                ProtocolMessageType.FILE_CHUNK -> {
                                    val (_, data) = decodeChunkPayload(frame.payload)
                                    receivedChunkBytes += data.size
                                    if (receivedChunkBytes > expectedEntry.sizeBytes) {
                                        throw IOException("Ukuran chunk melebihi manifest untuk ${expectedEntry.relativePath}")
                                    }
                                    tmpOut.write(data)
                                }
                                ProtocolMessageType.FILE_END -> {
                                    val endFields = TransferProtocol.decodeFields(frame.payload, expectedCount = 3)
                                    receivedSha = endFields[2]
                                    break
                                }
                                ProtocolMessageType.FILE_ERROR -> {
                                    val errFields = TransferProtocol.decodeFields(frame.payload)
                                    senderReportedError = errFields.getOrNull(1) ?: "File sumber gagal dibaca."
                                    break
                                }
                                ProtocolMessageType.TRANSFER_CANCEL -> {
                                    throw CancellationSignal()
                                }
                                else -> throw IOException("Frame tidak dikenal saat menerima file: ${frame.type}")
                            }
                        }
                    }

                    val outcome = if (senderReportedError != null) {
                        FolderFileOutcome(
                            entryId = expectedEntry.entryId,
                            relativePath = expectedEntry.relativePath,
                            status = FolderFileStatus.FAILED,
                            errorMessage = senderReportedError
                        )
                    } else {
                        chunkTempFile.inputStream().use { tmpIn ->
                            reconstructor.writeAndVerifyFile(
                                rootDir = createdRoot,
                                transferId = transferId,
                                entry = expectedEntry,
                                sourceStream = tmpIn,
                                expectedSha256Hex = receivedSha,
                                duplicatePolicy = duplicatePolicy
                            )
                        }
                    }
                    outcomes.add(outcome)

                    when (outcome.status) {
                        FolderFileStatus.VERIFIED_COMMITTED -> {
                            completedCount++
                            verifiedBytes += outcome.verifiedBytes
                            TransferProtocol.writeFrame(
                                output,
                                ProtocolFrame(
                                    type = ProtocolMessageType.FILE_VERIFIED,
                                    deviceId = deviceId,
                                    sessionId = sessionId,
                                    requestId = transferId,
                                    payload = TransferProtocol.encodeFields(expectedEntry.entryId)
                                )
                            )
                        }
                        FolderFileStatus.SKIPPED -> {
                            completedCount++
                            skippedCount++
                            TransferProtocol.writeFrame(
                                output,
                                ProtocolFrame(
                                    type = ProtocolMessageType.FILE_VERIFIED,
                                    deviceId = deviceId,
                                    sessionId = sessionId,
                                    requestId = transferId,
                                    payload = TransferProtocol.encodeFields(expectedEntry.entryId)
                                )
                            )
                        }
                        FolderFileStatus.FAILED -> {
                            failedCount++
                            TransferProtocol.writeFrame(
                                output,
                                ProtocolFrame(
                                    type = ProtocolMessageType.FILE_ERROR,
                                    deviceId = deviceId,
                                    sessionId = sessionId,
                                    requestId = transferId,
                                    payload = TransferProtocol.encodeFields(
                                        expectedEntry.entryId,
                                        outcome.errorMessage.orEmpty().take(240)
                                    )
                                )
                            )
                        }
                    }
                } finally {
                    runCatching { chunkTempFile.delete() }
                }

                queueManager?.updateProgress(
                    transferId = transferId,
                    completedItems = completedCount,
                    failedItems = failedCount,
                    verifiedBytes = verifiedBytes
                )
                onProgress(completedCount, manifest.totalFileCount, verifiedBytes, manifest.totalSizeBytes)
            }

            val summary = FolderReconstructionSummary(
                rootDirectoryPath = createdRoot.absolutePath,
                createdDirectories = createdDirCount,
                fileOutcomes = outcomes
            )
            val status = if (!summary.hasPartialFailure) {
                queueManager?.transitionStatus(transferId, TransferQueueStatus.COMPLETED)
                FolderTransferStatus.COMPLETED
            } else {
                queueManager?.transitionStatus(
                    transferId,
                    TransferQueueStatus.FAILED,
                    errorMessage = "${summary.failedFiles.size} file gagal diverifikasi.",
                    isResumable = true
                )
                FolderTransferStatus.PARTIAL_FAILURE
            }

            FolderTransferResult(
                transferId = transferId,
                status = status,
                completedFileCount = completedCount,
                skippedFileCount = skippedCount,
                failedFileCount = failedCount,
                createdDirectoryCount = createdDirCount,
                verifiedBytes = verifiedBytes,
                fileOutcomes = outcomes
            )
        } catch (_: CancellationSignal) {
            rootDir?.let { reconstructor.cleanupStagingForTransfer(it, transferId) }
            queueManager?.transitionStatus(
                transferId,
                TransferQueueStatus.PAUSED,
                errorMessage = "Transfer folder dihentikan. File terverifikasi tetap aman.",
                isResumable = true
            )
            FolderTransferResult(
                transferId = transferId,
                status = FolderTransferStatus.PAUSED_RESUMABLE,
                completedFileCount = 0,
                skippedFileCount = 0,
                failedFileCount = 0,
                createdDirectoryCount = 0,
                verifiedBytes = 0L
            )
        } catch (e: Exception) {
            rootDir?.let { reconstructor.cleanupStagingForTransfer(it, transferId) }
            queueManager?.transitionStatus(
                transferId,
                TransferQueueStatus.FAILED,
                errorMessage = e.message ?: "Transfer folder gagal.",
                isResumable = false
            )
            FolderTransferResult(
                transferId = transferId,
                status = FolderTransferStatus.FAILED,
                completedFileCount = 0,
                skippedFileCount = 0,
                failedFileCount = 0,
                createdDirectoryCount = 0,
                verifiedBytes = 0L,
                errorMessage = e.message ?: "Transfer folder gagal."
            )
        }
    }

    private fun writeChunkedManifest(
        output: OutputStream,
        deviceId: String,
        sessionId: String,
        transferId: String,
        encoded: ByteArray
    ) {
        val step = manifestChunkSizeBytes.coerceIn(1024, 192 * 1024)
        val totalChunks = ((encoded.size + step - 1) / step).coerceAtLeast(1)
        for (i in 0 until totalChunks) {
            val from = i * step
            val to = (from + step).coerceAtMost(encoded.size)
            val sliceLen = to - from
            val baos = ByteArrayOutputStream(12 + sliceLen)
            val dos = DataOutputStream(baos)
            dos.writeInt(i)
            dos.writeInt(totalChunks)
            dos.writeInt(sliceLen)
            dos.write(encoded, from, sliceLen)
            dos.flush()
            TransferProtocol.writeFrame(
                output,
                ProtocolFrame(
                    type = ProtocolMessageType.FOLDER_MANIFEST,
                    deviceId = deviceId,
                    sessionId = sessionId,
                    requestId = transferId,
                    payload = baos.toByteArray()
                )
            )
        }
    }

    private fun readChunkedManifest(input: InputStream): Pair<String, ByteArray> {
        val baos = ByteArrayOutputStream()
        var expectedIndex = 0
        var totalChunks = -1
        var requestId = ""
        while (true) {
            val frame = TransferProtocol.readFrame(input)
            if (frame.type != ProtocolMessageType.FOLDER_MANIFEST) {
                throw IOException("Diharapkan FOLDER_MANIFEST tetapi menerima ${frame.type}")
            }
            if (requestId.isEmpty()) requestId = frame.requestId
            val dis = DataInputStream(ByteArrayInputStream(frame.payload))
            val index = dis.readInt()
            val count = dis.readInt()
            val len = dis.readInt()
            if (count !in 1..64 || index != expectedIndex || len < 0 || len > manifestChunkSizeBytes * 2) {
                throw IOException("Potongan manifest folder tidak valid.")
            }
            if (totalChunks == -1) totalChunks = count
            val chunk = ByteArray(len)
            dis.readFully(chunk)
            baos.write(chunk)
            if (baos.size() > 1024 * 1024) {
                throw IOException("Ukuran manifest folder melebihi batas 1 MiB.")
            }
            expectedIndex++
            if (expectedIndex >= totalChunks) break
        }
        return requestId to baos.toByteArray()
    }

    private fun encodeEntryIdList(ids: List<String>): ByteArray {
        val baos = ByteArrayOutputStream()
        val dos = DataOutputStream(baos)
        dos.writeInt(ids.size)
        for (id in ids) {
            val b = id.toByteArray(Charsets.UTF_8)
            dos.writeInt(b.size)
            dos.write(b)
        }
        dos.flush()
        return baos.toByteArray()
    }

    private fun decodeEntryIdList(payload: ByteArray): List<String> {
        val dis = DataInputStream(ByteArrayInputStream(payload))
        val count = dis.readInt()
        require(count in 0..FolderPathValidator.MAX_ENTRIES) { "Daftar resume terlalu besar." }
        return buildList(count) {
            repeat(count) {
                val len = dis.readInt()
                require(len in 0..128) { "ID resume tidak valid." }
                val b = ByteArray(len)
                dis.readFully(b)
                add(String(b, Charsets.UTF_8))
            }
        }
    }

    private fun encodeChunkPayload(entryId: String, chunkIndex: Long, data: ByteArray, length: Int): ByteArray {
        val idBytes = entryId.toByteArray(Charsets.UTF_8)
        val baos = ByteArrayOutputStream(16 + idBytes.size + length)
        val dos = DataOutputStream(baos)
        dos.writeInt(idBytes.size)
        dos.write(idBytes)
        dos.writeLong(chunkIndex)
        dos.writeInt(length)
        dos.write(data, 0, length)
        dos.flush()
        return baos.toByteArray()
    }

    private fun decodeChunkPayload(payload: ByteArray): Pair<Long, ByteArray> {
        val dis = DataInputStream(ByteArrayInputStream(payload))
        val idLen = dis.readInt()
        require(idLen in 0..128) { "ID file chunk tidak valid." }
        dis.skipBytes(idLen)
        val chunkIdx = dis.readLong()
        val dataLen = dis.readInt()
        require(dataLen in 0..TransferProtocol.MAX_PAYLOAD_BYTES) { "Ukuran chunk tidak valid." }
        val buf = ByteArray(dataLen)
        dis.readFully(buf)
        return chunkIdx to buf
    }

    private fun sendCancel(output: OutputStream, deviceId: String, sessionId: String, transferId: String) {
        runCatching {
            TransferProtocol.writeFrame(
                output,
                ProtocolFrame(
                    type = ProtocolMessageType.TRANSFER_CANCEL,
                    deviceId = deviceId,
                    sessionId = sessionId,
                    requestId = transferId
                )
            )
        }
    }

    private class CancellationSignal : RuntimeException()
}

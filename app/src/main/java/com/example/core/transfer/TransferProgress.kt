package com.example.core.transfer

import com.example.domain.model.TransferDirection

/**
 * Policy controlling how receiver handles an incoming file whose sanitized name already exists.
 * Never silently overwrites existing user files.
 */
enum class DuplicateFilePolicy {
    AUTO_RENAME,
    SKIP,
    OVERWRITE_EXPLICIT
}

enum class TransferFileStatus {
    PENDING,
    TRANSFERRING,
    VERIFYING,
    VERIFIED_COMPLETED,
    SKIPPED,
    FAILED,
    CANCELLED
}

enum class TransferErrorCode {
    MANIFEST_INVALID,
    PATH_TRAVERSAL_BLOCKED,
    STORAGE_FULL,
    SOURCE_UNREADABLE,
    DUPLICATE_SKIPPED,
    SIZE_MISMATCH,
    SHA256_MISMATCH,
    DISCONNECTED,
    CANCELLED_BY_SENDER,
    CANCELLED_BY_RECEIVER,
    REJECTED_BY_RECEIVER,
    PROTOCOL_ERROR,
    IO_ERROR
}

data class TransferFileProgress(
    val fileId: String,
    val fileName: String,
    val totalBytes: Long,
    val bytesTransferred: Long,
    val status: TransferFileStatus,
    val verifiedSha256: String = "",
    val savedDisplayName: String = fileName,
    val errorMessage: String? = null
) {
    val progressFraction: Float
        get() = if (totalBytes <= 0L) {
            if (status == TransferFileStatus.VERIFIED_COMPLETED) 1f else 0f
        } else {
            (bytesTransferred.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 1f)
        }
}

/**
 * Real-time transfer metrics derived strictly from actual bytes read/written and elapsed time.
 * Never computed from timers or simulated values.
 */
data class TransferProgress(
    val transferId: String,
    val direction: TransferDirection,
    val peerName: String,
    val currentFileIndex: Int,
    val totalFileCount: Int,
    val currentFileName: String,
    val currentFileTotalBytes: Long,
    val currentFileBytesTransferred: Long,
    val totalBytes: Long,
    val totalBytesTransferred: Long,
    val speedBytesPerSecond: Double,
    val estimatedSecondsRemaining: Long?,
    val files: List<TransferFileProgress>
) {
    val overallFraction: Float
        get() = if (totalBytes <= 0L) {
            if (files.isNotEmpty() && files.all {
                    it.status == TransferFileStatus.VERIFIED_COMPLETED ||
                        it.status == TransferFileStatus.SKIPPED
                }
            ) {
                1f
            } else {
                0f
            }
        } else {
            (totalBytesTransferred.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 1f)
        }

    val overallPercent: Int
        get() {
            val raw = (overallFraction * 100f).toInt().coerceIn(0, 100)
            val allVerified = files.isNotEmpty() && files.all {
                it.status == TransferFileStatus.VERIFIED_COMPLETED ||
                    it.status == TransferFileStatus.SKIPPED
            }
            return if (raw >= 100 && !allVerified) 99 else raw
        }

    val speedMegabytesPerSecond: Double
        get() = speedBytesPerSecond / (1024.0 * 1024.0)
}

/**
 * Pending incoming manifest waiting for explicit receiver approval before any file is written.
 */
data class IncomingTransferOffer(
    val manifest: TransferManifest,
    val peerName: String,
    val availableStorageBytes: Long?,
    val hasSufficientStorage: Boolean
)

/**
 * Explicit lifecycle state of an active or completed Stage 3B file transfer.
 */
sealed interface TransferSessionState {
    data object Idle : TransferSessionState

    data class PreparingManifest(
        val fileCount: Int,
        val totalBytes: Long
    ) : TransferSessionState

    data class AwaitingManifestApproval(
        val manifest: TransferManifest,
        val peerName: String,
        val isIncoming: Boolean,
        val hasSufficientStorage: Boolean = true,
        val availableStorageBytes: Long? = null
    ) : TransferSessionState

    data class Transferring(
        val progress: TransferProgress
    ) : TransferSessionState

    data class Verifying(
        val progress: TransferProgress
    ) : TransferSessionState

    data class Completed(
        val transferId: String,
        val direction: TransferDirection,
        val peerName: String,
        val totalBytes: Long,
        val files: List<TransferFileProgress>,
        val durationMillis: Long
    ) : TransferSessionState

    data class Rejected(
        val peerName: String,
        val reason: String
    ) : TransferSessionState

    data class Cancelled(
        val peerName: String,
        val reason: String,
        val completedFileCount: Int,
        val totalFileCount: Int
    ) : TransferSessionState

    data class Failed(
        val peerName: String,
        val errorCode: TransferErrorCode,
        val message: String,
        val completedFileCount: Int,
        val totalFileCount: Int
    ) : TransferSessionState
}

/**
 * True while a transfer session requires foreground service ownership and socket keep-alive.
 */
val TransferSessionState.isActive: Boolean
    get() = this is TransferSessionState.PreparingManifest ||
        this is TransferSessionState.AwaitingManifestApproval ||
        this is TransferSessionState.Transferring ||
        this is TransferSessionState.Verifying

/**
 * Metadata extracted from an Android SAF content URI without loading file contents into RAM.
 */
data class SelectedLocalFile(
    val fileId: String,
    val uriString: String,
    val displayName: String,
    val sizeBytes: Long,
    val mimeType: String
)

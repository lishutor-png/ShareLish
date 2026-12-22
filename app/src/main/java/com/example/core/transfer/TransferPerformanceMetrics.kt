package com.example.core.transfer

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Scheduling mode abstraction for multi-file transfers.
 * Stage 4A uses [SEQUENTIAL] exclusively; [PARALLEL_PLANNED] is reserved for future stages
 * only after real two-device benchmarking and memory/TLS resource analysis.
 */
enum class TransferExecutionMode {
    SEQUENTIAL,
    PARALLEL_PLANNED
}

/**
 * Abstraction decoupling file ordering & scheduling from [FileTransferEngine] streaming I/O.
 */
interface TransferSchedulingStrategy {
    val mode: TransferExecutionMode
    fun orderFiles(files: List<TransferFileEntry>): List<TransferFileEntry>
}

class SequentialTransferStrategy : TransferSchedulingStrategy {
    override val mode: TransferExecutionMode = TransferExecutionMode.SEQUENTIAL
    override fun orderFiles(files: List<TransferFileEntry>): List<TransferFileEntry> = files
}

/**
 * Per-file measured timing & throughput snapshot.
 * Contains NO sensitive data (no IP, port, token, private key, or full storage path).
 */
data class FileTransferMetrics(
    val fileId: String,
    val byteSize: Long,
    val payloadTransferMillis: Long,
    val sha256VerificationMillis: Long,
    val status: TransferFileStatus
) {
    val averageThroughputMiBPerSec: Double
        get() = computeMiBPerSec(byteSize, payloadTransferMillis)
}

/**
 * End-to-end measured transfer performance breakdown.
 *
 * Strictly separates:
 * - [connectionPrepMillis] & [manifestAndApprovalMillis] (non-payload wait)
 * - [payloadTransferMillis] (actual chunk read/encrypt/write/read time)
 * - [sha256VerificationMillis] (digest finalize + verification/commit wait)
 * - [totalSessionMillis] (full wall duration)
 *
 * Throughput is ALWAYS computed from actual [totalPayloadBytes] divided by [payloadTransferMillis],
 * never from timers or including human approval wait time.
 */
data class TransferPerformanceMetrics(
    val transferId: String,
    val executionMode: TransferExecutionMode = TransferExecutionMode.SEQUENTIAL,
    val bufferSizeBytes: Int,
    val totalFileCount: Int,
    val succeededFileCount: Int,
    val skippedFileCount: Int,
    val failedFileCount: Int,
    val totalPayloadBytes: Long,
    val connectionPrepMillis: Long,
    val manifestAndApprovalMillis: Long,
    val payloadTransferMillis: Long,
    val sha256VerificationMillis: Long,
    val totalSessionMillis: Long,
    val isTlsEncrypted: Boolean,
    val tlsProtocol: String = "",
    val fileMetrics: List<FileTransferMetrics> = emptyList()
) {
    val averageThroughputMiBPerSec: Double
        get() = computeMiBPerSec(totalPayloadBytes, payloadTransferMillis)

    fun toSummaryLine(): String {
        val mib = totalPayloadBytes.toDouble() / (1024.0 * 1024.0)
        return "mode=$executionMode buf=${bufferSizeBytes / 1024}KiB tls=$isTlsEncrypted($tlsProtocol) " +
            "size=${"%.2f".format(mib)}MiB payload=${payloadTransferMillis}ms " +
            "verify=${sha256VerificationMillis}ms prep=${manifestAndApprovalMillis}ms " +
            "total=${totalSessionMillis}ms throughput=${"%.2f".format(averageThroughputMiBPerSec)}MiB/s " +
            "files=ok:$succeededFileCount/skip:$skippedFileCount/fail:$failedFileCount"
    }
}

private fun computeMiBPerSec(bytes: Long, durationMillis: Long): Double {
    if (bytes <= 0L || durationMillis <= 0L) return 0.0
    val mib = bytes.toDouble() / (1024.0 * 1024.0)
    val seconds = durationMillis.toDouble() / 1_000.0
    return if (seconds > 0.0) mib / seconds else 0.0
}

/**
 * Lightweight recorder retaining the latest measured transfer metrics in memory without
 * adding allocations inside the chunk streaming loop or storing any sensitive metadata.
 */
class TransferPerformanceRecorder {
    private val _latestMetrics = MutableStateFlow<TransferPerformanceMetrics?>(null)
    val latestMetrics: StateFlow<TransferPerformanceMetrics?> = _latestMetrics.asStateFlow()

    fun record(metrics: TransferPerformanceMetrics) {
        _latestMetrics.value = metrics
    }

    fun clear() {
        _latestMetrics.value = null
    }
}

package com.example.domain.model

enum class TransferDirection {
    SENT,
    RECEIVED
}

enum class TransferState {
    IDLE,
    PREPARING,
    IN_PROGRESS,
    RESUMABLE,
    COMPLETED,
    FAILED,
    CANCELLED
}

data class TransferSummary(
    val id: String,
    val fileName: String,
    val totalBytes: Long,
    val direction: TransferDirection,
    val peerDeviceName: String,
    val state: TransferState,
    val timestampMillis: Long
)

package com.example.domain.repository

import com.example.core.transfer.ActiveTransferJournal
import com.example.core.transfer.DuplicateFilePolicy
import com.example.core.transfer.IncomingTransferOffer
import com.example.core.transfer.SelectedLocalFile
import com.example.core.transfer.TransferSessionState
import com.example.domain.model.TransferSummary
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Coordinates real Stage 3B streaming file transfers, Stage 4B resumable recovery,
 * manifest consent, live progress, cancellation, and verified transfer history (no simulated records).
 */
interface TransferRepository {
    val lastTransfer: Flow<TransferSummary?>
    val transferHistory: Flow<List<TransferSummary>>
    val transferState: StateFlow<TransferSessionState>
    val incomingOffer: StateFlow<IncomingTransferOffer?>
    val selectedFiles: StateFlow<List<SelectedLocalFile>>
    val resumableTransfers: StateFlow<List<ActiveTransferJournal>>
        get() = EMPTY_RESUMABLE_FLOW

    fun addSelectedFiles(files: List<SelectedLocalFile>)
    fun removeSelectedFile(fileId: String)
    fun clearSelectedFiles()

    suspend fun startSendingSelectedFiles()
    suspend fun approveIncomingTransfer(
        transferId: String,
        duplicatePolicy: DuplicateFilePolicy = DuplicateFilePolicy.AUTO_RENAME
    ): Boolean
    suspend fun rejectIncomingTransfer(transferId: String): Boolean
    suspend fun cancelActiveTransfer(reason: String = "Transfer dibatalkan pengguna.")
    suspend fun handleNetworkLostDuringTransfer() {}
    suspend fun recoverInterruptedTransferIfNeeded(): Boolean = false
    suspend fun requestResumeTransfer(transferId: String): Result<Unit> =
        Result.failure(IllegalStateException("Resume belum tersedia pada repository ini."))
    suspend fun deleteResumableTransfer(transferId: String) {}
    fun resetTransferState()

    companion object {
        private val EMPTY_RESUMABLE_FLOW: StateFlow<List<ActiveTransferJournal>> =
            MutableStateFlow(emptyList())
    }
}


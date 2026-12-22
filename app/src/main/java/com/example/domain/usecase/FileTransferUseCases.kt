package com.example.domain.usecase

import com.example.core.transfer.ActiveTransferJournal
import com.example.core.transfer.DuplicateFilePolicy
import com.example.core.transfer.IncomingTransferOffer
import com.example.core.transfer.SelectedLocalFile
import com.example.core.transfer.TransferSessionState
import com.example.domain.repository.TransferRepository
import kotlinx.coroutines.flow.StateFlow

class ObserveFileTransferStateUseCase(
    private val transferRepository: TransferRepository
) {
    operator fun invoke(): StateFlow<TransferSessionState> = transferRepository.transferState
    fun incomingOffer(): StateFlow<IncomingTransferOffer?> = transferRepository.incomingOffer
    fun selectedFiles(): StateFlow<List<SelectedLocalFile>> = transferRepository.selectedFiles
}

class ManageSelectedFilesUseCase(
    private val transferRepository: TransferRepository
) {
    fun addFiles(files: List<SelectedLocalFile>) = transferRepository.addSelectedFiles(files)
    fun removeFile(fileId: String) = transferRepository.removeSelectedFile(fileId)
    fun clear() = transferRepository.clearSelectedFiles()
}

class StartFileTransferUseCase(
    private val transferRepository: TransferRepository
) {
    suspend operator fun invoke() = transferRepository.startSendingSelectedFiles()
}

class RespondIncomingTransferUseCase(
    private val transferRepository: TransferRepository
) {
    suspend fun approve(
        transferId: String,
        duplicatePolicy: DuplicateFilePolicy = DuplicateFilePolicy.AUTO_RENAME
    ): Boolean = transferRepository.approveIncomingTransfer(transferId, duplicatePolicy)

    suspend fun reject(transferId: String): Boolean =
        transferRepository.rejectIncomingTransfer(transferId)
}

class CancelFileTransferUseCase(
    private val transferRepository: TransferRepository
) {
    suspend operator fun invoke(reason: String = "Transfer dibatalkan pengguna.") =
        transferRepository.cancelActiveTransfer(reason)

    fun resetState() = transferRepository.resetTransferState()
}

class ObserveResumableTransfersUseCase(
    private val transferRepository: TransferRepository
) {
    operator fun invoke(): StateFlow<List<ActiveTransferJournal>> =
        transferRepository.resumableTransfers
}

class RequestResumeTransferUseCase(
    private val transferRepository: TransferRepository
) {
    suspend operator fun invoke(transferId: String): Result<Unit> =
        transferRepository.requestResumeTransfer(transferId)
}

class DeleteResumableTransferUseCase(
    private val transferRepository: TransferRepository
) {
    suspend operator fun invoke(transferId: String) =
        transferRepository.deleteResumableTransfer(transferId)
}

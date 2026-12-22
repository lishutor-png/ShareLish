package com.example.feature.transfer

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.core.network.tcp.ConnectionState
import com.example.core.network.tcp.IncomingConnectionRequest
import com.example.core.transfer.DuplicateFilePolicy
import com.example.core.transfer.IncomingTransferOffer
import com.example.core.transfer.SelectedLocalFile
import com.example.core.transfer.TransferSessionState
import com.example.domain.usecase.CancelFileTransferUseCase
import com.example.domain.usecase.DisconnectSessionUseCase
import com.example.domain.usecase.ManageSelectedFilesUseCase
import com.example.domain.usecase.ObserveConnectionStateUseCase
import com.example.domain.usecase.ObserveFileTransferStateUseCase
import com.example.domain.usecase.RespondIncomingConnectionUseCase
import com.example.domain.usecase.RespondIncomingTransferUseCase
import com.example.domain.usecase.StartFileTransferUseCase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class TransferUiState(
    val connectionState: ConnectionState = ConnectionState.Idle,
    val incomingRequest: IncomingConnectionRequest? = null,
    val transferState: TransferSessionState = TransferSessionState.Idle,
    val incomingOffer: IncomingTransferOffer? = null,
    val selectedFiles: List<SelectedLocalFile> = emptyList(),
    val selectedDuplicatePolicy: DuplicateFilePolicy = DuplicateFilePolicy.AUTO_RENAME
)

class TransferViewModel(
    observeConnectionStateUseCase: ObserveConnectionStateUseCase,
    observeFileTransferStateUseCase: ObserveFileTransferStateUseCase,
    private val respondIncomingConnectionUseCase: RespondIncomingConnectionUseCase,
    private val disconnectSessionUseCase: DisconnectSessionUseCase,
    private val manageSelectedFilesUseCase: ManageSelectedFilesUseCase,
    private val startFileTransferUseCase: StartFileTransferUseCase,
    private val respondIncomingTransferUseCase: RespondIncomingTransferUseCase,
    private val cancelFileTransferUseCase: CancelFileTransferUseCase
) : ViewModel() {

    private val selectedDuplicatePolicy = MutableStateFlow(DuplicateFilePolicy.AUTO_RENAME)

    private val fileTransferTuple = combine(
        observeFileTransferStateUseCase(),
        observeFileTransferStateUseCase.incomingOffer(),
        observeFileTransferStateUseCase.selectedFiles(),
        selectedDuplicatePolicy
    ) { transferState, incomingOffer, selectedFiles, policy ->
        TransferTuple(transferState, incomingOffer, selectedFiles, policy)
    }

    val uiState: StateFlow<TransferUiState> = combine(
        observeConnectionStateUseCase(),
        observeConnectionStateUseCase.incomingRequest(),
        fileTransferTuple
    ) { connectionState, incomingRequest, ft ->
        TransferUiState(
            connectionState = connectionState,
            incomingRequest = incomingRequest,
            transferState = ft.transferState,
            incomingOffer = ft.incomingOffer,
            selectedFiles = ft.selectedFiles,
            selectedDuplicatePolicy = ft.policy
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = TransferUiState(
            connectionState = observeConnectionStateUseCase().value,
            incomingRequest = observeConnectionStateUseCase.incomingRequest().value,
            transferState = observeFileTransferStateUseCase().value,
            incomingOffer = observeFileTransferStateUseCase.incomingOffer().value,
            selectedFiles = observeFileTransferStateUseCase.selectedFiles().value
        )
    )

    private data class TransferTuple(
        val transferState: TransferSessionState,
        val incomingOffer: IncomingTransferOffer?,
        val selectedFiles: List<SelectedLocalFile>,
        val policy: DuplicateFilePolicy
    )

    fun approveIncomingConnection(sessionId: String) {
        viewModelScope.launch {
            respondIncomingConnectionUseCase.approve(sessionId)
        }
    }

    fun rejectIncomingConnection(sessionId: String) {
        viewModelScope.launch {
            respondIncomingConnectionUseCase.reject(sessionId)
        }
    }

    fun confirmVerificationCode(sessionId: String) {
        viewModelScope.launch {
            respondIncomingConnectionUseCase.confirmCode(sessionId)
        }
    }

    fun rejectVerificationCode(sessionId: String) {
        viewModelScope.launch {
            respondIncomingConnectionUseCase.rejectCode(sessionId)
        }
    }

    fun addSelectedFiles(files: List<SelectedLocalFile>) {
        manageSelectedFilesUseCase.addFiles(files)
    }

    fun removeSelectedFile(fileId: String) {
        manageSelectedFilesUseCase.removeFile(fileId)
    }

    fun clearSelectedFiles() {
        manageSelectedFilesUseCase.clear()
    }

    fun startSendingFiles() {
        viewModelScope.launch {
            startFileTransferUseCase()
        }
    }

    fun selectDuplicatePolicy(policy: DuplicateFilePolicy) {
        selectedDuplicatePolicy.value = policy
    }

    fun approveIncomingTransfer(transferId: String) {
        val policy = selectedDuplicatePolicy.value
        viewModelScope.launch {
            respondIncomingTransferUseCase.approve(transferId, policy)
        }
    }

    fun rejectIncomingTransfer(transferId: String) {
        viewModelScope.launch {
            respondIncomingTransferUseCase.reject(transferId)
        }
    }

    fun cancelActiveTransfer() {
        viewModelScope.launch {
            cancelFileTransferUseCase("Transfer dibatalkan pengguna.")
        }
    }

    fun resetTransferState() {
        cancelFileTransferUseCase.resetState()
    }

    fun cancelOrDisconnect() {
        viewModelScope.launch {
            cancelFileTransferUseCase("Koneksi diakhiri.")
            disconnectSessionUseCase()
        }
    }

    companion object {
        fun factory(
            observeConnectionStateUseCase: ObserveConnectionStateUseCase,
            observeFileTransferStateUseCase: ObserveFileTransferStateUseCase,
            respondIncomingConnectionUseCase: RespondIncomingConnectionUseCase,
            disconnectSessionUseCase: DisconnectSessionUseCase,
            manageSelectedFilesUseCase: ManageSelectedFilesUseCase,
            startFileTransferUseCase: StartFileTransferUseCase,
            respondIncomingTransferUseCase: RespondIncomingTransferUseCase,
            cancelFileTransferUseCase: CancelFileTransferUseCase
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return TransferViewModel(
                    observeConnectionStateUseCase = observeConnectionStateUseCase,
                    observeFileTransferStateUseCase = observeFileTransferStateUseCase,
                    respondIncomingConnectionUseCase = respondIncomingConnectionUseCase,
                    disconnectSessionUseCase = disconnectSessionUseCase,
                    manageSelectedFilesUseCase = manageSelectedFilesUseCase,
                    startFileTransferUseCase = startFileTransferUseCase,
                    respondIncomingTransferUseCase = respondIncomingTransferUseCase,
                    cancelFileTransferUseCase = cancelFileTransferUseCase
                ) as T
            }
        }
    }
}

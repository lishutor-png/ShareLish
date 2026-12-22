package com.example.feature.history

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.core.transfer.ActiveTransferJournal
import com.example.domain.model.TransferSummary
import com.example.domain.usecase.DeleteResumableTransferUseCase
import com.example.domain.usecase.GetTransferHistoryUseCase
import com.example.domain.usecase.ObserveResumableTransfersUseCase
import com.example.domain.usecase.RequestResumeTransferUseCase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class HistoryUiState(
    val items: List<TransferSummary> = emptyList(),
    val resumableTransfers: List<ActiveTransferJournal> = emptyList(),
    val resumeFeedback: String? = null,
    val isLoading: Boolean = true
)

class HistoryViewModel(
    getTransferHistoryUseCase: GetTransferHistoryUseCase,
    observeResumableTransfersUseCase: ObserveResumableTransfersUseCase? = null,
    private val requestResumeTransferUseCase: RequestResumeTransferUseCase? = null,
    private val deleteResumableTransferUseCase: DeleteResumableTransferUseCase? = null
) : ViewModel() {

    private val resumablesFlow = observeResumableTransfersUseCase?.invoke()
        ?: flowOf(emptyList())
    private val resumeFeedback = MutableStateFlow<String?>(null)

    val uiState: StateFlow<HistoryUiState> = combine(
        getTransferHistoryUseCase(),
        resumablesFlow,
        resumeFeedback
    ) { items, resumables, feedback ->
        HistoryUiState(
            items = items,
            resumableTransfers = resumables,
            resumeFeedback = feedback,
            isLoading = false
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = HistoryUiState(isLoading = true)
    )

    fun resumeTransfer(transferId: String) {
        val useCase = requestResumeTransferUseCase ?: return
        viewModelScope.launch {
            val result = useCase(transferId)
            result.onFailure { error ->
                resumeFeedback.value = error.message
                    ?: "Hubungkan kembali kedua perangkat di Wi-Fi lokal yang sama."
            }
        }
    }

    fun deleteResumableTransfer(transferId: String) {
        val useCase = deleteResumableTransferUseCase ?: return
        viewModelScope.launch {
            useCase(transferId)
        }
    }

    fun consumeResumeFeedback() {
        resumeFeedback.value = null
    }

    companion object {
        fun factory(
            getTransferHistoryUseCase: GetTransferHistoryUseCase,
            observeResumableTransfersUseCase: ObserveResumableTransfersUseCase? = null,
            requestResumeTransferUseCase: RequestResumeTransferUseCase? = null,
            deleteResumableTransferUseCase: DeleteResumableTransferUseCase? = null
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return HistoryViewModel(
                    getTransferHistoryUseCase = getTransferHistoryUseCase,
                    observeResumableTransfersUseCase = observeResumableTransfersUseCase,
                    requestResumeTransferUseCase = requestResumeTransferUseCase,
                    deleteResumableTransferUseCase = deleteResumableTransferUseCase
                ) as T
            }
        }
    }
}

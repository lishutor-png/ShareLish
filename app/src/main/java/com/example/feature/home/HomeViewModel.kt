package com.example.feature.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.core.network.NetworkStatus
import com.example.core.transfer.ActiveTransferJournal
import com.example.core.transfer.TransferSessionState
import com.example.domain.model.DeviceIdentity
import com.example.domain.model.StorageFolderOption
import com.example.domain.model.TransferSummary
import com.example.domain.usecase.CancelFileTransferUseCase
import com.example.domain.usecase.DeleteResumableTransferUseCase
import com.example.domain.usecase.GetDeviceSettingsUseCase
import com.example.domain.usecase.GetLastTransferSummaryUseCase
import com.example.domain.usecase.ObserveFileTransferStateUseCase
import com.example.domain.usecase.ObserveNetworkStatusUseCase
import com.example.domain.usecase.ObserveResumableTransfersUseCase
import com.example.domain.usecase.RequestResumeTransferUseCase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class HomeUiState(
    val deviceIdentity: DeviceIdentity = DeviceIdentity(
        displayName = "",
        defaultModelName = "",
        isCustomName = false
    ),
    val storageFolder: StorageFolderOption = StorageFolderOption.DOWNLOADS,
    val networkStatus: NetworkStatus = NetworkStatus.Disconnected,
    val lastTransfer: TransferSummary? = null,
    val activeTransferState: TransferSessionState = TransferSessionState.Idle,
    val resumableTransfers: List<ActiveTransferJournal> = emptyList(),
    val resumeFeedback: String? = null,
    val isLoading: Boolean = true
)

class HomeViewModel(
    getDeviceSettingsUseCase: GetDeviceSettingsUseCase,
    observeNetworkStatusUseCase: ObserveNetworkStatusUseCase,
    getLastTransferSummaryUseCase: GetLastTransferSummaryUseCase,
    observeFileTransferStateUseCase: ObserveFileTransferStateUseCase? = null,
    private val cancelFileTransferUseCase: CancelFileTransferUseCase? = null,
    observeResumableTransfersUseCase: ObserveResumableTransfersUseCase? = null,
    private val requestResumeTransferUseCase: RequestResumeTransferUseCase? = null,
    private val deleteResumableTransferUseCase: DeleteResumableTransferUseCase? = null
) : ViewModel() {

    private val transferStateFlow = observeFileTransferStateUseCase?.invoke()
        ?: flowOf(TransferSessionState.Idle)
    private val resumablesFlow = observeResumableTransfersUseCase?.invoke()
        ?: flowOf(emptyList())
    private val resumeFeedback = MutableStateFlow<String?>(null)

    private val baseFlow = combine(
        getDeviceSettingsUseCase(),
        observeNetworkStatusUseCase(),
        getLastTransferSummaryUseCase(),
        transferStateFlow
    ) { settings, network, lastTransfer, activeTransfer ->
        HomeUiState(
            deviceIdentity = settings.deviceIdentity,
            storageFolder = settings.storageFolder,
            networkStatus = network,
            lastTransfer = lastTransfer,
            activeTransferState = activeTransfer,
            isLoading = false
        )
    }

    val uiState: StateFlow<HomeUiState> = combine(
        baseFlow,
        resumablesFlow,
        resumeFeedback
    ) { base, resumables, feedback ->
        base.copy(
            resumableTransfers = resumables,
            resumeFeedback = feedback
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = HomeUiState(
            networkStatus = observeNetworkStatusUseCase.currentStatus(),
            isLoading = true
        )
    )

    fun cancelActiveTransfer() {
        val useCase = cancelFileTransferUseCase ?: return
        viewModelScope.launch {
            useCase("Transfer dibatalkan dari Beranda.")
        }
    }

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
            getDeviceSettingsUseCase: GetDeviceSettingsUseCase,
            observeNetworkStatusUseCase: ObserveNetworkStatusUseCase,
            getLastTransferSummaryUseCase: GetLastTransferSummaryUseCase,
            observeFileTransferStateUseCase: ObserveFileTransferStateUseCase? = null,
            cancelFileTransferUseCase: CancelFileTransferUseCase? = null,
            observeResumableTransfersUseCase: ObserveResumableTransfersUseCase? = null,
            requestResumeTransferUseCase: RequestResumeTransferUseCase? = null,
            deleteResumableTransferUseCase: DeleteResumableTransferUseCase? = null
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return HomeViewModel(
                    getDeviceSettingsUseCase = getDeviceSettingsUseCase,
                    observeNetworkStatusUseCase = observeNetworkStatusUseCase,
                    getLastTransferSummaryUseCase = getLastTransferSummaryUseCase,
                    observeFileTransferStateUseCase = observeFileTransferStateUseCase,
                    cancelFileTransferUseCase = cancelFileTransferUseCase,
                    observeResumableTransfersUseCase = observeResumableTransfersUseCase,
                    requestResumeTransferUseCase = requestResumeTransferUseCase,
                    deleteResumableTransferUseCase = deleteResumableTransferUseCase
                ) as T
            }
        }
    }
}

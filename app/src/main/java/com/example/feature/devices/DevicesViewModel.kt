package com.example.feature.devices

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.core.network.NetworkStatus
import com.example.domain.usecase.ObserveNetworkStatusUseCase
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

data class DevicesUiState(
    val networkStatus: NetworkStatus = NetworkStatus.Disconnected,
    val isDiscoveryEnabled: Boolean = false
)

class DevicesViewModel(
    observeNetworkStatusUseCase: ObserveNetworkStatusUseCase
) : ViewModel() {

    val uiState: StateFlow<DevicesUiState> = observeNetworkStatusUseCase()
        .map { network ->
            DevicesUiState(
                networkStatus = network,
                isDiscoveryEnabled = false
            )
        }.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = DevicesUiState(
                networkStatus = observeNetworkStatusUseCase.currentStatus()
            )
        )

    companion object {
        fun factory(
            observeNetworkStatusUseCase: ObserveNetworkStatusUseCase
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return DevicesViewModel(observeNetworkStatusUseCase) as T
            }
        }
    }
}

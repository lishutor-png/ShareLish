package com.example.feature.sender

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.core.network.NetworkStatus
import com.example.core.network.nsd.DiscoveredDevice
import com.example.core.network.nsd.NsdDiscoveryState
import com.example.core.network.tcp.ConnectionState
import com.example.domain.model.DeviceIdentity
import com.example.domain.usecase.ConnectToDeviceUseCase
import com.example.domain.usecase.GetDeviceSettingsUseCase
import com.example.domain.usecase.ObserveConnectionStateUseCase
import com.example.domain.usecase.ObserveDiscoveredDevicesUseCase
import com.example.domain.usecase.ObserveDiscoveryStateUseCase
import com.example.domain.usecase.ObserveNetworkStatusUseCase
import com.example.domain.usecase.RefreshDiscoveryUseCase
import com.example.domain.usecase.StartDiscoveryUseCase
import com.example.domain.usecase.StopDiscoveryUseCase
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class SenderUiState(
    val deviceIdentity: DeviceIdentity = DeviceIdentity("", "", false),
    val networkStatus: NetworkStatus = NetworkStatus.Disconnected,
    val discoveryState: NsdDiscoveryState = NsdDiscoveryState.Inactive,
    val discoveredDevices: List<DiscoveredDevice> = emptyList(),
    val connectionState: ConnectionState = ConnectionState.Idle
)

class SenderViewModel(
    getDeviceSettingsUseCase: GetDeviceSettingsUseCase,
    observeNetworkStatusUseCase: ObserveNetworkStatusUseCase,
    observeDiscoveryStateUseCase: ObserveDiscoveryStateUseCase,
    observeDiscoveredDevicesUseCase: ObserveDiscoveredDevicesUseCase,
    observeConnectionStateUseCase: ObserveConnectionStateUseCase,
    private val startDiscoveryUseCase: StartDiscoveryUseCase,
    private val refreshDiscoveryUseCase: RefreshDiscoveryUseCase,
    private val stopDiscoveryUseCase: StopDiscoveryUseCase,
    private val connectToDeviceUseCase: ConnectToDeviceUseCase
) : ViewModel() {

    val uiState: StateFlow<SenderUiState> = combine(
        getDeviceSettingsUseCase(),
        observeNetworkStatusUseCase(),
        observeDiscoveryStateUseCase(),
        observeDiscoveredDevicesUseCase(),
        observeConnectionStateUseCase()
    ) { settings, network, discoveryState, devices, connectionState ->
        SenderUiState(
            deviceIdentity = settings.deviceIdentity,
            networkStatus = network,
            discoveryState = discoveryState,
            discoveredDevices = devices,
            connectionState = connectionState
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = SenderUiState(
            networkStatus = observeNetworkStatusUseCase.currentStatus(),
            discoveryState = observeDiscoveryStateUseCase().value,
            discoveredDevices = observeDiscoveredDevicesUseCase().value,
            connectionState = observeConnectionStateUseCase().value
        )
    )

    fun startDiscovery() {
        viewModelScope.launch {
            startDiscoveryUseCase()
        }
    }

    fun refreshDiscovery() {
        viewModelScope.launch {
            refreshDiscoveryUseCase()
        }
    }

    fun stopDiscovery() {
        viewModelScope.launch {
            stopDiscoveryUseCase()
        }
    }

    fun connectToDevice(device: DiscoveredDevice) {
        viewModelScope.launch {
            connectToDeviceUseCase(device)
        }
    }

    companion object {
        fun factory(
            getDeviceSettingsUseCase: GetDeviceSettingsUseCase,
            observeNetworkStatusUseCase: ObserveNetworkStatusUseCase,
            observeDiscoveryStateUseCase: ObserveDiscoveryStateUseCase,
            observeDiscoveredDevicesUseCase: ObserveDiscoveredDevicesUseCase,
            observeConnectionStateUseCase: ObserveConnectionStateUseCase,
            startDiscoveryUseCase: StartDiscoveryUseCase,
            refreshDiscoveryUseCase: RefreshDiscoveryUseCase,
            stopDiscoveryUseCase: StopDiscoveryUseCase,
            connectToDeviceUseCase: ConnectToDeviceUseCase
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return SenderViewModel(
                    getDeviceSettingsUseCase = getDeviceSettingsUseCase,
                    observeNetworkStatusUseCase = observeNetworkStatusUseCase,
                    observeDiscoveryStateUseCase = observeDiscoveryStateUseCase,
                    observeDiscoveredDevicesUseCase = observeDiscoveredDevicesUseCase,
                    observeConnectionStateUseCase = observeConnectionStateUseCase,
                    startDiscoveryUseCase = startDiscoveryUseCase,
                    refreshDiscoveryUseCase = refreshDiscoveryUseCase,
                    stopDiscoveryUseCase = stopDiscoveryUseCase,
                    connectToDeviceUseCase = connectToDeviceUseCase
                ) as T
            }
        }
    }
}

package com.example.feature.receiver

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.core.network.NetworkStatus
import com.example.core.network.nsd.NsdRegistrationState
import com.example.core.network.tcp.ConnectionState
import com.example.core.network.tcp.IncomingConnectionRequest
import com.example.core.network.tcp.TcpServerState
import com.example.domain.model.DeviceIdentity
import com.example.domain.model.StorageFolderOption
import com.example.domain.usecase.GetDeviceSettingsUseCase
import com.example.domain.usecase.ObserveConnectionStateUseCase
import com.example.domain.usecase.ObserveNetworkStatusUseCase
import com.example.domain.usecase.ObserveNsdRegistrationStateUseCase
import com.example.domain.usecase.RespondIncomingConnectionUseCase
import com.example.domain.usecase.RetryReceivingAdvertisementUseCase
import com.example.domain.usecase.StartReceivingAdvertisementUseCase
import com.example.domain.usecase.StopReceivingAdvertisementUseCase
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class ReceiverUiState(
    val deviceIdentity: DeviceIdentity = DeviceIdentity("", "", false),
    val storageFolder: StorageFolderOption = StorageFolderOption.DOWNLOADS,
    val networkStatus: NetworkStatus = NetworkStatus.Disconnected,
    val nsdState: NsdRegistrationState = NsdRegistrationState.Inactive,
    val isReceiveModeEnabled: Boolean = false,
    val serverState: TcpServerState = TcpServerState.Stopped,
    val incomingRequest: IncomingConnectionRequest? = null,
    val connectionState: ConnectionState = ConnectionState.Idle
)

private data class ReceiverConnectionSnapshot(
    val serverState: TcpServerState,
    val incomingRequest: IncomingConnectionRequest?,
    val connectionState: ConnectionState
)

class ReceiverViewModel(
    getDeviceSettingsUseCase: GetDeviceSettingsUseCase,
    observeNetworkStatusUseCase: ObserveNetworkStatusUseCase,
    observeNsdRegistrationStateUseCase: ObserveNsdRegistrationStateUseCase,
    observeConnectionStateUseCase: ObserveConnectionStateUseCase,
    private val startReceivingAdvertisementUseCase: StartReceivingAdvertisementUseCase,
    private val stopReceivingAdvertisementUseCase: StopReceivingAdvertisementUseCase,
    private val retryReceivingAdvertisementUseCase: RetryReceivingAdvertisementUseCase,
    private val respondIncomingConnectionUseCase: RespondIncomingConnectionUseCase
) : ViewModel() {

    private val connectionSnapshot = combine(
        observeConnectionStateUseCase.serverState(),
        observeConnectionStateUseCase.incomingRequest(),
        observeConnectionStateUseCase()
    ) { server, incoming, connection ->
        ReceiverConnectionSnapshot(
            serverState = server,
            incomingRequest = incoming,
            connectionState = connection
        )
    }

    val uiState: StateFlow<ReceiverUiState> = combine(
        getDeviceSettingsUseCase(),
        observeNetworkStatusUseCase(),
        observeNsdRegistrationStateUseCase(),
        observeNsdRegistrationStateUseCase.isReceiveModeEnabled(),
        connectionSnapshot
    ) { settings, network, nsdState, isEnabled, conn ->
        ReceiverUiState(
            deviceIdentity = settings.deviceIdentity,
            storageFolder = settings.storageFolder,
            networkStatus = network,
            nsdState = nsdState,
            isReceiveModeEnabled = isEnabled,
            serverState = conn.serverState,
            incomingRequest = conn.incomingRequest,
            connectionState = conn.connectionState
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = ReceiverUiState(
            networkStatus = observeNetworkStatusUseCase.currentStatus(),
            nsdState = observeNsdRegistrationStateUseCase().value,
            isReceiveModeEnabled = observeNsdRegistrationStateUseCase.isReceiveModeEnabled().value,
            serverState = observeConnectionStateUseCase.serverState().value,
            incomingRequest = observeConnectionStateUseCase.incomingRequest().value,
            connectionState = observeConnectionStateUseCase().value
        )
    )

    fun startReceiving() {
        viewModelScope.launch {
            startReceivingAdvertisementUseCase()
        }
    }

    fun stopReceiving() {
        viewModelScope.launch {
            stopReceivingAdvertisementUseCase()
        }
    }

    fun toggleReceiving(enabled: Boolean) {
        if (enabled) startReceiving() else stopReceiving()
    }

    fun retryRegistration() {
        viewModelScope.launch {
            retryReceivingAdvertisementUseCase()
        }
    }

    fun approveIncoming(sessionId: String) {
        viewModelScope.launch {
            respondIncomingConnectionUseCase.approve(sessionId)
        }
    }

    fun rejectIncoming(sessionId: String) {
        viewModelScope.launch {
            respondIncomingConnectionUseCase.reject(sessionId)
        }
    }

    companion object {
        fun factory(
            getDeviceSettingsUseCase: GetDeviceSettingsUseCase,
            observeNetworkStatusUseCase: ObserveNetworkStatusUseCase,
            observeNsdRegistrationStateUseCase: ObserveNsdRegistrationStateUseCase,
            observeConnectionStateUseCase: ObserveConnectionStateUseCase,
            startReceivingAdvertisementUseCase: StartReceivingAdvertisementUseCase,
            stopReceivingAdvertisementUseCase: StopReceivingAdvertisementUseCase,
            retryReceivingAdvertisementUseCase: RetryReceivingAdvertisementUseCase,
            respondIncomingConnectionUseCase: RespondIncomingConnectionUseCase
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return ReceiverViewModel(
                    getDeviceSettingsUseCase = getDeviceSettingsUseCase,
                    observeNetworkStatusUseCase = observeNetworkStatusUseCase,
                    observeNsdRegistrationStateUseCase = observeNsdRegistrationStateUseCase,
                    observeConnectionStateUseCase = observeConnectionStateUseCase,
                    startReceivingAdvertisementUseCase = startReceivingAdvertisementUseCase,
                    stopReceivingAdvertisementUseCase = stopReceivingAdvertisementUseCase,
                    retryReceivingAdvertisementUseCase = retryReceivingAdvertisementUseCase,
                    respondIncomingConnectionUseCase = respondIncomingConnectionUseCase
                ) as T
            }
        }
    }
}

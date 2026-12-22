package com.example.domain.usecase

import com.example.core.network.nsd.DiscoveredDevice
import com.example.core.network.tcp.ConnectionState
import com.example.core.network.tcp.IncomingConnectionRequest
import com.example.core.network.tcp.TcpServerState
import com.example.domain.repository.ConnectionRepository
import kotlinx.coroutines.flow.StateFlow

class ObserveConnectionStateUseCase(
    private val connectionRepository: ConnectionRepository
) {
    operator fun invoke(): StateFlow<ConnectionState> = connectionRepository.connectionState
    fun incomingRequest(): StateFlow<IncomingConnectionRequest?> = connectionRepository.incomingRequest
    fun serverState(): StateFlow<TcpServerState> = connectionRepository.serverState
}

class ConnectToDeviceUseCase(
    private val connectionRepository: ConnectionRepository
) {
    suspend operator fun invoke(device: DiscoveredDevice) =
        connectionRepository.connectToDevice(device)
}

class RespondIncomingConnectionUseCase(
    private val connectionRepository: ConnectionRepository
) {
    suspend fun approve(sessionId: String): Boolean =
        connectionRepository.approveIncomingRequest(sessionId)

    suspend fun reject(sessionId: String): Boolean =
        connectionRepository.rejectIncomingRequest(sessionId)

    suspend fun confirmCode(sessionId: String): Boolean =
        connectionRepository.confirmVerificationCode(sessionId)

    suspend fun rejectCode(sessionId: String): Boolean =
        connectionRepository.rejectVerificationCode(sessionId)
}

class DisconnectSessionUseCase(
    private val connectionRepository: ConnectionRepository
) {
    suspend operator fun invoke() = connectionRepository.cancelOrDisconnect()
    suspend fun resetIdle() = connectionRepository.resetIdle()
}

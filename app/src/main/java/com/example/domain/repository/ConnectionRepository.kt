package com.example.domain.repository

import com.example.core.network.nsd.DiscoveredDevice
import com.example.core.network.tcp.ConnectionState
import com.example.core.network.tcp.IncomingConnectionRequest
import com.example.core.network.tcp.TcpServerState
import kotlinx.coroutines.flow.StateFlow

/**
 * Coordinates TCP client/server connection sessions, consent requests, and connectivity cleanup.
 */
interface ConnectionRepository {
    val connectionState: StateFlow<ConnectionState>
    val incomingRequest: StateFlow<IncomingConnectionRequest?>
    val serverState: StateFlow<TcpServerState>

    suspend fun connectToDevice(device: DiscoveredDevice)
    suspend fun approveIncomingRequest(sessionId: String): Boolean
    suspend fun rejectIncomingRequest(sessionId: String): Boolean
    suspend fun confirmVerificationCode(sessionId: String): Boolean = approveIncomingRequest(sessionId)
    suspend fun rejectVerificationCode(sessionId: String): Boolean = rejectIncomingRequest(sessionId)
    suspend fun cancelOrDisconnect()
    suspend fun resetIdle()
    suspend fun shutdown()
}

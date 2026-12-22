package com.example.domain.model

import kotlinx.coroutines.flow.Flow

/**
 * Architectural contract for Stage 2 peer discovery (NSD / mDNS).
 * No active discovery implementation is wired in Stage 1.
 */
data class DiscoveredPeer(
    val serviceId: String,
    val displayName: String,
    val serviceType: String
)

interface DiscoveryService {
    val peers: Flow<List<DiscoveredPeer>>
    val isActive: Flow<Boolean>
    suspend fun startDiscovery()
    suspend fun stopDiscovery()
}

/**
 * Architectural contract for Stage 2 local TCP socket transport.
 * Separating transport behind this contract keeps UI and ViewModels decoupled from socket details.
 */
interface TransferTransport {
    val sessionState: Flow<TransferState>
    suspend fun close()
}

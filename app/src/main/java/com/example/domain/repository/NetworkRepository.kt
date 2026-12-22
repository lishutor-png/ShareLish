package com.example.domain.repository

import com.example.core.network.NetworkStatus
import kotlinx.coroutines.flow.Flow

/**
 * Contract for observing local Wi-Fi and LAN connectivity reactively.
 * Designed so Stage 2 NSD/mDNS discovery and TCP sockets can subscribe to this same source.
 */
interface NetworkRepository {
    val networkStatus: Flow<NetworkStatus>
    fun getCurrentStatus(): NetworkStatus
}

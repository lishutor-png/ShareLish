package com.example.core.network

import kotlinx.coroutines.flow.Flow

interface NetworkMonitor {
    fun observeNetworkStatus(): Flow<NetworkStatus>
    fun getCurrentNetworkStatus(): NetworkStatus
}

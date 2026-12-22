package com.example.data.repository

import com.example.core.network.NetworkMonitor
import com.example.core.network.NetworkStatus
import com.example.domain.repository.NetworkRepository
import kotlinx.coroutines.flow.Flow

class DefaultNetworkRepository(
    private val networkMonitor: NetworkMonitor
) : NetworkRepository {

    override val networkStatus: Flow<NetworkStatus> = networkMonitor.observeNetworkStatus()

    override fun getCurrentStatus(): NetworkStatus = networkMonitor.getCurrentNetworkStatus()
}

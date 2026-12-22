package com.example.domain.repository

import com.example.core.network.nsd.DiscoveredDevice
import com.example.core.network.nsd.NsdDiscoveryState
import kotlinx.coroutines.flow.StateFlow

/**
 * Coordinates local ShareLish peer discovery with connectivity changes and own device identity.
 */
interface DiscoveryRepository {
    val discoveryState: StateFlow<NsdDiscoveryState>
    val discoveredDevices: StateFlow<List<DiscoveredDevice>>
    val isDiscoveryEnabled: StateFlow<Boolean>

    suspend fun startDiscovery()
    suspend fun refreshDiscovery()
    suspend fun stopDiscovery()
    suspend fun shutdown()
}

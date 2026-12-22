package com.example.domain.usecase

import com.example.core.network.nsd.DiscoveredDevice
import com.example.core.network.nsd.NsdDiscoveryState
import com.example.domain.repository.DiscoveryRepository
import kotlinx.coroutines.flow.StateFlow

class ObserveDiscoveryStateUseCase(
    private val discoveryRepository: DiscoveryRepository
) {
    operator fun invoke(): StateFlow<NsdDiscoveryState> = discoveryRepository.discoveryState
    fun isEnabled(): StateFlow<Boolean> = discoveryRepository.isDiscoveryEnabled
}

class ObserveDiscoveredDevicesUseCase(
    private val discoveryRepository: DiscoveryRepository
) {
    operator fun invoke(): StateFlow<List<DiscoveredDevice>> = discoveryRepository.discoveredDevices
}

class StartDiscoveryUseCase(
    private val discoveryRepository: DiscoveryRepository
) {
    suspend operator fun invoke() = discoveryRepository.startDiscovery()
}

class RefreshDiscoveryUseCase(
    private val discoveryRepository: DiscoveryRepository
) {
    suspend operator fun invoke() = discoveryRepository.refreshDiscovery()
}

class StopDiscoveryUseCase(
    private val discoveryRepository: DiscoveryRepository
) {
    suspend operator fun invoke() = discoveryRepository.stopDiscovery()
}

package com.example.domain.usecase

import com.example.core.network.nsd.NsdRegistrationState
import com.example.domain.repository.NsdRegistrationRepository
import kotlinx.coroutines.flow.StateFlow

class ObserveNsdRegistrationStateUseCase(
    private val nsdRegistrationRepository: NsdRegistrationRepository
) {
    operator fun invoke(): StateFlow<NsdRegistrationState> =
        nsdRegistrationRepository.registrationState

    fun isReceiveModeEnabled(): StateFlow<Boolean> =
        nsdRegistrationRepository.isReceiveModeEnabled
}

class StartReceivingAdvertisementUseCase(
    private val nsdRegistrationRepository: NsdRegistrationRepository
) {
    suspend operator fun invoke() = nsdRegistrationRepository.startAdvertising()
}

class StopReceivingAdvertisementUseCase(
    private val nsdRegistrationRepository: NsdRegistrationRepository
) {
    suspend operator fun invoke() = nsdRegistrationRepository.stopAdvertising()
}

class RetryReceivingAdvertisementUseCase(
    private val nsdRegistrationRepository: NsdRegistrationRepository
) {
    suspend operator fun invoke() = nsdRegistrationRepository.retryAdvertising()
}

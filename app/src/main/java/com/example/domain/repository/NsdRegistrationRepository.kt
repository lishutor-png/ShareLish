package com.example.domain.repository

import com.example.core.network.nsd.NsdRegistrationState
import kotlinx.coroutines.flow.StateFlow

/**
 * Coordinates local ShareLish NSD advertisement with user Receive Mode and reactive Wi-Fi state.
 */
interface NsdRegistrationRepository {
    val registrationState: StateFlow<NsdRegistrationState>
    val isReceiveModeEnabled: StateFlow<Boolean>

    suspend fun startAdvertising()
    suspend fun stopAdvertising()
    suspend fun retryAdvertising()
    suspend fun shutdown()
}

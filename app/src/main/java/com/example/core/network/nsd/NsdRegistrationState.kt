package com.example.core.network.nsd

enum class NetworkUnavailableReason {
    DISCONNECTED,
    NON_WIFI
}

enum class NsdFailureReason {
    ALREADY_ACTIVE,
    INTERNAL_ERROR,
    MAX_LIMIT_REACHED,
    PORT_ALLOCATION_FAILED,
    SECURITY_ERROR,
    INVALID_CONFIGURATION,
    UNKNOWN
}

/**
 * Explicit real-world lifecycle states for ShareLish NSD advertisement.
 */
sealed interface NsdRegistrationState {
    data object Inactive : NsdRegistrationState

    data class Preparing(
        val requestedServiceName: String,
        val port: Int? = null
    ) : NsdRegistrationState

    data class Registered(
        val registeredServiceName: String,
        val requestedServiceName: String,
        val serviceType: String,
        val port: Int,
        val protocolVersion: String,
        val anonymousDeviceId: String,
        val wasNameRenamed: Boolean
    ) : NsdRegistrationState

    data class NetworkUnavailable(
        val reason: NetworkUnavailableReason,
        val pendingRestart: Boolean
    ) : NsdRegistrationState

    data class Failed(
        val errorCode: Int,
        val reason: NsdFailureReason,
        val detailMessage: String
    ) : NsdRegistrationState
}

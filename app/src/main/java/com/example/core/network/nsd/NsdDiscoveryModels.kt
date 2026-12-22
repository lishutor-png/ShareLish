package com.example.core.network.nsd

enum class NsdDiscoveryFailureReason {
    ALREADY_ACTIVE,
    INTERNAL_ERROR,
    MAX_LIMIT_REACHED,
    SECURITY_ERROR,
    INVALID_CONFIGURATION,
    UNKNOWN
}

/**
 * Explicit lifecycle states for Stage 2B NSD discovery.
 */
sealed interface NsdDiscoveryState {
    data object Inactive : NsdDiscoveryState

    data class Discovering(
        val activeResolveCount: Int = 0
    ) : NsdDiscoveryState

    data class NetworkUnavailable(
        val reason: NetworkUnavailableReason,
        val pendingRestart: Boolean
    ) : NsdDiscoveryState

    data class Failed(
        val errorCode: Int,
        val reason: NsdDiscoveryFailureReason,
        val detailMessage: String
    ) : NsdDiscoveryState
}

/**
 * Raw unvalidated DNS-SD service metadata returned before/during resolution.
 */
data class RawDiscoveredService(
    val serviceName: String,
    val serviceType: String
)

/**
 * Resolved DNS-SD endpoint returned by the platform resolver.
 * Host address and port are kept strictly inside internal/domain layers for Stage 3 TCP;
 * UI layers must never display raw IP addresses or ports directly.
 */
data class ResolvedNsdService(
    val serviceName: String,
    val serviceType: String,
    val hostAddress: String,
    val port: Int,
    val attributes: Map<String, String>
)

/**
 * Validated, deduplicated ShareLish peer detected on the local Wi-Fi network.
 */
data class DiscoveredDevice(
    val deviceId: String,
    val displayName: String,
    val serviceName: String,
    val hostAddress: String,
    val port: Int,
    val protocolVersion: String,
    val isOnline: Boolean = true,
    val isReadyToReceive: Boolean = true,
    val lastSeenMillis: Long = System.currentTimeMillis()
)

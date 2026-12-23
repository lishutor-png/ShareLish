package com.example.core.network

/**
 * High-level local connectivity state exposed to domain and UI layers.
 * Deliberately avoids exposing sensitive identifiers such as SSID or IP address.
 */
enum class ConnectivityStatus {
    CONNECTED_WIFI,
    CONNECTED_OTHER,
    DISCONNECTED
}

data class NetworkStatus(
    val connectivityStatus: ConnectivityStatus,
    val isWifiConnected: Boolean,
    val isLocalNetworkAvailable: Boolean,
    val isValidated: Boolean = false,
    val interfaceKind: String = "unknown"
) {
    val isReadyForLocalSharing: Boolean
        get() = isWifiConnected && isLocalNetworkAvailable

    companion object {
        val Disconnected = NetworkStatus(
            connectivityStatus = ConnectivityStatus.DISCONNECTED,
            isWifiConnected = false,
            isLocalNetworkAvailable = false,
            isValidated = false,
            interfaceKind = "none"
        )
    }
}

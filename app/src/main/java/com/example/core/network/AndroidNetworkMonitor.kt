package com.example.core.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * Reactive ConnectivityManager-backed network monitor.
 * Checks Wi-Fi transport and local network availability without reading SSID or IP addresses
 * and without requiring location permissions.
 */
class AndroidNetworkMonitor(
    context: Context
) : NetworkMonitor {

    private val connectivityManager =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    override fun getCurrentNetworkStatus(): NetworkStatus {
        return evaluateCurrentStatus()
    }

    override fun observeNetworkStatus(): Flow<NetworkStatus> = callbackFlow {
        val emitCurrent = {
            trySend(evaluateCurrentStatus())
        }

        // Emit immediate snapshot so UI never waits for a transition event.
        emitCurrent()

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                emitCurrent()
            }

            override fun onLost(network: Network) {
                emitCurrent()
            }

            override fun onUnavailable() {
                trySend(NetworkStatus.Disconnected)
            }

            override fun onCapabilitiesChanged(
                network: Network,
                networkCapabilities: NetworkCapabilities
            ) {
                emitCurrent()
            }
        }

        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
            .build()

        runCatching {
            connectivityManager.registerNetworkCallback(request, callback)
        }.onFailure {
            trySend(NetworkStatus.Disconnected)
        }

        awaitClose {
            runCatching {
                connectivityManager.unregisterNetworkCallback(callback)
            }
        }
    }.distinctUntilChanged()

    @Suppress("DEPRECATION")
    private fun evaluateCurrentStatus(): NetworkStatus {
        val networks = runCatching { connectivityManager.allNetworks }.getOrDefault(emptyArray())
        val activeNetwork = runCatching { connectivityManager.activeNetwork }.getOrNull()
        val candidateNetworks = buildList {
            if (activeNetwork != null) add(activeNetwork)
            networks.forEach { if (it != activeNetwork) add(it) }
        }

        if (candidateNetworks.isEmpty()) {
            return NetworkStatus.Disconnected
        }

        var hasWifi = false
        var hasOtherTransport = false
        var hasValidated = false
        val interfaceKinds = LinkedHashSet<String>()

        for (network in candidateNetworks) {
            val capabilities = runCatching {
                connectivityManager.getNetworkCapabilities(network)
            }.getOrNull() ?: continue

            val validated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            if (validated) hasValidated = true

            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                hasWifi = true
                interfaceKinds.add("wifi")
            }
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI_AWARE)) {
                hasWifi = true
                interfaceKinds.add("wifi_aware")
            }
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
                // Local LAN ethernet can also carry local traffic.
                hasWifi = true
                interfaceKinds.add("ethernet")
            }
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                hasOtherTransport = true
                interfaceKinds.add("cellular")
            }
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH)) {
                hasOtherTransport = true
                interfaceKinds.add("bluetooth")
            }
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                hasOtherTransport = true
                interfaceKinds.add("vpn")
            }
        }

        val hasLocalHotspot = if (!hasWifi) {
            runCatching { detectActiveLocalHotspotInterface() }.getOrDefault(false)
        } else {
            false
        }
        if (hasLocalHotspot) {
            interfaceKinds.add("hotspot_lan")
        }
        val safeInterfaceKind = if (interfaceKinds.isEmpty()) "none" else interfaceKinds.joinToString("+")

        return when {
            hasWifi || hasLocalHotspot -> NetworkStatus(
                connectivityStatus = ConnectivityStatus.CONNECTED_WIFI,
                isWifiConnected = true,
                isLocalNetworkAvailable = true,
                isValidated = hasValidated,
                interfaceKind = safeInterfaceKind
            )

            hasOtherTransport -> NetworkStatus(
                connectivityStatus = ConnectivityStatus.CONNECTED_OTHER,
                isWifiConnected = false,
                isLocalNetworkAvailable = false,
                isValidated = hasValidated,
                interfaceKind = safeInterfaceKind
            )

            else -> NetworkStatus.Disconnected
        }
    }

    private fun detectActiveLocalHotspotInterface(): Boolean {
        val interfaces = java.net.NetworkInterface.getNetworkInterfaces() ?: return false
        while (interfaces.hasMoreElements()) {
            val nif = interfaces.nextElement()
            val isUp = runCatching { nif.isUp }.getOrDefault(false)
            val isLoopback = runCatching { nif.isLoopback }.getOrDefault(true)
            val isVirtual = runCatching { nif.isVirtual }.getOrDefault(true)
            val hasSiteLocalIpv4 = if (isUp && !isLoopback && !isVirtual) {
                nif.inetAddresses.toList().any { addr ->
                    addr is java.net.Inet4Address && addr.isSiteLocalAddress && !addr.isLoopbackAddress
                }
            } else {
                false
            }
            if (isHotspotOrLocalLanInterface(nif.name, isUp, isLoopback, isVirtual, hasSiteLocalIpv4)) {
                return true
            }
        }
        return false
    }

    companion object {
        private val LOCAL_INTERFACE_PREFIXES = listOf(
            "ap",
            "swlan",
            "softap",
            "wlan",
            "p2p",
            "rndis",
            "eth",
            "br"
        )

        /**
         * Pure testable matcher for local hotspot/LAN interfaces.
         * Explicitly ignores cellular (`rmnet`, `ccmni`, `pdp`) and VPN (`tun`, `ppp`) interfaces.
         * Never stores, returns, or logs any IP address.
         */
        fun isHotspotOrLocalLanInterface(
            interfaceName: String?,
            isUp: Boolean,
            isLoopback: Boolean,
            isVirtual: Boolean,
            hasSiteLocalIpv4: Boolean
        ): Boolean {
            if (!isUp || isLoopback || isVirtual || !hasSiteLocalIpv4) return false
            val lower = interfaceName?.lowercase().orEmpty().trim()
            if (lower.isEmpty()) return false
            return LOCAL_INTERFACE_PREFIXES.any { prefix -> lower.startsWith(prefix) }
        }
    }
}

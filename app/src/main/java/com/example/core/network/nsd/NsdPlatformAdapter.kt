package com.example.core.network.nsd

import java.net.ServerSocket

/**
 * Allocates an ephemeral local port dynamically without keeping a transfer socket open.
 * Stage 2A only reserves a valid dynamic port number for DNS-SD advertisement.
 */
interface LocalPortAllocator {
    fun allocateEphemeralPort(): Result<Int>
}

class SystemLocalPortAllocator : LocalPortAllocator {
    override fun allocateEphemeralPort(): Result<Int> = runCatching {
        ServerSocket(0).use { socket ->
            val port = socket.localPort
            check(port in 1..65535) { "Allocated port out of range: $port" }
            port
        }
    }
}

/**
 * Callback contract mirroring Android NsdManager.RegistrationListener for testability.
 */
interface NsdRegistrationCallback {
    fun onServiceRegistered(actualServiceName: String)
    fun onRegistrationFailed(errorCode: Int)
    fun onServiceUnregistered()
    fun onUnregistrationFailed(errorCode: Int)
}

/**
 * Opaque handle representing a single registration attempt so unregister stays exact and leak-free.
 */
interface NsdRegistrationHandle

/**
 * Platform abstraction over Android NsdManager and WifiManager.MulticastLock.
 */
interface NsdPlatformAdapter {
    fun registerService(
        config: NsdServiceConfiguration,
        callback: NsdRegistrationCallback
    ): Result<NsdRegistrationHandle>

    fun unregisterService(handle: NsdRegistrationHandle): Result<Unit>

    fun acquireMulticastLock()
    fun releaseMulticastLock()
}

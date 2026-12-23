package com.example.core.network.nsd

/**
 * Callback interface mirroring Android NsdManager.DiscoveryListener for testability.
 */
interface NsdDiscoveryCallback {
    fun onDiscoveryStarted(serviceType: String)
    fun onServiceFound(service: RawDiscoveredService)
    fun onServiceLost(service: RawDiscoveredService)
    fun onDiscoveryStopped(serviceType: String)
    fun onStartDiscoveryFailed(errorCode: Int)
    fun onStopDiscoveryFailed(errorCode: Int)
}

/**
 * Callback interface for platform resolution results.
 */
interface NsdResolveCallback {
    fun onServiceResolved(resolved: ResolvedNsdService)
    fun onResolveFailed(serviceName: String, errorCode: Int)
}

interface NsdDiscoveryHandle

/**
 * Platform abstraction over Android NsdManager discovery + service resolution + MulticastLock.
 */
interface NsdDiscoveryAdapter {
    fun startDiscovery(
        serviceType: String,
        callback: NsdDiscoveryCallback
    ): Result<NsdDiscoveryHandle>

    fun stopDiscovery(handle: NsdDiscoveryHandle): Result<Unit>

    fun resolveService(
        service: RawDiscoveredService,
        callback: NsdResolveCallback
    ): Result<Unit>

    fun cancelPendingResolutions()

    fun cancelResolution(serviceName: String) {}

    fun acquireMulticastLock()
    fun releaseMulticastLock()
}

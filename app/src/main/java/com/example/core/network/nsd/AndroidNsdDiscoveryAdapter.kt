package com.example.core.network.nsd

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import androidx.annotation.RequiresApi
import java.net.Inet4Address
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Production Android NsdManager implementation for local ShareLish device discovery.
 *
 * Uses:
 * - NsdManager.discoverServices for mDNS/DNS-SD discovery
 * - NsdManager.registerServiceInfoCallback on API 34+ (avoids FAILURE_ALREADY_ACTIVE & deprecated resolveService)
 * - NsdManager.resolveService on API 26-33 (serialized by NsdDiscoveryManager)
 * - WifiManager.MulticastLock safely acquired/released around active discovery sessions
 */
class AndroidNsdDiscoveryAdapter(
    context: Context
) : NsdDiscoveryAdapter {

    private val appContext = context.applicationContext
    private val nsdManager: NsdManager? by lazy {
        appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
    }
    private val wifiManager: WifiManager? by lazy {
        appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    }
    private val multicastLockGuard = Any()
    private var multicastLock: WifiManager.MulticastLock? = null
    private val directExecutor = Executor { command -> command.run() }

    private val activeInfoCallbacks = ConcurrentHashMap<String, NsdManager.ServiceInfoCallback>()

    private class AndroidDiscoveryHandle(
        val listener: NsdManager.DiscoveryListener
    ) : NsdDiscoveryHandle

    override fun startDiscovery(
        serviceType: String,
        callback: NsdDiscoveryCallback
    ): Result<NsdDiscoveryHandle> = runCatching {
        val manager = nsdManager ?: error("NsdManager service unavailable on this device")

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                callback.onDiscoveryStarted(regType)
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                callback.onServiceFound(
                    RawDiscoveredService(
                        serviceName = serviceInfo.serviceName.orEmpty(),
                        serviceType = serviceInfo.serviceType.orEmpty()
                    )
                )
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                val lostName = serviceInfo.serviceName.orEmpty()
                unregisterServiceInfoCallbackFor(lostName)
                callback.onServiceLost(
                    RawDiscoveredService(
                        serviceName = lostName,
                        serviceType = serviceInfo.serviceType.orEmpty()
                    )
                )
            }

            override fun onDiscoveryStopped(serviceType: String) {
                callback.onDiscoveryStopped(serviceType)
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                callback.onStartDiscoveryFailed(errorCode)
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                callback.onStopDiscoveryFailed(errorCode)
            }
        }

        manager.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
        AndroidDiscoveryHandle(listener)
    }

    override fun stopDiscovery(handle: NsdDiscoveryHandle): Result<Unit> = runCatching {
        cancelPendingResolutions()
        val manager = nsdManager ?: return@runCatching
        val androidHandle = handle as? AndroidDiscoveryHandle ?: return@runCatching
        manager.stopServiceDiscovery(androidHandle.listener)
    }

    override fun resolveService(
        service: RawDiscoveredService,
        callback: NsdResolveCallback
    ): Result<Unit> = runCatching {
        val manager = nsdManager ?: error("NsdManager service unavailable on this device")
        val queryInfo = NsdServiceInfo().apply {
            serviceName = service.serviceName
            serviceType = NsdServiceValidator.normalizeServiceType(service.serviceType)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            resolveWithServiceInfoCallback(manager, queryInfo, service.serviceName, callback)
        } else {
            resolveLegacy(manager, queryInfo, service.serviceName, callback)
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun resolveWithServiceInfoCallback(
        manager: NsdManager,
        queryInfo: NsdServiceInfo,
        serviceKey: String,
        callback: NsdResolveCallback
    ) {
        unregisterServiceInfoCallbackFor(serviceKey)

        val hasEmittedValidUpdate = AtomicBoolean(false)
        val infoCallback = object : NsdManager.ServiceInfoCallback {
            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                activeInfoCallbacks.remove(serviceKey, this)
                callback.onResolveFailed(serviceKey, errorCode)
            }

            override fun onServiceUpdated(serviceInfo: NsdServiceInfo) {
                val host = extractHostAddress(serviceInfo)
                val port = serviceInfo.port
                // API 34+ may deliver an interim update before A/AAAA or SRV records arrive.
                if (host.isBlank() || port !in 1..65535) {
                    return
                }
                hasEmittedValidUpdate.set(true)
                callback.onServiceResolved(
                    ResolvedNsdService(
                        serviceName = serviceInfo.serviceName.orEmpty().ifBlank { serviceKey },
                        serviceType = serviceInfo.serviceType.orEmpty(),
                        hostAddress = host,
                        port = port,
                        attributes = extractTxtAttributes(serviceInfo)
                    )
                )
            }

            override fun onServiceLost() {
                activeInfoCallbacks.remove(serviceKey, this)
                if (!hasEmittedValidUpdate.get()) {
                    // Release serialized resolve queue so other peers can still be resolved.
                    callback.onResolveFailed(serviceKey, NsdManager.FAILURE_INTERNAL_ERROR)
                }
            }

            override fun onServiceInfoCallbackUnregistered() {
                activeInfoCallbacks.remove(serviceKey, this)
            }
        }

        activeInfoCallbacks[serviceKey] = infoCallback
        manager.registerServiceInfoCallback(queryInfo, directExecutor, infoCallback)
    }

    @Suppress("DEPRECATION")
    private fun resolveLegacy(
        manager: NsdManager,
        queryInfo: NsdServiceInfo,
        serviceKey: String,
        callback: NsdResolveCallback
    ) {
        val listener = object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                callback.onResolveFailed(serviceInfo.serviceName.orEmpty().ifBlank { serviceKey }, errorCode)
            }

            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                val host = serviceInfo.host?.hostAddress.orEmpty()
                callback.onServiceResolved(
                    ResolvedNsdService(
                        serviceName = serviceInfo.serviceName.orEmpty().ifBlank { serviceKey },
                        serviceType = serviceInfo.serviceType.orEmpty(),
                        hostAddress = host,
                        port = serviceInfo.port,
                        attributes = extractTxtAttributes(serviceInfo)
                    )
                )
            }
        }
        manager.resolveService(queryInfo, listener)
    }

    override fun cancelPendingResolutions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val manager = nsdManager ?: return
            val callbacks = activeInfoCallbacks.values.toList()
            activeInfoCallbacks.clear()
            callbacks.forEach { cb ->
                runCatching { manager.unregisterServiceInfoCallback(cb) }
            }
        } else {
            activeInfoCallbacks.clear()
        }
    }

    private fun unregisterServiceInfoCallbackFor(serviceKey: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val removed = activeInfoCallbacks.remove(serviceKey) ?: return
            val manager = nsdManager ?: return
            runCatching { manager.unregisterServiceInfoCallback(removed) }
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun extractHostAddress(serviceInfo: NsdServiceInfo): String {
        val addresses = serviceInfo.hostAddresses
        return selectPreferredHostAddress(addresses)
    }

    private fun selectPreferredHostAddress(addresses: List<InetAddress>): String {
        if (addresses.isEmpty()) return ""
        val nonLoopback = addresses.filterNot { it.isLoopbackAddress || it.isAnyLocalAddress }
        val preferred = nonLoopback.firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
            ?: nonLoopback.firstOrNull { it is Inet4Address && !it.isLinkLocalAddress }
            ?: nonLoopback.firstOrNull { it is Inet4Address }
            ?: nonLoopback.firstOrNull { !it.isLinkLocalAddress }
            ?: nonLoopback.firstOrNull()
        return preferred?.hostAddress.orEmpty()
    }

    private fun extractTxtAttributes(serviceInfo: NsdServiceInfo): Map<String, String> {
        val rawMap = serviceInfo.attributes ?: return emptyMap()
        val parsed = LinkedHashMap<String, String>(rawMap.size)
        for ((key, valueBytes) in rawMap) {
            if (key.isNullOrBlank() || valueBytes == null) continue
            parsed[key] = String(valueBytes, StandardCharsets.UTF_8)
        }
        return parsed
    }

    override fun acquireMulticastLock() {
        synchronized(multicastLockGuard) {
            runCatching {
                val lock = multicastLock ?: wifiManager
                    ?.createMulticastLock(MULTICAST_LOCK_TAG)
                    ?.apply { setReferenceCounted(false) }
                    ?.also { multicastLock = it }
                if (lock != null && !lock.isHeld) {
                    lock.acquire()
                }
            }
        }
    }

    override fun releaseMulticastLock() {
        synchronized(multicastLockGuard) {
            runCatching {
                val lock = multicastLock
                if (lock != null && lock.isHeld) {
                    lock.release()
                }
            }
        }
    }

    companion object {
        private const val MULTICAST_LOCK_TAG = "ShareLish:NsdDiscovery"
    }
}

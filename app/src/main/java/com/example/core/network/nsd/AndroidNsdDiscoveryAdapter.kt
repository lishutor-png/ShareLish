package com.example.core.network.nsd

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import androidx.annotation.RequiresApi
import com.example.core.diagnostics.DiagnosticCategory
import com.example.core.diagnostics.DiagnosticLevel
import com.example.core.diagnostics.ShareLishDiagnostics
import java.net.Inet4Address
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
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
    // Run ServiceInfoCallback off Android's NSD binder thread to avoid OEM reentrancy/deadlocks.
    private val callbackExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ShareLish-NsdDiscovery").apply { isDaemon = true }
    }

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
        val hasLoggedEmptyInterim = AtomicBoolean(false)
        val infoCallback = object : NsdManager.ServiceInfoCallback {
            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                activeInfoCallbacks.remove(serviceKey, this)
                callback.onResolveFailed(serviceKey, errorCode)
            }

            override fun onServiceUpdated(serviceInfo: NsdServiceInfo) {
                val selected = selectPreferredAddress(serviceInfo.hostAddresses)
                val host = selected?.hostAddress.orEmpty()
                val port = serviceInfo.port
                // API 34+ may deliver an interim update before A/AAAA or SRV records arrive.
                if (host.isBlank() || port !in 1..65535) {
                    if (hasLoggedEmptyInterim.compareAndSet(false, true)) {
                        ShareLishDiagnostics.record(
                            DiagnosticCategory.DISCOVERY,
                            DiagnosticLevel.INFO,
                            "RESOLVE_INTERIM_EMPTY",
                            "Pembaruan NSD sementara belum memuat alamat/port lengkap."
                        )
                    }
                    return
                }
                if (!hasEmittedValidUpdate.compareAndSet(false, true)) {
                    return
                }
                ShareLishDiagnostics.record(
                    DiagnosticCategory.DISCOVERY,
                    DiagnosticLevel.INFO,
                    "RESOLVE_HOST_SELECTED",
                    "Alamat kandidat peer dipilih (jenis=${classifyHostKind(selected)})."
                )
                // Unregister once valid host+port are delivered so callbacks never accumulate
                // toward FAILURE_MAX_LIMIT or re-fire stale records on Android 14/15 OEMs.
                if (activeInfoCallbacks.remove(serviceKey, this)) {
                    runCatching { manager.unregisterServiceInfoCallback(this) }
                }
                callback.onServiceResolved(
                    buildResolvedService(
                        serviceInfo = serviceInfo,
                        serviceKey = serviceKey,
                        fallbackServiceType = queryInfo.serviceType.orEmpty(),
                        host = host,
                        port = port,
                        path = "callback"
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
        runCatching {
            manager.registerServiceInfoCallback(queryInfo, callbackExecutor, infoCallback)
        }.onFailure { throwable ->
            activeInfoCallbacks.remove(serviceKey, infoCallback)
            throw throwable
        }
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
                val rawHost = serviceInfo.host
                val selected = if (rawHost != null) selectPreferredAddress(listOf(rawHost)) else null
                val host = selected?.hostAddress.orEmpty()
                ShareLishDiagnostics.record(
                    DiagnosticCategory.DISCOVERY,
                    DiagnosticLevel.INFO,
                    "RESOLVE_HOST_SELECTED",
                    "Alamat kandidat peer dipilih (legacy, jenis=${classifyHostKind(selected)})."
                )
                callback.onServiceResolved(
                    buildResolvedService(
                        serviceInfo = serviceInfo,
                        serviceKey = serviceKey,
                        fallbackServiceType = queryInfo.serviceType.orEmpty(),
                        host = host,
                        port = serviceInfo.port,
                        path = "legacy"
                    )
                )
            }
        }
        manager.resolveService(queryInfo, listener)
    }

    private fun buildResolvedService(
        serviceInfo: NsdServiceInfo,
        serviceKey: String,
        fallbackServiceType: String,
        host: String,
        port: Int,
        path: String
    ): ResolvedNsdService {
        val rawResolvedType = serviceInfo.serviceType.orEmpty().trim()
        val usedFallback = rawResolvedType.isEmpty()
        val effectiveRawType = if (usedFallback) fallbackServiceType else rawResolvedType
        val normalizedType = NsdServiceValidator.normalizeServiceType(effectiveRawType)
        ShareLishDiagnostics.record(
            DiagnosticCategory.DISCOVERY,
            DiagnosticLevel.INFO,
            "RESOLVE_TYPE_NORMALIZED",
            "Format serviceType dinormalisasi (path=$path raw=${NsdServiceValidator.sanitizeDiagnosticServiceType(rawResolvedType)} normalized=${NsdServiceValidator.sanitizeDiagnosticServiceType(normalizedType)} fallback=$usedFallback api=${ShareLishDiagnostics.safeApiLevel()})."
        )
        return ResolvedNsdService(
            serviceName = serviceInfo.serviceName.orEmpty().ifBlank { serviceKey },
            serviceType = effectiveRawType,
            hostAddress = host,
            port = port,
            attributes = extractTxtAttributes(serviceInfo)
        )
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

    override fun cancelResolution(serviceName: String) {
        unregisterServiceInfoCallbackFor(serviceName)
    }

    private fun unregisterServiceInfoCallbackFor(serviceKey: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val removed = activeInfoCallbacks.remove(serviceKey) ?: return
            val manager = nsdManager ?: return
            runCatching { manager.unregisterServiceInfoCallback(removed) }
        }
    }

    private fun selectPreferredAddress(addresses: List<InetAddress>): InetAddress? {
        if (addresses.isEmpty()) return null
        val nonLoopback = addresses.filterNot {
            it.isLoopbackAddress || it.isAnyLocalAddress || it.isMulticastAddress
        }
        return nonLoopback.firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
            ?: nonLoopback.firstOrNull { it is Inet4Address && !it.isLinkLocalAddress }
            ?: nonLoopback.firstOrNull { it is Inet4Address }
            ?: nonLoopback.firstOrNull { !it.isLinkLocalAddress }
            ?: nonLoopback.firstOrNull()
    }

    private fun classifyHostKind(address: InetAddress?): String = when {
        address == null -> "empty"
        address is Inet4Address && address.isSiteLocalAddress -> "ipv4_local"
        address is Inet4Address -> "ipv4_other"
        address.isLinkLocalAddress -> "ipv6_link_local"
        else -> "ipv6"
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

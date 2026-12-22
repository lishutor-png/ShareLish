package com.example.core.network.nsd

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import com.example.core.diagnostics.DiagnosticCategory
import com.example.core.diagnostics.DiagnosticLevel
import com.example.core.diagnostics.ShareLishDiagnostics

/**
 * Production Android implementation wrapping NsdManager and WifiManager.MulticastLock.
 * Uses NSD_SERVICE over DNS-SD (mDNS) without requiring broad location permissions.
 */
class AndroidNsdPlatformAdapter(
    context: Context
) : NsdPlatformAdapter {

    private val appContext = context.applicationContext
    private val nsdManager: NsdManager? by lazy {
        appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
    }
    private val wifiManager: WifiManager? by lazy {
        appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    }
    private val multicastLockGuard = Any()
    private var multicastLock: WifiManager.MulticastLock? = null

    private class AndroidHandle(
        val listener: NsdManager.RegistrationListener
    ) : NsdRegistrationHandle

    override fun registerService(
        config: NsdServiceConfiguration,
        callback: NsdRegistrationCallback
    ): Result<NsdRegistrationHandle> = runCatching {
        val manager = nsdManager ?: error("NsdManager service unavailable on this device")

        val serviceInfo = NsdServiceInfo().apply {
            serviceName = config.serviceName
            serviceType = config.serviceType
            port = config.port
            config.txtAttributes.forEach { (key, value) ->
                setAttribute(key, value)
            }
        }

        ShareLishDiagnostics.record(
            DiagnosticCategory.DISCOVERY,
            DiagnosticLevel.INFO,
            "SERVICE_ADVERTISE_START",
            "Mengiklankan layanan NSD lokal (${config.serviceType}, attr=${config.txtAttributes.size})."
        )

        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                val actualName = serviceInfo.serviceName?.takeIf { it.isNotBlank() }
                    ?: config.serviceName
                callback.onServiceRegistered(actualName)
            }

            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                callback.onRegistrationFailed(errorCode)
            }

            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {
                ShareLishDiagnostics.record(
                    DiagnosticCategory.DISCOVERY,
                    DiagnosticLevel.INFO,
                    "SERVICE_UNREGISTERED",
                    "Iklan layanan NSD lokal dihentikan."
                )
                callback.onServiceUnregistered()
            }

            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                callback.onUnregistrationFailed(errorCode)
            }
        }

        manager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
        AndroidHandle(listener)
    }

    override fun unregisterService(handle: NsdRegistrationHandle): Result<Unit> = runCatching {
        val manager = nsdManager ?: return@runCatching
        val androidHandle = handle as? AndroidHandle ?: return@runCatching
        manager.unregisterService(androidHandle.listener)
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
        private const val MULTICAST_LOCK_TAG = "ShareLish:NsdAdvertisement"
    }
}

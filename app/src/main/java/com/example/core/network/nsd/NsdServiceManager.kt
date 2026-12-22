package com.example.core.network.nsd

import android.net.nsd.NsdManager
import com.example.core.diagnostics.DiagnosticCategory
import com.example.core.diagnostics.DiagnosticLevel
import com.example.core.diagnostics.ShareLishDiagnostics
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Thread-safe manager controlling Android NSD service registration lifecycle.
 *
 * Guarantees:
 * - Prevents duplicate concurrent registrations.
 * - Drops late/stale callbacks using a monotonic session generation token so disabling
 *   Receive Mode can never be accidentally resurrected by an overdue callback.
 * - Handles mDNS service name conflicts by exposing the actual registered name.
 * - Always releases multicast lock and registration handles safely on error/stop/cleanup.
 */
class NsdServiceManager(
    private val platformAdapter: NsdPlatformAdapter,
    private val portAllocator: LocalPortAllocator = SystemLocalPortAllocator()
) {
    private val mutex = Mutex()
    private val _state = MutableStateFlow<NsdRegistrationState>(NsdRegistrationState.Inactive)
    val state: StateFlow<NsdRegistrationState> = _state.asStateFlow()

    private var activeGeneration: Long = 0L
    private var activeHandle: NsdRegistrationHandle? = null
    private var activeConfig: NsdServiceConfiguration? = null
    private var isSessionDesired: Boolean = false

    suspend fun startRegistration(
        rawDeviceName: String,
        anonymousDeviceId: String,
        protocolVersion: String = NsdServiceConfiguration.PROTOCOL_VERSION,
        explicitPort: Int? = null
    ) = mutex.withLock {
        val currentState = _state.value
        val sanitizedRequestedName = NsdServiceNameSanitizer.sanitize(rawDeviceName)

        // Prevent duplicate registration when already preparing or registered with same name & port.
        if (isSessionDesired && activeHandle != null) {
            val sameActiveName = activeConfig?.serviceName == sanitizedRequestedName
            val samePort = explicitPort == null || activeConfig?.port == explicitPort
            if (sameActiveName && samePort &&
                (currentState is NsdRegistrationState.Preparing ||
                    currentState is NsdRegistrationState.Registered)
            ) {
                return@withLock
            }
            // Different name or changed server port: cleanly tear down previous registration first.
            unregisterInternalLocked()
        }

        val allocatedPort = if (explicitPort != null) {
            if (explicitPort !in 1..65535) {
                isSessionDesired = false
                activeHandle = null
                activeConfig = null
                platformAdapter.releaseMulticastLock()
                _state.value = NsdRegistrationState.Failed(
                    errorCode = ERROR_PORT_ALLOCATION,
                    reason = NsdFailureReason.PORT_ALLOCATION_FAILED,
                    detailMessage = "Port TCP server tidak valid: $explicitPort."
                )
                return@withLock
            }
            explicitPort
        } else {
            val portResult = portAllocator.allocateEphemeralPort()
            portResult.getOrElse { error ->
                isSessionDesired = false
                activeHandle = null
                activeConfig = null
                platformAdapter.releaseMulticastLock()
                _state.value = NsdRegistrationState.Failed(
                    errorCode = ERROR_PORT_ALLOCATION,
                    reason = NsdFailureReason.PORT_ALLOCATION_FAILED,
                    detailMessage = error.message ?: "Gagal mengalokasikan port lokal."
                )
                return@withLock
            }
        }

        val config = NsdServiceConfiguration.create(
            rawDeviceName = rawDeviceName,
            anonymousDeviceId = anonymousDeviceId,
            port = allocatedPort,
            protocolVersion = protocolVersion
        )

        val generation = ++activeGeneration
        isSessionDesired = true
        activeConfig = config
        _state.value = NsdRegistrationState.Preparing(
            requestedServiceName = config.serviceName,
            port = config.port
        )

        platformAdapter.acquireMulticastLock()

        val callback = object : NsdRegistrationCallback {
            override fun onServiceRegistered(actualServiceName: String) {
                handleServiceRegistered(generation, config, actualServiceName)
            }

            override fun onRegistrationFailed(errorCode: Int) {
                handleRegistrationFailed(generation, errorCode)
            }

            override fun onServiceUnregistered() {
                handleServiceUnregistered(generation)
            }

            override fun onUnregistrationFailed(errorCode: Int) {
                handleUnregistrationFailed(generation)
            }
        }

        val registerResult = platformAdapter.registerService(config, callback)
        registerResult.onSuccess { handle ->
            // Guard against synchronous callback or immediate stop inside registerService.
            if (generation == activeGeneration && isSessionDesired) {
                activeHandle = handle
            } else if (generation != activeGeneration) {
                platformAdapter.unregisterService(handle)
                platformAdapter.releaseMulticastLock()
            }
        }.onFailure { throwable ->
            if (generation == activeGeneration) {
                isSessionDesired = false
                activeHandle = null
                activeConfig = null
                platformAdapter.releaseMulticastLock()
                _state.value = NsdRegistrationState.Failed(
                    errorCode = ERROR_EXCEPTION,
                    reason = mapThrowableToReason(throwable),
                    detailMessage = throwable.message ?: "Gagal memulai pendaftaran layanan NSD."
                )
            }
        }
    }

    suspend fun stopRegistration(nextState: NsdRegistrationState = NsdRegistrationState.Inactive) =
        mutex.withLock {
            isSessionDesired = false
            activeGeneration++
            unregisterInternalLocked()
            _state.value = nextState
        }

    suspend fun dispose() = mutex.withLock {
        isSessionDesired = false
        activeGeneration++
        unregisterInternalLocked()
        _state.value = NsdRegistrationState.Inactive
    }

    private fun unregisterInternalLocked() {
        val handleToRelease = activeHandle
        activeHandle = null
        activeConfig = null
        if (handleToRelease != null) {
            platformAdapter.unregisterService(handleToRelease)
        }
        platformAdapter.releaseMulticastLock()
    }

    private fun handleServiceRegistered(
        generation: Long,
        config: NsdServiceConfiguration,
        actualServiceName: String
    ) {
        if (!isGenerationActive(generation)) {
            // Late callback arrived after user stopped Receive Mode or started a newer session.
            return
        }
        val cleanActual = actualServiceName.trim().ifEmpty { config.serviceName }
        ShareLishDiagnostics.record(
            DiagnosticCategory.DISCOVERY,
            DiagnosticLevel.OK,
            "SERVICE_REGISTERED",
            "Layanan penerima lokal terdaftar (renamed=${cleanActual != config.serviceName})."
        )
        _state.value = NsdRegistrationState.Registered(
            registeredServiceName = cleanActual,
            requestedServiceName = config.serviceName,
            serviceType = config.serviceType,
            port = config.port,
            protocolVersion = config.protocolVersion,
            anonymousDeviceId = config.anonymousDeviceId,
            wasNameRenamed = cleanActual != config.serviceName
        )
    }

    private fun handleRegistrationFailed(generation: Long, errorCode: Int) {
        if (!isGenerationActive(generation)) {
            return
        }
        isSessionDesired = false
        activeHandle = null
        activeConfig = null
        platformAdapter.releaseMulticastLock()
        val reason = mapErrorCodeToReason(errorCode)
        ShareLishDiagnostics.record(
            DiagnosticCategory.DISCOVERY,
            DiagnosticLevel.ERROR,
            "REGISTER_FAILED_$errorCode",
            "Pendaftaran layanan NSD gagal ($reason)."
        )
        _state.value = NsdRegistrationState.Failed(
            errorCode = errorCode,
            reason = reason,
            detailMessage = defaultFailureMessage(reason, errorCode)
        )
    }

    private fun handleServiceUnregistered(generation: Long) {
        if (generation != activeGeneration) {
            return
        }
        activeHandle = null
        activeConfig = null
        platformAdapter.releaseMulticastLock()
        if (!isSessionDesired && _state.value !is NsdRegistrationState.NetworkUnavailable) {
            _state.value = NsdRegistrationState.Inactive
        }
    }

    private fun handleUnregistrationFailed(generation: Long) {
        if (generation != activeGeneration) {
            return
        }
        activeHandle = null
        activeConfig = null
        platformAdapter.releaseMulticastLock()
        if (!isSessionDesired && _state.value !is NsdRegistrationState.NetworkUnavailable) {
            _state.value = NsdRegistrationState.Inactive
        }
    }

    private fun isGenerationActive(generation: Long): Boolean {
        return generation == activeGeneration && isSessionDesired
    }

    private fun mapErrorCodeToReason(errorCode: Int): NsdFailureReason {
        return when (errorCode) {
            NsdManager.FAILURE_ALREADY_ACTIVE -> NsdFailureReason.ALREADY_ACTIVE
            NsdManager.FAILURE_INTERNAL_ERROR -> NsdFailureReason.INTERNAL_ERROR
            NsdManager.FAILURE_MAX_LIMIT -> NsdFailureReason.MAX_LIMIT_REACHED
            else -> NsdFailureReason.UNKNOWN
        }
    }

    private fun mapThrowableToReason(throwable: Throwable): NsdFailureReason {
        return when (throwable) {
            is SecurityException -> NsdFailureReason.SECURITY_ERROR
            is IllegalArgumentException -> NsdFailureReason.INVALID_CONFIGURATION
            else -> NsdFailureReason.UNKNOWN
        }
    }

    private fun defaultFailureMessage(reason: NsdFailureReason, errorCode: Int): String {
        return when (reason) {
            NsdFailureReason.ALREADY_ACTIVE -> "Layanan NSD sudah aktif di sistem."
            NsdFailureReason.INTERNAL_ERROR -> "Terjadi kendala internal NSD pada perangkat."
            NsdFailureReason.MAX_LIMIT_REACHED -> "Batas maksimum layanan NSD perangkat tercapai."
            NsdFailureReason.PORT_ALLOCATION_FAILED -> "Gagal mengalokasikan port lokal."
            NsdFailureReason.SECURITY_ERROR -> "Izin jaringan tidak memadai untuk mendaftarkan layanan."
            NsdFailureReason.INVALID_CONFIGURATION -> "Konfigurasi nama atau tipe layanan NSD tidak valid."
            NsdFailureReason.UNKNOWN -> "Registrasi NSD gagal (kode: $errorCode)."
        }
    }

    companion object {
        const val ERROR_PORT_ALLOCATION = -1001
        const val ERROR_EXCEPTION = -1002
    }
}

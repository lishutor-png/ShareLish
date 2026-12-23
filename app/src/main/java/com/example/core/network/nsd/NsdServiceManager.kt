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
    private val portAllocator: LocalPortAllocator = SystemLocalPortAllocator(),
    private val busyRetryDelayMs: Long = DEFAULT_BUSY_RETRY_DELAY_MS,
    private val busyRetryScheduler: ((delayMs: Long, action: () -> Unit) -> Unit)? = null
) {
    private val mutex = Mutex()
    private val stateLock = Any()
    private val _state = MutableStateFlow<NsdRegistrationState>(NsdRegistrationState.Inactive)
    val state: StateFlow<NsdRegistrationState> = _state.asStateFlow()

    private var activeGeneration: Long = 0L
    private var activeHandle: NsdRegistrationHandle? = null
    private var activeConfig: NsdServiceConfiguration? = null
    private var isSessionDesired: Boolean = false
    private var retriedBusy: Boolean = false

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
                ShareLishDiagnostics.record(
                    DiagnosticCategory.DISCOVERY,
                    DiagnosticLevel.ERROR,
                    "REGISTER_FAILED",
                    "Registrasi NSD gagal karena port TCP tidak valid (error_code=$ERROR_PORT_ALLOCATION reason=INVALID_PORT api=${ShareLishDiagnostics.safeApiLevel()})."
                )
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
                ShareLishDiagnostics.record(
                    DiagnosticCategory.DISCOVERY,
                    DiagnosticLevel.ERROR,
                    "REGISTER_FAILED",
                    "Registrasi NSD gagal mengalokasikan port lokal (error_code=$ERROR_PORT_ALLOCATION reason=PORT_ALLOCATION_FAILED exc=${error.javaClass.simpleName} api=${ShareLishDiagnostics.safeApiLevel()})."
                )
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

        val generation = synchronized(stateLock) {
            val nextGen = ++activeGeneration
            isSessionDesired = true
            retriedBusy = false
            activeConfig = config
            _state.value = NsdRegistrationState.Preparing(
                requestedServiceName = config.serviceName,
                port = config.port
            )
            nextGen
        }

        ShareLishDiagnostics.record(
            DiagnosticCategory.DISCOVERY,
            DiagnosticLevel.INFO,
            "REGISTER_STARTED",
            "Memulai registrasi layanan NSD (service_type=${config.serviceType} attr=${config.txtAttributes.size} api=${ShareLishDiagnostics.safeApiLevel()})."
        )
        platformAdapter.acquireMulticastLock()
        invokeRegister(generation, config)
    }

    private fun invokeRegister(generation: Long, config: NsdServiceConfiguration) {
        val callback = object : NsdRegistrationCallback {
            override fun onServiceRegistered(actualServiceName: String) {
                handleServiceRegistered(generation, config, actualServiceName)
            }

            override fun onRegistrationFailed(errorCode: Int) {
                handleRegistrationFailed(generation, config, errorCode)
            }

            override fun onServiceUnregistered() {
                handleServiceUnregistered(generation)
            }

            override fun onUnregistrationFailed(errorCode: Int) {
                handleUnregistrationFailed(generation, errorCode)
            }
        }

        val registerResult = platformAdapter.registerService(config, callback)
        registerResult.onSuccess { handle ->
            // Guard against synchronous callback or immediate stop inside registerService.
            val action = synchronized(stateLock) {
                when {
                    generation == activeGeneration && isSessionDesired -> {
                        activeHandle = handle
                        0
                    }
                    generation != activeGeneration -> 1
                    else -> 2
                }
            }
            if (action == 1) {
                platformAdapter.unregisterService(handle)
                platformAdapter.releaseMulticastLock()
            }
        }.onFailure { throwable ->
            val shouldFail = synchronized(stateLock) {
                if (generation == activeGeneration) {
                    isSessionDesired = false
                    activeHandle = null
                    activeConfig = null
                    true
                } else {
                    false
                }
            }
            if (shouldFail) {
                platformAdapter.releaseMulticastLock()
                val reason = mapThrowableToReason(throwable)
                ShareLishDiagnostics.record(
                    DiagnosticCategory.DISCOVERY,
                    DiagnosticLevel.ERROR,
                    "REGISTER_FAILED",
                    "Gagal memulai registrasi layanan NSD (error_code=$ERROR_EXCEPTION reason=$reason exc=${throwable.javaClass.simpleName} api=${ShareLishDiagnostics.safeApiLevel()})."
                )
                _state.value = NsdRegistrationState.Failed(
                    errorCode = ERROR_EXCEPTION,
                    reason = reason,
                    detailMessage = throwable.message ?: "Gagal memulai pendaftaran layanan NSD."
                )
            }
        }
    }

    suspend fun stopRegistration(nextState: NsdRegistrationState = NsdRegistrationState.Inactive) =
        mutex.withLock {
            val wasActive = synchronized(stateLock) {
                val active = isSessionDesired || activeHandle != null
                isSessionDesired = false
                activeGeneration++
                active
            }
            unregisterInternalLocked()
            _state.value = nextState
            if (wasActive) {
                ShareLishDiagnostics.record(
                    DiagnosticCategory.DISCOVERY,
                    DiagnosticLevel.INFO,
                    "REGISTER_STOPPED",
                    "Registrasi layanan NSD dihentikan (source=requested api=${ShareLishDiagnostics.safeApiLevel()})."
                )
            }
        }

    suspend fun dispose() = mutex.withLock {
        synchronized(stateLock) {
            isSessionDesired = false
            activeGeneration++
        }
        unregisterInternalLocked()
        _state.value = NsdRegistrationState.Inactive
    }

    private fun unregisterInternalLocked() {
        val handleToRelease = synchronized(stateLock) {
            val h = activeHandle
            activeHandle = null
            activeConfig = null
            h
        }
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
        val active = synchronized(stateLock) { isGenerationActiveLocked(generation) }
        if (!active) {
            // Late callback arrived after user stopped Receive Mode or started a newer session.
            return
        }
        val cleanActual = actualServiceName.trim().ifEmpty { config.serviceName }
        ShareLishDiagnostics.record(
            DiagnosticCategory.DISCOVERY,
            DiagnosticLevel.OK,
            "REGISTER_SUCCEEDED",
            "Layanan penerima lokal terdaftar (renamed=${cleanActual != config.serviceName} api=${ShareLishDiagnostics.safeApiLevel()})."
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

    private fun handleRegistrationFailed(
        generation: Long,
        config: NsdServiceConfiguration,
        errorCode: Int
    ) {
        val shouldRetryBusy = synchronized(stateLock) {
            if (!isGenerationActiveLocked(generation)) return
            if (errorCode == NsdManager.FAILURE_ALREADY_ACTIVE &&
                !retriedBusy &&
                busyRetryScheduler != null
            ) {
                retriedBusy = true
                activeHandle = null
                true
            } else {
                false
            }
        }
        if (shouldRetryBusy) {
            ShareLishDiagnostics.record(
                DiagnosticCategory.DISCOVERY,
                DiagnosticLevel.WARN,
                "REGISTER_RETRY_BUSY",
                "Registrasi NSD sibuk (error_code=$errorCode reason=ALREADY_ACTIVE api=${ShareLishDiagnostics.safeApiLevel()}); mencoba ulang."
            )
            busyRetryScheduler?.invoke(busyRetryDelayMs) {
                val stillActive = synchronized(stateLock) {
                    isGenerationActiveLocked(generation) && activeHandle == null
                }
                if (stillActive) {
                    invokeRegister(generation, config)
                }
            }
            return
        }

        val reason = synchronized(stateLock) {
            if (!isGenerationActiveLocked(generation)) return
            isSessionDesired = false
            activeHandle = null
            activeConfig = null
            mapErrorCodeToReason(errorCode)
        }
        platformAdapter.releaseMulticastLock()
        ShareLishDiagnostics.record(
            DiagnosticCategory.DISCOVERY,
            DiagnosticLevel.ERROR,
            "REGISTER_FAILED",
            "Pendaftaran layanan NSD gagal (error_code=$errorCode reason=$reason api=${ShareLishDiagnostics.safeApiLevel()})."
        )
        _state.value = NsdRegistrationState.Failed(
            errorCode = errorCode,
            reason = reason,
            detailMessage = defaultFailureMessage(reason, errorCode)
        )
    }

    private fun handleServiceUnregistered(generation: Long) {
        val shouldRelease = synchronized(stateLock) {
            if (generation != activeGeneration) return
            activeHandle = null
            activeConfig = null
            if (!isSessionDesired && _state.value !is NsdRegistrationState.NetworkUnavailable) {
                _state.value = NsdRegistrationState.Inactive
            }
            true
        }
        if (shouldRelease) {
            platformAdapter.releaseMulticastLock()
        }
    }

    private fun handleUnregistrationFailed(generation: Long, errorCode: Int) {
        val shouldRelease = synchronized(stateLock) {
            if (generation != activeGeneration) return
            activeHandle = null
            activeConfig = null
            if (!isSessionDesired && _state.value !is NsdRegistrationState.NetworkUnavailable) {
                _state.value = NsdRegistrationState.Inactive
            }
            true
        }
        if (shouldRelease) {
            ShareLishDiagnostics.record(
                DiagnosticCategory.DISCOVERY,
                DiagnosticLevel.WARN,
                "REGISTER_STOP_FAILED",
                "Penghentian registrasi NSD gagal (error_code=$errorCode reason=${mapErrorCodeToReason(errorCode)} api=${ShareLishDiagnostics.safeApiLevel()})."
            )
            platformAdapter.releaseMulticastLock()
        }
    }

    private fun isGenerationActiveLocked(generation: Long): Boolean {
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
        const val DEFAULT_BUSY_RETRY_DELAY_MS = 350L
    }
}

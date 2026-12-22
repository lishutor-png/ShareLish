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
 * Thread-safe manager orchestrating local ShareLish NSD discovery and resolution.
 *
 * Guarantees:
 * - Strict service type, protocol version, and anonymous device ID validation.
 * - Uses deviceId (NOT service name) as the unique peer identity to prevent duplicates.
 * - Serialized resolve queue so concurrent serviceFound events don't trigger FAILURE_ALREADY_ACTIVE.
 * - Monotonic generation token so overdue callbacks from stopped/older sessions never mutate state.
 * - Never auto-connects, opens TCP sockets, or sends data.
 */
class NsdDiscoveryManager(
    private val adapter: NsdDiscoveryAdapter,
    private val validator: NsdServiceValidator = NsdServiceValidator(),
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private val mutex = Mutex()

    private val _state = MutableStateFlow<NsdDiscoveryState>(NsdDiscoveryState.Inactive)
    val state: StateFlow<NsdDiscoveryState> = _state.asStateFlow()

    private val _devices = MutableStateFlow<List<DiscoveredDevice>>(emptyList())
    val devices: StateFlow<List<DiscoveredDevice>> = _devices.asStateFlow()

    private var activeGeneration: Long = 0L
    private var activeHandle: NsdDiscoveryHandle? = null
    private var isDesiredActive: Boolean = false
    private var ownDeviceId: String? = null

    // Unique identity map: deviceId -> DiscoveredDevice
    private val devicesById = LinkedHashMap<String, DiscoveredDevice>()

    // Reverse lookup for serviceLost handling: serviceName -> deviceId
    private val serviceNameToDeviceId = HashMap<String, String>()

    // Serialized resolve queue
    private val pendingResolveQueue = ArrayDeque<RawDiscoveredService>()
    private val pendingResolveNames = HashSet<String>()
    private var currentResolvingServiceName: String? = null

    suspend fun startDiscovery(ownDeviceId: String?) = mutex.withLock {
        if (isDesiredActive && activeHandle != null && _state.value is NsdDiscoveryState.Discovering) {
            return@withLock
        }
        startDiscoveryInternalLocked(ownDeviceId)
    }

    suspend fun restartDiscovery(ownDeviceId: String?) = mutex.withLock {
        stopInternalLocked(clearDevices = true)
        startDiscoveryInternalLocked(ownDeviceId)
    }

    suspend fun stopDiscovery(
        nextState: NsdDiscoveryState = NsdDiscoveryState.Inactive,
        clearDevices: Boolean = true
    ) = mutex.withLock {
        isDesiredActive = false
        activeGeneration++
        stopInternalLocked(clearDevices = clearDevices)
        _state.value = nextState
    }

    suspend fun dispose() = mutex.withLock {
        isDesiredActive = false
        activeGeneration++
        stopInternalLocked(clearDevices = true)
        _state.value = NsdDiscoveryState.Inactive
    }

    private fun startDiscoveryInternalLocked(deviceId: String?) {
        val generation = ++activeGeneration
        ownDeviceId = deviceId
        isDesiredActive = true
        devicesById.clear()
        serviceNameToDeviceId.clear()
        pendingResolveQueue.clear()
        pendingResolveNames.clear()
        currentResolvingServiceName = null
        _devices.value = emptyList()
        _state.value = NsdDiscoveryState.Discovering(activeResolveCount = 0)

        adapter.acquireMulticastLock()

        val callback = object : NsdDiscoveryCallback {
            override fun onDiscoveryStarted(serviceType: String) {
                handleDiscoveryStarted(generation)
            }

            override fun onServiceFound(service: RawDiscoveredService) {
                handleServiceFound(generation, service)
            }

            override fun onServiceLost(service: RawDiscoveredService) {
                handleServiceLost(generation, service)
            }

            override fun onDiscoveryStopped(serviceType: String) {
                handleDiscoveryStopped(generation)
            }

            override fun onStartDiscoveryFailed(errorCode: Int) {
                handleStartDiscoveryFailed(generation, errorCode)
            }

            override fun onStopDiscoveryFailed(errorCode: Int) {
                handleDiscoveryStopped(generation)
            }
        }

        val startResult = adapter.startDiscovery(NsdServiceConfiguration.SERVICE_TYPE, callback)
        startResult.onSuccess { handle ->
            if (generation == activeGeneration && isDesiredActive) {
                activeHandle = handle
            } else {
                adapter.stopDiscovery(handle)
                adapter.releaseMulticastLock()
            }
        }.onFailure { throwable ->
            if (generation == activeGeneration) {
                isDesiredActive = false
                activeHandle = null
                adapter.releaseMulticastLock()
                _state.value = NsdDiscoveryState.Failed(
                    errorCode = ERROR_EXCEPTION,
                    reason = mapThrowableToReason(throwable),
                    detailMessage = throwable.message ?: "Gagal memulai pencarian perangkat lokal."
                )
            }
        }
    }

    private fun stopInternalLocked(clearDevices: Boolean) {
        val handle = activeHandle
        activeHandle = null
        pendingResolveQueue.clear()
        pendingResolveNames.clear()
        currentResolvingServiceName = null
        adapter.cancelPendingResolutions()
        if (handle != null) {
            adapter.stopDiscovery(handle)
        }
        adapter.releaseMulticastLock()
        if (clearDevices) {
            devicesById.clear()
            serviceNameToDeviceId.clear()
            _devices.value = emptyList()
        }
    }

    private fun handleDiscoveryStarted(generation: Long) {
        if (!isGenerationActive(generation)) return
        ShareLishDiagnostics.record(
            DiagnosticCategory.DISCOVERY,
            DiagnosticLevel.INFO,
            "DISCOVERY_STARTED",
            "Pemindaian layanan lokal dimulai."
        )
        updateDiscoveringState()
    }

    private fun handleServiceFound(generation: Long, service: RawDiscoveredService) {
        if (!isGenerationActive(generation)) return
        if (!validator.isServiceTypeCompatible(service.serviceType)) return
        val name = service.serviceName.trim()
        if (name.isEmpty()) return

        enqueueResolveLocked(generation, RawDiscoveredService(name, service.serviceType))
    }

    private fun handleServiceLost(generation: Long, service: RawDiscoveredService) {
        if (!isGenerationActive(generation)) return
        val name = service.serviceName.trim()
        if (name.isEmpty()) return

        // Remove queued pending resolution if lost before resolve finished.
        if (pendingResolveNames.remove(name)) {
            pendingResolveQueue.removeAll { it.serviceName == name }
        }

        val mappedDeviceId = serviceNameToDeviceId.remove(name)
        if (mappedDeviceId != null) {
            val current = devicesById[mappedDeviceId]
            // Only remove if this lost serviceName matches the latest advertised name for that deviceId.
            if (current != null && current.serviceName == name) {
                devicesById.remove(mappedDeviceId)
                publishDevices()
            }
        } else {
            // Fallback match by exact serviceName if reverse map wasn't populated.
            val matchingKey = devicesById.entries.firstOrNull { it.value.serviceName == name }?.key
            if (matchingKey != null) {
                devicesById.remove(matchingKey)
                publishDevices()
            }
        }

        updateDiscoveringState()
    }

    private fun handleDiscoveryStopped(generation: Long) {
        if (generation != activeGeneration) return
        activeHandle = null
        currentResolvingServiceName = null
        pendingResolveQueue.clear()
        pendingResolveNames.clear()
        adapter.releaseMulticastLock()
        if (!isDesiredActive && _state.value !is NsdDiscoveryState.NetworkUnavailable) {
            _state.value = NsdDiscoveryState.Inactive
        }
    }

    private fun handleStartDiscoveryFailed(generation: Long, errorCode: Int) {
        if (!isGenerationActive(generation)) return
        isDesiredActive = false
        activeHandle = null
        currentResolvingServiceName = null
        pendingResolveQueue.clear()
        pendingResolveNames.clear()
        adapter.cancelPendingResolutions()
        adapter.releaseMulticastLock()
        val reason = mapErrorCodeToReason(errorCode)
        ShareLishDiagnostics.record(
            DiagnosticCategory.DISCOVERY,
            DiagnosticLevel.ERROR,
            "DISCOVERY_FAILED_$errorCode",
            "Pemindaian NSD gagal ($reason)."
        )
        _state.value = NsdDiscoveryState.Failed(
            errorCode = errorCode,
            reason = reason,
            detailMessage = defaultFailureMessage(reason, errorCode)
        )
    }

    private fun enqueueResolveLocked(generation: Long, service: RawDiscoveredService) {
        if (currentResolvingServiceName == service.serviceName) return
        if (!pendingResolveNames.add(service.serviceName)) return
        pendingResolveQueue.addLast(service)
        updateDiscoveringState()
        processNextResolve(generation)
    }

    private fun processNextResolve(generation: Long) {
        if (!isGenerationActive(generation)) return
        if (currentResolvingServiceName != null) return
        val next = pendingResolveQueue.removeFirstOrNull() ?: run {
            updateDiscoveringState()
            return
        }
        pendingResolveNames.remove(next.serviceName)
        currentResolvingServiceName = next.serviceName
        updateDiscoveringState()

        val resolveCallback = object : NsdResolveCallback {
            override fun onServiceResolved(resolved: ResolvedNsdService) {
                handleServiceResolved(generation, next.serviceName, resolved)
            }

            override fun onResolveFailed(serviceName: String, errorCode: Int) {
                handleResolveFailed(generation, serviceName.ifBlank { next.serviceName })
            }
        }

        val result = adapter.resolveService(next, resolveCallback)
        if (result.isFailure) {
            handleResolveFailed(generation, next.serviceName)
        }
    }

    private fun handleServiceResolved(
        generation: Long,
        queriedServiceName: String,
        resolved: ResolvedNsdService
    ) {
        if (!isGenerationActive(generation)) return

        if (currentResolvingServiceName == queriedServiceName ||
            currentResolvingServiceName == resolved.serviceName
        ) {
            currentResolvingServiceName = null
        }

        when (
            val validation = validator.validateResolvedService(
                resolved = resolved,
                ownDeviceId = ownDeviceId,
                nowMillis = clock()
            )
        ) {
            is ServiceValidationResult.Valid -> {
                val device = validation.device
                val previous = devicesById[device.deviceId]
                if (previous != null && previous.serviceName != device.serviceName) {
                    serviceNameToDeviceId.remove(previous.serviceName)
                }
                devicesById[device.deviceId] = device
                serviceNameToDeviceId[device.serviceName] = device.deviceId
                ShareLishDiagnostics.record(
                    DiagnosticCategory.DISCOVERY,
                    DiagnosticLevel.OK,
                    "PEER_RESOLVED",
                    "Perangkat lokal ditemukan (${devicesById.size} aktif)."
                )
                publishDevices()
            }

            is ServiceValidationResult.Invalid -> {
                // Invalid, incompatible, or self service is intentionally ignored.
            }
        }

        processNextResolve(generation)
    }

    private fun handleResolveFailed(generation: Long, failedServiceName: String) {
        if (!isGenerationActive(generation)) return
        if (currentResolvingServiceName == failedServiceName) {
            currentResolvingServiceName = null
        }
        // Keep discovery running so other peers on the LAN can still be resolved cleanly.
        processNextResolve(generation)
    }

    private fun publishDevices() {
        _devices.value = devicesById.values.sortedBy { it.displayName.lowercase() }
    }

    private fun updateDiscoveringState() {
        if (!isDesiredActive) return
        val activeCount = pendingResolveQueue.size + if (currentResolvingServiceName != null) 1 else 0
        _state.value = NsdDiscoveryState.Discovering(activeResolveCount = activeCount)
    }

    private fun isGenerationActive(generation: Long): Boolean {
        return generation == activeGeneration && isDesiredActive
    }

    private fun mapErrorCodeToReason(errorCode: Int): NsdDiscoveryFailureReason {
        return when (errorCode) {
            NsdManager.FAILURE_ALREADY_ACTIVE -> NsdDiscoveryFailureReason.ALREADY_ACTIVE
            NsdManager.FAILURE_INTERNAL_ERROR -> NsdDiscoveryFailureReason.INTERNAL_ERROR
            NsdManager.FAILURE_MAX_LIMIT -> NsdDiscoveryFailureReason.MAX_LIMIT_REACHED
            else -> NsdDiscoveryFailureReason.UNKNOWN
        }
    }

    private fun mapThrowableToReason(throwable: Throwable): NsdDiscoveryFailureReason {
        return when (throwable) {
            is SecurityException -> NsdDiscoveryFailureReason.SECURITY_ERROR
            is IllegalArgumentException -> NsdDiscoveryFailureReason.INVALID_CONFIGURATION
            else -> NsdDiscoveryFailureReason.UNKNOWN
        }
    }

    private fun defaultFailureMessage(reason: NsdDiscoveryFailureReason, errorCode: Int): String {
        return when (reason) {
            NsdDiscoveryFailureReason.ALREADY_ACTIVE -> "Pencarian NSD sudah aktif di sistem."
            NsdDiscoveryFailureReason.INTERNAL_ERROR -> "Terjadi kendala internal NSD saat memindai jaringan."
            NsdDiscoveryFailureReason.MAX_LIMIT_REACHED -> "Batas maksimum operasi NSD perangkat tercapai."
            NsdDiscoveryFailureReason.SECURITY_ERROR -> "Izin jaringan tidak memadai untuk memindai perangkat."
            NsdDiscoveryFailureReason.INVALID_CONFIGURATION -> "Konfigurasi tipe layanan pencarian tidak valid."
            NsdDiscoveryFailureReason.UNKNOWN -> "Pencarian perangkat gagal (kode: $errorCode)."
        }
    }

    companion object {
        const val ERROR_EXCEPTION = -2002
    }
}

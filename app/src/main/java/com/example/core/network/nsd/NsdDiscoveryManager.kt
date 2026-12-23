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
 * - Reentrant state lock protecting all callbacks arriving from Android NSD binder threads.
 * - Clears in-flight resolve on serviceLost so the queue never deadlocks on disappearing peers.
 * - One-shot retry on FAILURE_ALREADY_ACTIVE from overlapping OEM NSD calls.
 * - Monotonic generation token so overdue callbacks from stopped/older sessions never mutate state.
 * - Never auto-connects, opens TCP sockets, or sends data.
 */
class NsdDiscoveryManager(
    private val adapter: NsdDiscoveryAdapter,
    private val validator: NsdServiceValidator = NsdServiceValidator(),
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val resolveTimeoutMs: Long = DEFAULT_RESOLVE_TIMEOUT_MS,
    private val busyRetryDelayMs: Long = DEFAULT_BUSY_RETRY_DELAY_MS,
    private val startBusyRetryDelayMs: Long = DEFAULT_START_BUSY_RETRY_DELAY_MS,
    private val busyRetryScheduler: (delayMs: Long, action: () -> Unit) -> Unit = { _, action -> action() },
    private val resolveTimeoutScheduler: ((delayMs: Long, action: () -> Unit) -> (() -> Unit))? = null
) {
    private val mutex = Mutex()
    private val stateLock = Any()

    private val _state = MutableStateFlow<NsdDiscoveryState>(NsdDiscoveryState.Inactive)
    val state: StateFlow<NsdDiscoveryState> = _state.asStateFlow()

    private val _devices = MutableStateFlow<List<DiscoveredDevice>>(emptyList())
    val devices: StateFlow<List<DiscoveredDevice>> = _devices.asStateFlow()

    private var activeGeneration: Long = 0L
    private var activeHandle: NsdDiscoveryHandle? = null
    private var isDesiredActive: Boolean = false
    private var retriedStartBusy: Boolean = false
    private var ownDeviceId: String? = null

    // Unique identity map: deviceId -> DiscoveredDevice
    private val devicesById = LinkedHashMap<String, DiscoveredDevice>()

    // Reverse lookup for serviceLost handling: serviceName -> deviceId
    private val serviceNameToDeviceId = HashMap<String, String>()

    // Serialized resolve queue
    private val pendingResolveQueue = ArrayDeque<RawDiscoveredService>()
    private val pendingResolveNames = HashSet<String>()
    private val retriedBusyNames = HashSet<String>()
    private val activeResolveAttemptIds = HashMap<String, Long>()
    private var activeResolveTimeoutCancel: (() -> Unit)? = null
    private var nextResolveAttemptId: Long = 0L
    private var currentResolvingServiceName: String? = null

    suspend fun startDiscovery(ownDeviceId: String?) = mutex.withLock {
        val alreadyRunning = synchronized(stateLock) {
            isDesiredActive && activeHandle != null && _state.value is NsdDiscoveryState.Discovering
        }
        if (alreadyRunning) {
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
        val wasActive = synchronized(stateLock) {
            val active = isDesiredActive || activeHandle != null
            isDesiredActive = false
            activeGeneration++
            active
        }
        stopInternalLocked(clearDevices = clearDevices)
        _state.value = nextState
        if (wasActive) {
            ShareLishDiagnostics.record(
                DiagnosticCategory.DISCOVERY,
                DiagnosticLevel.INFO,
                "DISCOVERY_STOPPED",
                "Pencarian NSD dihentikan (source=requested api=${ShareLishDiagnostics.safeApiLevel()})."
            )
        }
    }

    suspend fun dispose() = mutex.withLock {
        synchronized(stateLock) {
            isDesiredActive = false
            activeGeneration++
        }
        stopInternalLocked(clearDevices = true)
        _state.value = NsdDiscoveryState.Inactive
    }

    private fun startDiscoveryInternalLocked(deviceId: String?) {
        val generation = synchronized(stateLock) {
            val nextGen = ++activeGeneration
            ownDeviceId = deviceId
            isDesiredActive = true
            retriedStartBusy = false
            cancelActiveResolveTimeoutLocked()
            devicesById.clear()
            serviceNameToDeviceId.clear()
            pendingResolveQueue.clear()
            pendingResolveNames.clear()
            retriedBusyNames.clear()
            activeResolveAttemptIds.clear()
            currentResolvingServiceName = null
            _devices.value = emptyList()
            _state.value = NsdDiscoveryState.Discovering(activeResolveCount = 0)
            nextGen
        }

        ShareLishDiagnostics.record(
            DiagnosticCategory.DISCOVERY,
            DiagnosticLevel.INFO,
            "DISCOVERY_START_REQUESTED",
            "Memulai pencarian NSD (service_type=${NsdServiceConfiguration.SERVICE_TYPE} api=${ShareLishDiagnostics.safeApiLevel()})."
        )
        adapter.acquireMulticastLock()
        invokeAdapterStartDiscovery(generation)
    }

    private fun invokeAdapterStartDiscovery(generation: Long) {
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
                ShareLishDiagnostics.record(
                    DiagnosticCategory.DISCOVERY,
                    DiagnosticLevel.WARN,
                    "DISCOVERY_STOP_FAILED",
                    "Penghentian pencarian NSD gagal (error_code=$errorCode reason=${mapErrorCodeToReason(errorCode)} api=${ShareLishDiagnostics.safeApiLevel()})."
                )
                handleDiscoveryStopped(generation)
            }
        }

        val startResult = adapter.startDiscovery(NsdServiceConfiguration.SERVICE_TYPE, callback)
        startResult.onSuccess { handle ->
            val shouldKeep = synchronized(stateLock) {
                if (generation == activeGeneration && isDesiredActive) {
                    activeHandle = handle
                    true
                } else {
                    false
                }
            }
            if (!shouldKeep) {
                adapter.stopDiscovery(handle)
                adapter.releaseMulticastLock()
            }
        }.onFailure { throwable ->
            val shouldFail = synchronized(stateLock) {
                if (generation == activeGeneration) {
                    isDesiredActive = false
                    activeHandle = null
                    cancelActiveResolveTimeoutLocked()
                    true
                } else {
                    false
                }
            }
            if (shouldFail) {
                adapter.releaseMulticastLock()
                val reason = mapThrowableToReason(throwable)
                ShareLishDiagnostics.record(
                    DiagnosticCategory.DISCOVERY,
                    DiagnosticLevel.ERROR,
                    "DISCOVERY_START_FAILED",
                    "Gagal memulai pencarian NSD (error_code=$ERROR_EXCEPTION reason=$reason exc=${throwable.javaClass.simpleName} api=${ShareLishDiagnostics.safeApiLevel()})."
                )
                _state.value = NsdDiscoveryState.Failed(
                    errorCode = ERROR_EXCEPTION,
                    reason = reason,
                    detailMessage = throwable.message ?: "Gagal memulai pencarian perangkat lokal."
                )
            }
        }
    }

    private fun stopInternalLocked(clearDevices: Boolean) {
        val handle = synchronized(stateLock) {
            val h = activeHandle
            activeHandle = null
            cancelActiveResolveTimeoutLocked()
            pendingResolveQueue.clear()
            pendingResolveNames.clear()
            retriedBusyNames.clear()
            activeResolveAttemptIds.clear()
            currentResolvingServiceName = null
            if (clearDevices) {
                devicesById.clear()
                serviceNameToDeviceId.clear()
                _devices.value = emptyList()
            }
            h
        }
        adapter.cancelPendingResolutions()
        if (handle != null) {
            adapter.stopDiscovery(handle)
        }
        adapter.releaseMulticastLock()
    }

    private fun handleDiscoveryStarted(generation: Long) {
        synchronized(stateLock) {
            if (!isGenerationActiveLocked(generation)) return
            updateDiscoveringStateLocked()
        }
        ShareLishDiagnostics.record(
            DiagnosticCategory.DISCOVERY,
            DiagnosticLevel.INFO,
            "DISCOVERY_STARTED",
            "Pemindaian layanan lokal (${NsdServiceConfiguration.SERVICE_TYPE}) dimulai (api=${ShareLishDiagnostics.safeApiLevel()})."
        )
    }

    private fun handleServiceFound(generation: Long, service: RawDiscoveredService) {
        if (!validator.isServiceTypeCompatible(service.serviceType)) return
        val name = service.serviceName.trim()
        if (name.isEmpty()) return

        val nextToResolve = synchronized(stateLock) {
            if (!isGenerationActiveLocked(generation)) return
            retriedBusyNames.remove(name)
            enqueueResolveLocked(RawDiscoveredService(name, service.serviceType))
        }

        ShareLishDiagnostics.record(
            DiagnosticCategory.DISCOVERY,
            DiagnosticLevel.INFO,
            "SERVICE_FOUND",
            "Layanan ShareLish terdeteksi, menunggu resolusi (queued=${nextToResolve == null} api=${ShareLishDiagnostics.safeApiLevel()})."
        )

        if (nextToResolve != null) {
            invokeAdapterResolve(generation, nextToResolve.first, nextToResolve.second)
        }
    }

    private fun handleServiceLost(generation: Long, service: RawDiscoveredService) {
        val name = service.serviceName.trim()
        if (name.isEmpty()) return

        var wasResolvingSnapshot = false
        var removedPeerSnapshot = false
        val nextToResolve = synchronized(stateLock) {
            if (!isGenerationActiveLocked(generation)) return

            if (pendingResolveNames.remove(name)) {
                pendingResolveQueue.removeAll { it.serviceName == name }
            }
            retriedBusyNames.remove(name)
            activeResolveAttemptIds.remove(name)

            val wasResolving = currentResolvingServiceName == name
            wasResolvingSnapshot = wasResolving
            if (wasResolving) {
                cancelActiveResolveTimeoutLocked()
                currentResolvingServiceName = null
            }

            val mappedDeviceId = serviceNameToDeviceId.remove(name)
            if (mappedDeviceId != null) {
                val current = devicesById[mappedDeviceId]
                if (current != null && current.serviceName == name) {
                    devicesById.remove(mappedDeviceId)
                    removedPeerSnapshot = true
                    publishDevicesLocked()
                }
            } else {
                val matchingKey = devicesById.entries.firstOrNull { it.value.serviceName == name }?.key
                if (matchingKey != null) {
                    devicesById.remove(matchingKey)
                    removedPeerSnapshot = true
                    publishDevicesLocked()
                }
            }

            if (wasResolving) {
                dequeueNextResolveLocked()
            } else {
                updateDiscoveringStateLocked()
                null
            }
        }

        ShareLishDiagnostics.record(
            DiagnosticCategory.DISCOVERY,
            DiagnosticLevel.INFO,
            "SERVICE_LOST",
            "Layanan ShareLish hilang (was_resolving=$wasResolvingSnapshot removed_peer=$removedPeerSnapshot api=${ShareLishDiagnostics.safeApiLevel()})."
        )
        adapter.cancelResolution(name)
        if (nextToResolve != null) {
            invokeAdapterResolve(generation, nextToResolve.first, nextToResolve.second)
        }
    }

    private fun handleDiscoveryStopped(generation: Long) {
        val shouldRelease = synchronized(stateLock) {
            if (generation != activeGeneration) return
            activeHandle = null
            cancelActiveResolveTimeoutLocked()
            currentResolvingServiceName = null
            pendingResolveQueue.clear()
            pendingResolveNames.clear()
            retriedBusyNames.clear()
            activeResolveAttemptIds.clear()
            if (!isDesiredActive && _state.value !is NsdDiscoveryState.NetworkUnavailable) {
                _state.value = NsdDiscoveryState.Inactive
            }
            true
        }
        if (shouldRelease) {
            ShareLishDiagnostics.record(
                DiagnosticCategory.DISCOVERY,
                DiagnosticLevel.INFO,
                "DISCOVERY_STOPPED",
                "Pencarian NSD berhenti (source=callback api=${ShareLishDiagnostics.safeApiLevel()})."
            )
            adapter.releaseMulticastLock()
        }
    }

    private fun handleStartDiscoveryFailed(generation: Long, errorCode: Int) {
        val shouldRetryBusy = synchronized(stateLock) {
            if (!isGenerationActiveLocked(generation)) return
            if (errorCode == NsdManager.FAILURE_ALREADY_ACTIVE && !retriedStartBusy) {
                retriedStartBusy = true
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
                "DISCOVERY_RETRY_BUSY",
                "Pemindaian NSD sibuk (error_code=$errorCode reason=ALREADY_ACTIVE api=${ShareLishDiagnostics.safeApiLevel()}); mencoba ulang."
            )
            busyRetryScheduler(startBusyRetryDelayMs) {
                val stillActive = synchronized(stateLock) {
                    isGenerationActiveLocked(generation) && activeHandle == null
                }
                if (stillActive) {
                    invokeAdapterStartDiscovery(generation)
                }
            }
            return
        }

        val reason = synchronized(stateLock) {
            if (!isGenerationActiveLocked(generation)) return
            isDesiredActive = false
            activeHandle = null
            cancelActiveResolveTimeoutLocked()
            currentResolvingServiceName = null
            pendingResolveQueue.clear()
            pendingResolveNames.clear()
            retriedBusyNames.clear()
            activeResolveAttemptIds.clear()
            mapErrorCodeToReason(errorCode)
        }
        adapter.cancelPendingResolutions()
        adapter.releaseMulticastLock()
        ShareLishDiagnostics.record(
            DiagnosticCategory.DISCOVERY,
            DiagnosticLevel.ERROR,
            "DISCOVERY_START_FAILED",
            "Pemindaian NSD gagal (error_code=$errorCode reason=$reason api=${ShareLishDiagnostics.safeApiLevel()})."
        )
        _state.value = NsdDiscoveryState.Failed(
            errorCode = errorCode,
            reason = reason,
            detailMessage = defaultFailureMessage(reason, errorCode)
        )
    }

    private fun enqueueResolveLocked(service: RawDiscoveredService): Pair<RawDiscoveredService, Long>? {
        if (currentResolvingServiceName == service.serviceName) return null
        if (!pendingResolveNames.add(service.serviceName)) return null
        pendingResolveQueue.addLast(service)
        return dequeueNextResolveLocked()
    }

    private fun dequeueNextResolveLocked(): Pair<RawDiscoveredService, Long>? {
        if (currentResolvingServiceName != null) {
            updateDiscoveringStateLocked()
            return null
        }
        val next = pendingResolveQueue.removeFirstOrNull() ?: run {
            updateDiscoveringStateLocked()
            return null
        }
        pendingResolveNames.remove(next.serviceName)
        val attemptId = ++nextResolveAttemptId
        activeResolveAttemptIds[next.serviceName] = attemptId
        currentResolvingServiceName = next.serviceName
        updateDiscoveringStateLocked()
        return next to attemptId
    }

    private fun invokeAdapterResolve(generation: Long, service: RawDiscoveredService, attemptId: Long) {
        val timeoutCancel = resolveTimeoutScheduler?.invoke(resolveTimeoutMs) {
            handleResolveTimeout(generation, attemptId, service.serviceName)
        }
        synchronized(stateLock) {
            if (!isGenerationActiveLocked(generation) ||
                activeResolveAttemptIds[service.serviceName] != attemptId
            ) {
                timeoutCancel?.invoke()
                return
            }
            cancelActiveResolveTimeoutLocked()
            activeResolveTimeoutCancel = timeoutCancel
        }

        val resolveCallback = object : NsdResolveCallback {
            override fun onServiceResolved(resolved: ResolvedNsdService) {
                handleServiceResolved(generation, attemptId, service.serviceName, resolved)
            }

            override fun onResolveFailed(serviceName: String, errorCode: Int) {
                handleResolveFailed(
                    generation = generation,
                    attemptId = attemptId,
                    failedServiceName = serviceName.ifBlank { service.serviceName },
                    serviceType = service.serviceType,
                    errorCode = errorCode
                )
            }
        }

        ShareLishDiagnostics.record(
            DiagnosticCategory.DISCOVERY,
            DiagnosticLevel.INFO,
            "RESOLVE_STARTED",
            "Memulai resolusi layanan NSD (api=${ShareLishDiagnostics.safeApiLevel()})."
        )
        val result = adapter.resolveService(service, resolveCallback)
        if (result.isFailure) {
            handleResolveFailed(
                generation = generation,
                attemptId = attemptId,
                failedServiceName = service.serviceName,
                serviceType = service.serviceType,
                errorCode = ERROR_EXCEPTION
            )
        }
    }

    private fun handleResolveTimeout(
        generation: Long,
        attemptId: Long,
        timedOutServiceName: String
    ) {
        val nextToResolve = synchronized(stateLock) {
            if (!isGenerationActiveLocked(generation)) return
            if (activeResolveAttemptIds[timedOutServiceName] != attemptId) return
            activeResolveAttemptIds.remove(timedOutServiceName)
            cancelActiveResolveTimeoutLocked()
            if (currentResolvingServiceName == timedOutServiceName) {
                currentResolvingServiceName = null
            }
            dequeueNextResolveLocked()
        }
        adapter.cancelResolution(timedOutServiceName)
        ShareLishDiagnostics.record(
            DiagnosticCategory.DISCOVERY,
            DiagnosticLevel.WARN,
            "RESOLVE_TIMEOUT",
            "Resolusi layanan NSD melewati batas waktu (timeout_ms=$resolveTimeoutMs api=${ShareLishDiagnostics.safeApiLevel()}); melanjutkan antrean."
        )
        if (nextToResolve != null) {
            invokeAdapterResolve(generation, nextToResolve.first, nextToResolve.second)
        }
    }

    private fun handleServiceResolved(
        generation: Long,
        attemptId: Long,
        queriedServiceName: String,
        resolved: ResolvedNsdService
    ) {
        val nextToResolve = synchronized(stateLock) {
            if (!isGenerationActiveLocked(generation)) return
            // Drop late callbacks for services that were lost or superseded by a newer attempt.
            if (activeResolveAttemptIds[queriedServiceName] != attemptId) return

            cancelActiveResolveTimeoutLocked()
            if (currentResolvingServiceName == queriedServiceName ||
                currentResolvingServiceName == resolved.serviceName
            ) {
                currentResolvingServiceName = null
            }
            retriedBusyNames.remove(queriedServiceName)
            retriedBusyNames.remove(resolved.serviceName)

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
                    publishDevicesLocked()
                    ShareLishDiagnostics.record(
                        DiagnosticCategory.DISCOVERY,
                        DiagnosticLevel.OK,
                        "RESOLVE_SUCCEEDED",
                        "Resolusi layanan NSD berhasil (active_peers=${devicesById.size} api=${ShareLishDiagnostics.safeApiLevel()})."
                    )
                }

                is ServiceValidationResult.Invalid -> {
                    if (validation.reason != InvalidServiceReason.SELF_DEVICE) {
                        val safeRawType = NsdServiceValidator.sanitizeDiagnosticServiceType(resolved.serviceType)
                        val safeNormalizedType = NsdServiceValidator.sanitizeDiagnosticServiceType(
                            NsdServiceValidator.normalizeServiceType(resolved.serviceType)
                        )
                        val typeDetail = if (validation.reason == InvalidServiceReason.UNSUPPORTED_SERVICE_TYPE) {
                            " raw_type=$safeRawType normalized_type=$safeNormalizedType"
                        } else {
                            ""
                        }
                        ShareLishDiagnostics.record(
                            DiagnosticCategory.DISCOVERY,
                            DiagnosticLevel.WARN,
                            "RESOLVE_FAILED",
                            "Layanan diabaikan saat validasi resolusi (reason=${validation.reason.name}$typeDetail api=${ShareLishDiagnostics.safeApiLevel()})."
                        )
                    }
                }
            }

            dequeueNextResolveLocked()
        }

        if (nextToResolve != null) {
            invokeAdapterResolve(generation, nextToResolve.first, nextToResolve.second)
        }
    }

    private fun handleResolveFailed(
        generation: Long,
        attemptId: Long,
        failedServiceName: String,
        serviceType: String,
        errorCode: Int
    ) {
        var shouldScheduleBusyRetry = false
        val nextToResolve = synchronized(stateLock) {
            if (!isGenerationActiveLocked(generation)) return
            if (activeResolveAttemptIds[failedServiceName] != attemptId) return
            activeResolveAttemptIds.remove(failedServiceName)
            cancelActiveResolveTimeoutLocked()
            if (currentResolvingServiceName == failedServiceName) {
                currentResolvingServiceName = null
            }
            // Schedule a single retry if NsdManager reported FAILURE_ALREADY_ACTIVE.
            if (errorCode == NsdManager.FAILURE_ALREADY_ACTIVE &&
                retriedBusyNames.add(failedServiceName)
            ) {
                shouldScheduleBusyRetry = true
            }
            dequeueNextResolveLocked()
        }

        if (shouldScheduleBusyRetry) {
            ShareLishDiagnostics.record(
                DiagnosticCategory.DISCOVERY,
                DiagnosticLevel.WARN,
                "RESOLVE_RETRY_BUSY",
                "Resolusi layanan NSD sibuk (error_code=$errorCode reason=ALREADY_ACTIVE api=${ShareLishDiagnostics.safeApiLevel()}); menjadwalkan ulang."
            )
            busyRetryScheduler(busyRetryDelayMs) {
                val retryNext = synchronized(stateLock) {
                    if (!isGenerationActiveLocked(generation)) return@busyRetryScheduler
                    enqueueResolveLocked(RawDiscoveredService(failedServiceName, serviceType))
                }
                if (retryNext != null) {
                    invokeAdapterResolve(generation, retryNext.first, retryNext.second)
                }
            }
        } else {
            ShareLishDiagnostics.record(
                DiagnosticCategory.DISCOVERY,
                DiagnosticLevel.WARN,
                "RESOLVE_FAILED",
                "Resolusi layanan NSD gagal (error_code=$errorCode reason=${mapErrorCodeToReason(errorCode)} api=${ShareLishDiagnostics.safeApiLevel()})."
            )
        }

        if (nextToResolve != null) {
            invokeAdapterResolve(generation, nextToResolve.first, nextToResolve.second)
        }
    }

    private fun cancelActiveResolveTimeoutLocked() {
        val cancel = activeResolveTimeoutCancel
        activeResolveTimeoutCancel = null
        cancel?.invoke()
    }

    private fun publishDevicesLocked() {
        _devices.value = devicesById.values.sortedBy { it.displayName.lowercase() }
    }

    private fun updateDiscoveringStateLocked() {
        if (!isDesiredActive) return
        val activeCount = pendingResolveQueue.size + if (currentResolvingServiceName != null) 1 else 0
        _state.value = NsdDiscoveryState.Discovering(activeResolveCount = activeCount)
    }

    private fun isGenerationActiveLocked(generation: Long): Boolean {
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
            NsdDiscoveryFailureReason.INVALID_CONFIGURATION -> "Konfigurasi nama atau tipe layanan NSD tidak valid."
            NsdDiscoveryFailureReason.UNKNOWN -> "Pencarian perangkat gagal (kode: $errorCode)."
        }
    }

    companion object {
        const val ERROR_EXCEPTION = -2002
        const val DEFAULT_RESOLVE_TIMEOUT_MS = 8_000L
        const val DEFAULT_BUSY_RETRY_DELAY_MS = 300L
        const val DEFAULT_START_BUSY_RETRY_DELAY_MS = 350L
    }
}

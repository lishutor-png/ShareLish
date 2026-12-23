package com.example.core.transfer

import android.app.ForegroundServiceStartNotAllowedException
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.ContextCompat
import com.example.core.diagnostics.DiagnosticCategory
import com.example.core.diagnostics.DiagnosticLevel
import com.example.core.diagnostics.ShareLishDiagnostics
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Abstraction for starting and stopping [ShareLishTransferService] without coupling
 * repositories or ViewModels directly to Android Context APIs (keeps pure JVM tests clean).
 */
interface TransferServiceController {
    val isServiceActive: StateFlow<Boolean>
    val lastStartError: StateFlow<String?>

    fun startForActiveTransfer()
    fun stopWhenIdle()
    fun markServiceRunning(running: Boolean)
    fun markForegroundPromoted(promoted: Boolean) {}
    fun isPendingForegroundStart(): Boolean = false
    fun consumePendingStop(): Boolean = false
}

class NoOpTransferServiceController : TransferServiceController {
    private val _isServiceActive = MutableStateFlow(false)
    override val isServiceActive: StateFlow<Boolean> = _isServiceActive.asStateFlow()

    private val _lastStartError = MutableStateFlow<String?>(null)
    override val lastStartError: StateFlow<String?> = _lastStartError.asStateFlow()

    override fun startForActiveTransfer() {
        _isServiceActive.value = true
    }

    override fun stopWhenIdle() {
        _isServiceActive.value = false
    }

    override fun markServiceRunning(running: Boolean) {
        _isServiceActive.value = running
    }
}

class AndroidTransferServiceController(
    private val context: Context
) : TransferServiceController {
    private val appContext = context.applicationContext
    private val lock = Any()

    private var pendingForegroundStart = false
    private var foregroundPromoted = false
    private var pendingStopAfterStart = false

    private val _isServiceActive = MutableStateFlow(false)
    override val isServiceActive: StateFlow<Boolean> = _isServiceActive.asStateFlow()

    private val _lastStartError = MutableStateFlow<String?>(null)
    override val lastStartError: StateFlow<String?> = _lastStartError.asStateFlow()

    override fun startForActiveTransfer() {
        val shouldStart = synchronized(lock) {
            if (_isServiceActive.value) {
                pendingStopAfterStart = false
                false
            } else {
                pendingForegroundStart = true
                foregroundPromoted = false
                pendingStopAfterStart = false
                _isServiceActive.value = true
                true
            }
        }
        if (!shouldStart) return

        val intent = Intent(appContext, ShareLishTransferService::class.java).apply {
            action = ShareLishTransferService.ACTION_START_OR_SYNC
        }
        try {
            ContextCompat.startForegroundService(appContext, intent)
            _lastStartError.value = null
            ShareLishDiagnostics.record(
                DiagnosticCategory.SERVICE,
                DiagnosticLevel.INFO,
                "FGS_START_REQUESTED",
                "Permintaan startForegroundService dikirim untuk transfer aktif."
            )
        } catch (e: Exception) {
            // Android 12+ may restrict starting FGS from background; never crash the transfer.
            val isRestricted = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                e is ForegroundServiceStartNotAllowedException
            _lastStartError.value = if (isRestricted) {
                "Sistem membatasi layanan latar belakang saat aplikasi tidak di depan."
            } else {
                "Layanan latar belakang tidak dapat dimulai."
            }
            ShareLishDiagnostics.recordNonFatal(
                category = DiagnosticCategory.SERVICE,
                component = "TransferServiceController.start",
                throwable = e,
                code = if (isRestricted) "FGS_START_RESTRICTED" else "FGS_START_FAILED"
            )
            synchronized(lock) {
                pendingForegroundStart = false
                foregroundPromoted = false
                pendingStopAfterStart = false
                _isServiceActive.value = false
            }
        }
    }

    override fun stopWhenIdle() {
        val shouldCallStopService = synchronized(lock) {
            if (!_isServiceActive.value && !pendingForegroundStart) {
                return
            }
            // CRITICAL: On Android 8-16, calling stopService() after startForegroundService()
            // and BEFORE onStartCommand() calls startForeground() can throw
            // ForegroundServiceDidNotStartInTimeException. Defer stopping until the service
            // finishes its required foreground handshake in onStartCommand().
            if (pendingForegroundStart && !foregroundPromoted) {
                pendingStopAfterStart = true
                ShareLishDiagnostics.record(
                    DiagnosticCategory.SERVICE,
                    DiagnosticLevel.INFO,
                    "FGS_STOP_DEFERRED",
                    "Penutupan layanan ditunda sampai startForeground selesai dipanggil."
                )
                false
            } else {
                pendingForegroundStart = false
                foregroundPromoted = false
                pendingStopAfterStart = false
                _isServiceActive.value = false
                true
            }
        }
        if (!shouldCallStopService) return

        val intent = Intent(appContext, ShareLishTransferService::class.java).apply {
            action = ShareLishTransferService.ACTION_STOP_IF_IDLE
        }
        runCatching { appContext.stopService(intent) }.onFailure { throwable ->
            ShareLishDiagnostics.recordNonFatal(
                category = DiagnosticCategory.SERVICE,
                component = "TransferServiceController.stop",
                throwable = throwable,
                code = "FGS_STOP_FAILED"
            )
        }
    }

    override fun markServiceRunning(running: Boolean) {
        synchronized(lock) {
            _isServiceActive.value = running
            if (!running) {
                pendingForegroundStart = false
                foregroundPromoted = false
                pendingStopAfterStart = false
            }
        }
    }

    override fun markForegroundPromoted(promoted: Boolean) {
        synchronized(lock) {
            pendingForegroundStart = false
            foregroundPromoted = promoted
            if (promoted) {
                _isServiceActive.value = true
            }
        }
    }

    override fun isPendingForegroundStart(): Boolean = synchronized(lock) {
        pendingForegroundStart
    }

    override fun consumePendingStop(): Boolean = synchronized(lock) {
        val shouldStop = pendingStopAfterStart
        pendingStopAfterStart = false
        shouldStop
    }
}

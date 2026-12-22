package com.example.core.transfer

import android.app.ForegroundServiceStartNotAllowedException
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.ContextCompat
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

    private val _isServiceActive = MutableStateFlow(false)
    override val isServiceActive: StateFlow<Boolean> = _isServiceActive.asStateFlow()

    private val _lastStartError = MutableStateFlow<String?>(null)
    override val lastStartError: StateFlow<String?> = _lastStartError.asStateFlow()

    override fun startForActiveTransfer() {
        if (_isServiceActive.value) return
        val intent = Intent(appContext, ShareLishTransferService::class.java).apply {
            action = ShareLishTransferService.ACTION_START_OR_SYNC
        }
        try {
            ContextCompat.startForegroundService(appContext, intent)
            _lastStartError.value = null
            _isServiceActive.value = true
        } catch (e: Exception) {
            // Android 12+ may restrict starting FGS from background; never crash the transfer.
            val isRestricted = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                e is ForegroundServiceStartNotAllowedException
            _lastStartError.value = if (isRestricted) {
                "Sistem membatasi layanan latar belakang saat aplikasi tidak di depan."
            } else {
                "Layanan latar belakang tidak dapat dimulai."
            }
            _isServiceActive.value = false
        }
    }

    override fun stopWhenIdle() {
        if (!_isServiceActive.value) return
        val intent = Intent(appContext, ShareLishTransferService::class.java).apply {
            action = ShareLishTransferService.ACTION_STOP_IF_IDLE
        }
        runCatching { appContext.stopService(intent) }
        _isServiceActive.value = false
    }

    override fun markServiceRunning(running: Boolean) {
        _isServiceActive.value = running
    }
}

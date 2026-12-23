package com.example.core.transfer

import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.example.R
import com.example.ShareLishApplication
import com.example.core.common.AppContainer
import com.example.core.diagnostics.DiagnosticCategory
import com.example.core.diagnostics.DiagnosticLevel
import com.example.core.diagnostics.ShareLishDiagnostics
import com.example.core.network.ConnectivityStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Single-owner Foreground Service keeping active ShareLish mutual-TLS transfers alive
 * when the app goes to background, the screen locks, or an Activity is destroyed.
 *
 * Security & Ownership Rules:
 * - Never opens a duplicate TCP/TLS socket; observes the singleton [AppContainer.transferRepository].
 * - Never bypasses Stage 3C mutual TLS, certificate pinning, SAS code verification, or HMAC-SHA256.
 * - Starts only when a transfer is actually active and stops automatically once finished/cancelled/failed.
 * - Respects Android 15+ (`API 35+`) `dataSync` foreground service timeout callbacks cleanly.
 * - Holds NO permanent WakeLock.
 */
class ShareLishTransferService : Service() {

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val notificationThrottle = TransferNotificationThrottle()

    private var observerJob: Job? = null
    private var networkObserverJob: Job? = null
    private var foregroundPromoted = false
    private var summaryPostedForCurrentRun = false
    private var sawActiveTransferInThisRun = false

    private val appContainer: AppContainer
        get() = (application as ShareLishApplication).container

    inner class LocalBinder : Binder() {
        fun transferState(): StateFlow<TransferSessionState> = appContainer.transferRepository.transferState
        fun requestCancel(reason: String = "Transfer dibatalkan.") {
            handleCancelRequested(reason)
        }
    }

    override fun onCreate() {
        super.onCreate()
        runCatching {
            TransferNotificationBuilder.ensureChannels(this)
        }.onFailure { throwable ->
            ShareLishDiagnostics.recordNonFatal(
                category = DiagnosticCategory.SERVICE,
                component = "ShareLishTransferService.onCreate",
                throwable = throwable,
                code = "FGS_CHANNEL_ERR"
            )
        }
        ShareLishDiagnostics.record(
            DiagnosticCategory.SERVICE,
            DiagnosticLevel.INFO,
            "FGS_CREATED",
            "ShareLishTransferService dibuat."
        )
        appContainer.transferServiceController.markServiceRunning(true)
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START_OR_SYNC
        ShareLishDiagnostics.record(
            DiagnosticCategory.SERVICE,
            DiagnosticLevel.INFO,
            "FGS_START_CMD",
            "onStartCommand action=${action.substringAfterLast('.')}"
        )
        when (action) {
            ACTION_CANCEL_TRANSFER -> {
                promoteToForegroundIfNeeded(buildSafePlaceholderNotification())
                handleCancelRequested("Transfer dibatalkan dari notifikasi.")
                return START_NOT_STICKY
            }

            ACTION_STOP_IF_IDLE -> {
                if (!foregroundPromoted && appContainer.transferServiceController.isPendingForegroundStart()) {
                    promoteToForegroundIfNeeded(buildSafePlaceholderNotification())
                }
                if (!appContainer.transferRepository.transferState.value.isActive) {
                    stopServiceCleanly()
                }
                return START_NOT_STICKY
            }

            else -> {
                val initialState = appContainer.transferRepository.transferState.value
                val initialNotif = buildSafeInitialNotification(initialState)
                promoteToForegroundIfNeeded(initialNotif)
                val deferredStop = appContainer.transferServiceController.consumePendingStop()
                startObservingIfNeeded()

                if ((deferredStop || !initialState.isActive) && !sawActiveTransferInThisRun) {
                    stopServiceCleanly()
                }
                return START_NOT_STICKY
            }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        // Intentionally do NOT cancel an active foreground transfer when the user removes the task card.
        if (!appContainer.transferRepository.transferState.value.isActive) {
            stopServiceCleanly()
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // Android 15+ (API 35+) enforces a runtime cap on `dataSync` foreground services.
        // Immediately detach foreground before teardown so the OS never throws
        // ForegroundServiceDidNotStopInTimeException.
        ShareLishDiagnostics.record(
            DiagnosticCategory.SERVICE,
            DiagnosticLevel.WARN,
            "FGS_TIMEOUT",
            "Batas waktu layanan foreground tercapai; melepas foreground segera."
        )
        handleSystemTimeout(startId)
    }

    override fun onDestroy() {
        observerJob?.cancel()
        observerJob = null
        networkObserverJob?.cancel()
        networkObserverJob = null
        serviceScope.cancel()
        foregroundPromoted = false
        appContainer.transferServiceController.markServiceRunning(false)
        super.onDestroy()
    }

    private fun startObservingIfNeeded() {
        if (observerJob == null) {
            observerJob = serviceScope.launch {
                appContainer.transferRepository.transferState.collect { state ->
                    onTransferStateUpdated(state)
                }
            }
        }
        if (networkObserverJob == null) {
            networkObserverJob = serviceScope.launch {
                var wasConnected = appContainer.networkRepository.getCurrentStatus().connectivityStatus !=
                    ConnectivityStatus.DISCONNECTED
                appContainer.networkRepository.networkStatus.collect { status ->
                    val isConnected = status.connectivityStatus != ConnectivityStatus.DISCONNECTED
                    if (wasConnected && !isConnected &&
                        appContainer.transferRepository.transferState.value.isActive
                    ) {
                        appContainer.transferRepository.handleNetworkLostDuringTransfer()
                    }
                    wasConnected = isConnected
                }
            }
        }
    }

    private fun onTransferStateUpdated(state: TransferSessionState) {
        if (state.isActive) {
            sawActiveTransferInThisRun = true
            summaryPostedForCurrentRun = false
            val notifState = TransferNotificationState.fromSessionState(state) ?: return
            if (notificationThrottle.shouldPublish(notifState)) {
                val notification = runCatching {
                    TransferNotificationBuilder.buildOngoingNotification(this, notifState)
                }.getOrElse { throwable ->
                    ShareLishDiagnostics.recordNonFatal(
                        category = DiagnosticCategory.SERVICE,
                        component = "ShareLishTransferService.notify",
                        throwable = throwable,
                        code = "FGS_NOTIF_BUILD_ERR"
                    )
                    buildSafePlaceholderNotification()
                }
                if (!foregroundPromoted) {
                    promoteToForegroundIfNeeded(notification)
                } else {
                    notifySafely(TransferNotificationPolicy.NOTIFICATION_ID_ONGOING, notification)
                }
            }
            return
        }

        // Terminal or Idle state reached
        val notifState = TransferNotificationState.fromSessionState(state)
        if (notifState != null && !notifState.isOngoing && sawActiveTransferInThisRun && !summaryPostedForCurrentRun) {
            summaryPostedForCurrentRun = true
            notificationThrottle.reset()
            notifySafely(
                TransferNotificationPolicy.NOTIFICATION_ID_SUMMARY,
                TransferNotificationBuilder.buildSummaryNotification(this, notifState)
            )
            stopServiceCleanly()
        } else if (state is TransferSessionState.Idle && sawActiveTransferInThisRun) {
            stopServiceCleanly()
        }
    }

    private fun handleCancelRequested(reason: String) {
        ShareLishDiagnostics.record(
            DiagnosticCategory.SERVICE,
            DiagnosticLevel.INFO,
            "CANCEL_REQUESTED",
            "Pembatalan transfer diminta."
        )
        serviceScope.launch {
            withTimeoutOrNull(TIMEOUT_CLEANUP_MS) {
                appContainer.transferRepository.cancelActiveTransfer(reason)
                appContainer.connectionRepository.cancelOrDisconnect()
            }
            if (!summaryPostedForCurrentRun) {
                summaryPostedForCurrentRun = true
                val state = appContainer.transferRepository.transferState.value
                val notifState = TransferNotificationState.fromSessionState(state)
                    ?: TransferNotificationState(
                        phaseKey = "cancelled",
                        title = "Transfer dibatalkan",
                        contentText = reason,
                        subText = null,
                        progressPercent = 0,
                        isIndeterminate = false,
                        isOngoing = false,
                        isSuccess = false,
                        canCancel = false
                    )
                notifySafely(
                    TransferNotificationPolicy.NOTIFICATION_ID_SUMMARY,
                    TransferNotificationBuilder.buildSummaryNotification(this@ShareLishTransferService, notifState)
                )
            }
            stopServiceCleanly()
        }
    }

    private fun handleSystemTimeout(startId: Int) {
        // Release foreground immediately on the callback thread for Android 15+ compliance.
        if (foregroundPromoted) {
            runCatching {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            }
            foregroundPromoted = false
        }
        observerJob?.cancel()
        observerJob = null
        networkObserverJob?.cancel()
        networkObserverJob = null
        appContainer.transferServiceController.markServiceRunning(false)

        val message = "Batas waktu layanan transfer latar belakang tercapai. Koneksi ditutup secara aman."
        notifySafely(
            TransferNotificationPolicy.NOTIFICATION_ID_SUMMARY,
            TransferNotificationBuilder.buildSummaryNotification(
                this@ShareLishTransferService,
                TransferNotificationState(
                    phaseKey = "timeout",
                    title = "Transfer terhenti (batas waktu)",
                    contentText = message,
                    subText = null,
                    progressPercent = 0,
                    isIndeterminate = false,
                    isOngoing = false,
                    isSuccess = false,
                    canCancel = false
                )
            )
        )
        serviceScope.launch {
            withTimeoutOrNull(TIMEOUT_CLEANUP_MS) {
                appContainer.transferRepository.cancelActiveTransfer(message)
                appContainer.connectionRepository.cancelOrDisconnect()
            }
            stopSelf(startId)
        }
    }

    private fun buildSafeInitialNotification(state: TransferSessionState): android.app.Notification {
        return runCatching {
            TransferNotificationState.fromSessionState(state)
                ?.takeIf { it.isOngoing }
                ?.let { TransferNotificationBuilder.buildOngoingNotification(this, it) }
                ?: TransferNotificationBuilder.buildPlaceholderNotification(this)
        }.getOrElse { throwable ->
            ShareLishDiagnostics.recordNonFatal(
                category = DiagnosticCategory.SERVICE,
                component = "ShareLishTransferService.initNotif",
                throwable = throwable,
                code = "FGS_INIT_NOTIF_ERR"
            )
            buildSafePlaceholderNotification()
        }
    }

    private fun buildSafePlaceholderNotification(): android.app.Notification {
        return runCatching {
            TransferNotificationBuilder.buildPlaceholderNotification(this)
        }.getOrElse {
            NotificationCompat.Builder(this, TransferNotificationPolicy.CHANNEL_ONGOING_ID)
                .setSmallIcon(R.drawable.ic_stat_sharelish)
                .setContentTitle("ShareLish")
                .setContentText("Menjaga sesi transfer aman…")
                .setOngoing(true)
                .setSilent(true)
                .build()
        }
    }

    private fun promoteToForegroundIfNeeded(notification: android.app.Notification) {
        val fgsType = TransferNotificationPolicy.foregroundServiceTypeForSdk(Build.VERSION.SDK_INT)
        runCatching {
            ServiceCompat.startForeground(
                this,
                TransferNotificationPolicy.NOTIFICATION_ID_ONGOING,
                notification,
                fgsType
            )
            foregroundPromoted = true
            appContainer.transferServiceController.markForegroundPromoted(true)
            ShareLishDiagnostics.record(
                DiagnosticCategory.SERVICE,
                DiagnosticLevel.OK,
                "FGS_PROMOTED",
                "Layanan foreground transfer aktif."
            )
        }.onFailure { throwable ->
            // Gracefully stop rather than crashing if OS denies foreground promotion
            foregroundPromoted = false
            appContainer.transferServiceController.markForegroundPromoted(false)
            ShareLishDiagnostics.recordNonFatal(
                category = DiagnosticCategory.SERVICE,
                component = "ShareLishTransferService.promote",
                throwable = throwable,
                code = "FGS_PROMOTE_DENIED"
            )
            stopServiceCleanly()
        }
    }

    private fun notifySafely(notificationId: Int, notification: android.app.Notification) {
        // Respects disabled notifications/channels or denied POST_NOTIFICATIONS without failing transfers.
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching {
            if (manager.areNotificationsEnabled()) {
                manager.notify(notificationId, notification)
            }
        }
    }

    private fun stopServiceCleanly() {
        observerJob?.cancel()
        observerJob = null
        networkObserverJob?.cancel()
        networkObserverJob = null
        if (foregroundPromoted) {
            runCatching {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            }
            foregroundPromoted = false
        }
        appContainer.transferServiceController.markServiceRunning(false)
        ShareLishDiagnostics.record(
            DiagnosticCategory.SERVICE,
            DiagnosticLevel.INFO,
            "FGS_STOP_CLEAN",
            "ShareLishTransferService berhenti dengan aman."
        )
        stopSelf()
    }

    companion object {
        const val ACTION_START_OR_SYNC = "com.example.sharelish.ACTION_START_OR_SYNC"
        const val ACTION_CANCEL_TRANSFER = TransferNotificationPolicy.ACTION_CANCEL_TRANSFER
        const val ACTION_STOP_IF_IDLE = "com.example.sharelish.ACTION_STOP_IF_IDLE"
        private const val TIMEOUT_CLEANUP_MS = 2_000L
    }
}

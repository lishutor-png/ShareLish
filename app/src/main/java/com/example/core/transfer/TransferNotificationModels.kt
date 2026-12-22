package com.example.core.transfer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import com.example.MainActivity
import com.example.R
import com.example.domain.model.TransferDirection

/**
 * Pure policy helpers for Android 8–16 foreground service and notification compliance.
 * Unit-testable without an Android device or emulator.
 */
object TransferNotificationPolicy {
    const val CHANNEL_ONGOING_ID = "sharelish_transfer_ongoing"
    const val CHANNEL_SUMMARY_ID = "sharelish_transfer_summary"
    const val NOTIFICATION_ID_ONGOING = 3101
    const val NOTIFICATION_ID_SUMMARY = 3102

    const val ACTION_CANCEL_TRANSFER = "com.example.sharelish.ACTION_CANCEL_TRANSFER"
    const val EXTRA_OPEN_TRANSFER = "com.example.sharelish.EXTRA_OPEN_TRANSFER"

    /**
     * ShareLish uses `dataSync` foreground service type because transfers run over a live,
     * interactive, local Wi-Fi mutual-TLS TCP socket owned directly by the app process.
     * `User-Initiated Data Transfer` jobs are suited for deferrable remote-server jobs via JobScheduler,
     * not live peer-to-peer local NSD/TLS sockets.
     */
    fun foregroundServiceTypeForSdk(sdkInt: Int): Int {
        return if (sdkInt >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
    }

    fun requiresNotificationRuntimePermission(sdkInt: Int): Boolean =
        sdkInt >= Build.VERSION_CODES.TIRAMISU

    fun supportsForegroundServiceTimeoutCallback(sdkInt: Int): Boolean =
        sdkInt >= Build.VERSION_CODES.VANILLA_ICE_CREAM // Android 15 / API 35+

    /**
     * Denying POST_NOTIFICATIONS on Android 13+ hides the visible notification drawer item,
     * but must NOT fail or abort the active encrypted transfer itself when the system allows execution.
     */
    fun canContinueTransferWithoutNotificationPermission(): Boolean = true
}

/**
 * Throttles notification progress updates so large multi-file streams do not spam NotificationManager.
 * Terminal states and file transitions bypass throttling immediately.
 */
class TransferNotificationThrottle(
    private val minIntervalMillis: Long = 350L,
    private val minPercentDelta: Int = 2,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private var lastUpdateMillis: Long = 0L
    private var lastPercent: Int = -1
    private var lastFileIndex: Int = -1
    private var lastPhase: String = ""

    fun shouldPublish(state: TransferNotificationState): Boolean {
        val now = clock()
        if (!state.isOngoing) {
            reset()
            return true
        }
        val phaseChanged = state.phaseKey != lastPhase
        val fileChanged = state.currentFileIndex != lastFileIndex
        val percentDelta = if (lastPercent < 0) 100 else kotlin.math.abs(state.progressPercent - lastPercent)
        val elapsed = now - lastUpdateMillis

        val shouldEmit = phaseChanged ||
            fileChanged ||
            state.progressPercent == 100 ||
            elapsed >= minIntervalMillis ||
            percentDelta >= minPercentDelta

        if (shouldEmit) {
            lastUpdateMillis = now
            lastPercent = state.progressPercent
            lastFileIndex = state.currentFileIndex
            lastPhase = state.phaseKey
        }
        return shouldEmit
    }

    fun reset() {
        lastUpdateMillis = 0L
        lastPercent = -1
        lastFileIndex = -1
        lastPhase = ""
    }
}

/**
 * Safe, sanitized notification projection derived strictly from actual [TransferSessionState].
 * Never contains IP addresses, ports, private keys, session tokens, or premature success claims.
 */
data class TransferNotificationState(
    val phaseKey: String,
    val title: String,
    val contentText: String,
    val subText: String?,
    val progressPercent: Int,
    val isIndeterminate: Boolean,
    val isOngoing: Boolean,
    val isSuccess: Boolean,
    val canCancel: Boolean,
    val currentFileIndex: Int = 0
) {
    companion object {
        fun fromSessionState(state: TransferSessionState): TransferNotificationState? = when (state) {
            is TransferSessionState.Idle -> null

            is TransferSessionState.PreparingManifest -> TransferNotificationState(
                phaseKey = "preparing",
                title = "ShareLish • Menyiapkan transfer",
                contentText = "Menyiapkan ${state.fileCount} file terenkripsi…",
                subText = null,
                progressPercent = 0,
                isIndeterminate = true,
                isOngoing = true,
                isSuccess = false,
                canCancel = true
            )

            is TransferSessionState.AwaitingManifestApproval -> {
                val peer = state.peerName.ifBlank { "perangkat lain" }
                val title = if (state.isIncoming) {
                    "ShareLish • Menunggu persetujuan Anda"
                } else {
                    "ShareLish • Menunggu $peer"
                }
                TransferNotificationState(
                    phaseKey = "awaiting_${state.isIncoming}",
                    title = title,
                    contentText = "${state.manifest.fileCount} file menunggu konfirmasi",
                    subText = peer,
                    progressPercent = 0,
                    isIndeterminate = true,
                    isOngoing = true,
                    isSuccess = false,
                    canCancel = true
                )
            }

            is TransferSessionState.Transferring -> {
                val p = state.progress
                val peer = p.peerName.ifBlank { "perangkat lain" }
                val action = if (p.direction == TransferDirection.SENT) "Mengirim ke" else "Menerima dari"
                val completed = p.files.count {
                    it.status == TransferFileStatus.VERIFIED_COMPLETED ||
                        it.status == TransferFileStatus.SKIPPED
                }
                val fileLabel = p.currentFileName.ifBlank { "Memproses file…" }
                TransferNotificationState(
                    phaseKey = "transferring_${p.direction}",
                    title = "$action $peer • ${p.overallPercent}%",
                    contentText = fileLabel,
                    subText = "$completed/${p.totalFileCount} file selesai",
                    progressPercent = p.overallPercent,
                    isIndeterminate = p.totalBytes <= 0L,
                    isOngoing = true,
                    isSuccess = false,
                    canCancel = true,
                    currentFileIndex = p.currentFileIndex
                )
            }

            is TransferSessionState.Verifying -> {
                val p = state.progress
                val peer = p.peerName.ifBlank { "perangkat lain" }
                val completed = p.files.count {
                    it.status == TransferFileStatus.VERIFIED_COMPLETED ||
                        it.status == TransferFileStatus.SKIPPED
                }
                // Never claim success until SHA-256 verification actually finishes!
                TransferNotificationState(
                    phaseKey = "verifying",
                    title = "Memverifikasi SHA-256 • $peer",
                    contentText = p.currentFileName.ifBlank { "Memastikan integritas file…" },
                    subText = "$completed/${p.totalFileCount} file terverifikasi",
                    progressPercent = p.overallPercent,
                    isIndeterminate = true,
                    isOngoing = true,
                    isSuccess = false,
                    canCancel = true,
                    currentFileIndex = p.currentFileIndex
                )
            }

            is TransferSessionState.Completed -> {
                val peer = state.peerName.ifBlank { "perangkat lain" }
                val verb = if (state.direction == TransferDirection.SENT) "terkirim ke" else "diterima dari"
                TransferNotificationState(
                    phaseKey = "completed",
                    title = "Transfer selesai & terverifikasi",
                    contentText = "${state.files.size} file $verb $peer (SHA-256 cocok)",
                    subText = null,
                    progressPercent = 100,
                    isIndeterminate = false,
                    isOngoing = false,
                    isSuccess = true,
                    canCancel = false
                )
            }

            is TransferSessionState.Cancelled -> {
                val peer = state.peerName.ifBlank { "perangkat lain" }
                TransferNotificationState(
                    phaseKey = "cancelled",
                    title = "Transfer dibatalkan",
                    contentText = "$peer • ${state.completedFileCount}/${state.totalFileCount} file selesai",
                    subText = null,
                    progressPercent = 0,
                    isIndeterminate = false,
                    isOngoing = false,
                    isSuccess = false,
                    canCancel = false
                )
            }

            is TransferSessionState.Rejected -> {
                val peer = state.peerName.ifBlank { "perangkat lain" }
                TransferNotificationState(
                    phaseKey = "rejected",
                    title = "Transfer ditolak",
                    contentText = "$peer • ${state.reason}",
                    subText = null,
                    progressPercent = 0,
                    isIndeterminate = false,
                    isOngoing = false,
                    isSuccess = false,
                    canCancel = false
                )
            }

            is TransferSessionState.Failed -> {
                val peer = state.peerName.ifBlank { "perangkat lain" }
                TransferNotificationState(
                    phaseKey = "failed",
                    title = "Transfer gagal",
                    contentText = "$peer • ${state.message}",
                    subText = null,
                    progressPercent = 0,
                    isIndeterminate = false,
                    isOngoing = false,
                    isSuccess = false,
                    canCancel = false
                )
            }
        }

        fun fromResumeState(state: ResumeSessionState): TransferNotificationState = when (state) {
            is ResumeSessionState.WaitingReconnect -> TransferNotificationState(
                phaseKey = "resume_waiting",
                title = "Menunggu koneksi ulang",
                contentText = "${state.peerName.ifBlank { "Perangkat lain" }} • ${state.verifiedPercent}% terverifikasi",
                subText = "Hubungkan kembali ke Wi-Fi lokal yang sama",
                progressPercent = state.verifiedPercent.coerceIn(0, 99),
                isIndeterminate = false,
                isOngoing = false,
                isSuccess = false,
                canCancel = false
            )

            is ResumeSessionState.CheckingFiles -> TransferNotificationState(
                phaseKey = "resume_checking",
                title = "Memeriksa file",
                contentText = "Memvalidasi file sebelum melanjutkan transfer…",
                subText = state.peerName.ifBlank { null },
                progressPercent = 0,
                isIndeterminate = true,
                isOngoing = true,
                isSuccess = false,
                canCancel = true
            )

            is ResumeSessionState.VerifyingChunks -> TransferNotificationState(
                phaseKey = "resume_verifying_chunks",
                title = "Memverifikasi bagian sebelumnya",
                contentText = "Memeriksa integritas chunk tersimpan…",
                subText = state.peerName.ifBlank { null },
                progressPercent = 0,
                isIndeterminate = true,
                isOngoing = true,
                isSuccess = false,
                canCancel = true
            )

            is ResumeSessionState.Resuming -> TransferNotificationState(
                phaseKey = "resume_active",
                title = "Melanjutkan transfer • ${state.verifiedPercent}%",
                contentText = state.currentFileName.ifBlank { "Melanjutkan bagian yang tersisa…" },
                subText = state.peerName.ifBlank { null },
                progressPercent = state.verifiedPercent.coerceIn(0, 99),
                isIndeterminate = state.totalBytes <= 0L,
                isOngoing = true,
                isSuccess = false,
                canCancel = true
            )

            is ResumeSessionState.VerifyingFinal -> TransferNotificationState(
                phaseKey = "resume_verifying_final",
                title = "Memverifikasi file akhir",
                contentText = "Memastikan SHA-256 ${state.currentFileName} cocok…",
                subText = state.peerName.ifBlank { null },
                progressPercent = 99,
                isIndeterminate = true,
                isOngoing = true,
                isSuccess = false,
                canCancel = false
            )

            is ResumeSessionState.Completed -> TransferNotificationState(
                phaseKey = "resume_completed",
                title = "Selesai",
                contentText = "${state.completedFileCount} file selesai & terverifikasi (SHA-256 cocok)",
                subText = null,
                progressPercent = 100,
                isIndeterminate = false,
                isOngoing = false,
                isSuccess = true,
                canCancel = false
            )

            is ResumeSessionState.Invalid -> TransferNotificationState(
                phaseKey = "resume_invalid",
                title = "Resume tidak valid",
                contentText = state.message,
                subText = null,
                progressPercent = 0,
                isIndeterminate = false,
                isOngoing = false,
                isSuccess = false,
                canCancel = false
            )

            is ResumeSessionState.Failed -> TransferNotificationState(
                phaseKey = "resume_failed",
                title = "Gagal",
                contentText = state.message,
                subText = null,
                progressPercent = 0,
                isIndeterminate = false,
                isOngoing = false,
                isSuccess = false,
                canCancel = false
            )

            is ResumeSessionState.Cancelled -> TransferNotificationState(
                phaseKey = "resume_cancelled",
                title = "Transfer dibatalkan",
                contentText = "Bagian terverifikasi dipertahankan sampai Anda menghapusnya.",
                subText = null,
                progressPercent = 0,
                isIndeterminate = false,
                isOngoing = false,
                isSuccess = false,
                canCancel = false
            )
        }
    }
}

/**
 * Helper to create notification channels and build ShareLish foreground & summary notifications.
 */
object TransferNotificationBuilder {

    fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return

        val ongoingChannel = NotificationChannel(
            TransferNotificationPolicy.CHANNEL_ONGOING_ID,
            context.getString(R.string.notif_channel_ongoing_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = context.getString(R.string.notif_channel_ongoing_desc)
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
        }

        val summaryChannel = NotificationChannel(
            TransferNotificationPolicy.CHANNEL_SUMMARY_ID,
            context.getString(R.string.notif_channel_summary_name),
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = context.getString(R.string.notif_channel_summary_desc)
            setShowBadge(true)
        }

        manager.createNotificationChannel(ongoingChannel)
        manager.createNotificationChannel(summaryChannel)
    }

    fun buildOngoingNotification(
        context: Context,
        state: TransferNotificationState
    ): Notification {
        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(TransferNotificationPolicy.EXTRA_OPEN_TRANSFER, true)
        }
        val openPendingIntent = PendingIntent.getActivity(
            context,
            101,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(context, TransferNotificationPolicy.CHANNEL_ONGOING_ID)
            .setSmallIcon(R.drawable.ic_stat_sharelish)
            .setContentTitle(state.title)
            .setContentText(state.contentText)
            .setSubText(state.subText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(openPendingIntent)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setProgress(100, state.progressPercent.coerceIn(0, 100), state.isIndeterminate)

        if (state.canCancel) {
            val cancelIntent = Intent(context, ShareLishTransferService::class.java).apply {
                action = TransferNotificationPolicy.ACTION_CANCEL_TRANSFER
            }
            val cancelPendingIntent = PendingIntent.getService(
                context,
                102,
                cancelIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(
                0,
                context.getString(R.string.notif_action_cancel_transfer),
                cancelPendingIntent
            )
        }

        return builder.build()
    }

    fun buildSummaryNotification(
        context: Context,
        state: TransferNotificationState
    ): Notification {
        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(TransferNotificationPolicy.EXTRA_OPEN_TRANSFER, true)
        }
        val openPendingIntent = PendingIntent.getActivity(
            context,
            103,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(context, TransferNotificationPolicy.CHANNEL_SUMMARY_ID)
            .setSmallIcon(R.drawable.ic_stat_sharelish)
            .setContentTitle(state.title)
            .setContentText(state.contentText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(state.contentText))
            .setAutoCancel(true)
            .setOngoing(false)
            .setCategory(
                if (state.isSuccess) NotificationCompat.CATEGORY_STATUS else NotificationCompat.CATEGORY_ERROR
            )
            .setContentIntent(openPendingIntent)
            .build()
    }

    fun buildPlaceholderNotification(context: Context): Notification {
        return buildOngoingNotification(
            context,
            TransferNotificationState(
                phaseKey = "starting",
                title = "ShareLish • Memulai transfer",
                contentText = "Menjaga koneksi terenkripsi tetap aktif…",
                subText = null,
                progressPercent = 0,
                isIndeterminate = true,
                isOngoing = true,
                isSuccess = false,
                canCancel = true
            )
        )
    }
}

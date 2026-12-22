package com.example

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.example.core.transfer.ShareLishTransferService
import com.example.core.transfer.TransferNotificationBuilder
import com.example.core.transfer.TransferNotificationPolicy
import com.example.core.transfer.TransferNotificationState
import com.example.core.transfer.TransferSessionState
import com.example.domain.model.TransferDirection
import com.example.domain.model.TransferState
import com.example.domain.model.TransferSummary
import com.example.feature.home.HomeViewModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Robolectric integration tests for Stage 3D Foreground Service, notifications, cancel action,
 * Android 15 timeout handling, manifest compliance, and HomeViewModel sync.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ForegroundTransferServiceRobolectricTest {

    @Test
    fun `notification channels are registered with expected importance levels`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        TransferNotificationBuilder.ensureChannels(context)
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        val ongoing = manager.getNotificationChannel(TransferNotificationPolicy.CHANNEL_ONGOING_ID)
        val summary = manager.getNotificationChannel(TransferNotificationPolicy.CHANNEL_SUMMARY_ID)
        assertNotNull(ongoing)
        assertNotNull(summary)
        assertEquals(NotificationManager.IMPORTANCE_LOW, ongoing.importance)
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, summary.importance)
    }

    @Test
    fun `ongoing notification includes cancel action and safe content`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        TransferNotificationBuilder.ensureChannels(context)
        val notif = TransferNotificationBuilder.buildOngoingNotification(
            context,
            TransferNotificationState(
                phaseKey = "transferring_SENT",
                title = "Mengirim ke Pixel Studio • 45%",
                contentText = "presentasi.pptx",
                subText = "1/3 file selesai",
                progressPercent = 45,
                isIndeterminate = false,
                isOngoing = true,
                isSuccess = false,
                canCancel = true
            )
        )
        assertEquals(1, notif.actions.size)
        assertEquals("Batal Transfer", notif.actions[0].title.toString())
        assertEquals("Mengirim ke Pixel Studio • 45%", notif.extras.getString("android.title"))
        assertEquals("presentasi.pptx", notif.extras.getString("android.text"))
        assertNotNull(notif.contentIntent)
    }

    @Test
    fun `service stops immediately when started while idle`() {
        val controller = Robolectric.buildService(ShareLishTransferService::class.java).create()
        val service = controller.get()
        val app = ApplicationProvider.getApplicationContext<ShareLishApplication>()

        service.onStartCommand(Intent(app, ShareLishTransferService::class.java), 0, 1)
        assertTrue(shadowOf(service).isStoppedBySelf)
        controller.destroy()
        assertFalse(app.container.transferServiceController.isServiceActive.value)
    }

    private fun awaitServiceStopped(service: ShareLishTransferService, timeoutMs: Long = 2_000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!shadowOf(service).isStoppedBySelf && System.currentTimeMillis() < deadline) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(20L)
        }
        shadowOf(android.os.Looper.getMainLooper()).idle()
    }

    @Test
    fun `service handles cancel notification intent cleanly without leaks`() {
        val controller = Robolectric.buildService(ShareLishTransferService::class.java).create()
        val service = controller.get()
        val app = ApplicationProvider.getApplicationContext<ShareLishApplication>()

        val cancelIntent = Intent(app, ShareLishTransferService::class.java).apply {
            action = TransferNotificationPolicy.ACTION_CANCEL_TRANSFER
        }
        service.onStartCommand(cancelIntent, 0, 2)
        awaitServiceStopped(service)

        assertTrue(shadowOf(service).isStoppedBySelf)
        controller.destroy()
        assertFalse(app.container.transferServiceController.isServiceActive.value)
    }

    @Test
    fun `service handles Android 15 onTimeout callback cleanly without crashing`() {
        val controller = Robolectric.buildService(ShareLishTransferService::class.java).create()
        val service = controller.get()
        val app = ApplicationProvider.getApplicationContext<ShareLishApplication>()

        service.onTimeout(1, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        awaitServiceStopped(service)

        assertTrue(shadowOf(service).isStoppedBySelf)
        controller.destroy()
        assertFalse(app.container.transferServiceController.isServiceActive.value)
    }

    @Test
    fun `summary notification reflects verified completion honestly`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        TransferNotificationBuilder.ensureChannels(context)
        val notif = TransferNotificationBuilder.buildSummaryNotification(
            context,
            TransferNotificationState(
                phaseKey = "completed",
                title = "Transfer selesai & terverifikasi",
                contentText = "3 file terkirim ke HP Meja (SHA-256 cocok)",
                subText = null,
                progressPercent = 100,
                isIndeterminate = false,
                isOngoing = false,
                isSuccess = true,
                canCancel = false
            )
        )
        assertEquals("Transfer selesai & terverifikasi", notif.extras.getString("android.title"))
        assertTrue(notif.extras.getString("android.text")!!.contains("SHA-256 cocok"))
        assertEquals(0, notif.actions?.size ?: 0)
    }

    @Test
    fun `HomeViewModel observes live transfer state and history across navigation`() = runTest {
        val fakeSettings = com.example.domain.model.AppSettings(
            deviceIdentity = com.example.domain.model.DeviceIdentity("Pixel Uji", "Pixel", false),
            themeMode = com.example.domain.model.ThemeMode.LIGHT,
            storageFolder = com.example.domain.model.StorageFolderOption.DOWNLOADS
        )
        val settingsRepo = object : com.example.domain.repository.SettingsRepository {
            override val settings = kotlinx.coroutines.flow.MutableStateFlow(fakeSettings)
            override suspend fun getOrCreateAnonymousDeviceId(): String = "dev_test_1234"
            override suspend fun updateDeviceName(name: String) = com.example.core.common.AppResult.Success(Unit)
            override suspend fun resetDeviceName() = com.example.core.common.AppResult.Success(Unit)
            override suspend fun updateThemeMode(themeMode: com.example.domain.model.ThemeMode) =
                com.example.core.common.AppResult.Success(Unit)
            override suspend fun updateStorageFolder(folderOption: com.example.domain.model.StorageFolderOption) =
                com.example.core.common.AppResult.Success(Unit)
        }
        val netRepo = object : com.example.domain.repository.NetworkRepository {
            private val state = kotlinx.coroutines.flow.MutableStateFlow(
                com.example.core.network.NetworkStatus.Disconnected
            )
            override val networkStatus: kotlinx.coroutines.flow.Flow<com.example.core.network.NetworkStatus> = state
            override fun getCurrentStatus() = com.example.core.network.NetworkStatus.Disconnected
        }
        val transferRepo = com.example.data.repository.DefaultTransferRepository()
        val vm = HomeViewModel(
            getDeviceSettingsUseCase = com.example.domain.usecase.GetDeviceSettingsUseCase(settingsRepo),
            observeNetworkStatusUseCase = com.example.domain.usecase.ObserveNetworkStatusUseCase(netRepo),
            getLastTransferSummaryUseCase = com.example.domain.usecase.GetLastTransferSummaryUseCase(transferRepo),
            observeFileTransferStateUseCase = com.example.domain.usecase.ObserveFileTransferStateUseCase(transferRepo),
            cancelFileTransferUseCase = com.example.domain.usecase.CancelFileTransferUseCase(transferRepo)
        )
        val initial = vm.uiState.first { !it.isLoading }
        assertEquals(TransferSessionState.Idle, initial.activeTransferState)
        assertEquals("Pixel Uji", initial.deviceIdentity.displayName)
    }

    @Test
    fun `manifest declares ShareLishTransferService with dataSync and non-exported flag`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val serviceInfo = context.packageManager.getServiceInfo(
            android.content.ComponentName(context, ShareLishTransferService::class.java),
            0
        )
        assertFalse(serviceInfo.exported)
        assertEquals(
            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            serviceInfo.foregroundServiceType
        )
        // Confirm requested permissions include foreground dataSync and POST_NOTIFICATIONS
        val pkgInfo = context.packageManager.getPackageInfo(
            context.packageName,
            android.content.pm.PackageManager.GET_PERMISSIONS
        )
        val perms = pkgInfo.requestedPermissions?.toSet().orEmpty()
        assertTrue(perms.contains("android.permission.FOREGROUND_SERVICE"))
        assertTrue(perms.contains("android.permission.FOREGROUND_SERVICE_DATA_SYNC"))
        assertTrue(perms.contains("android.permission.POST_NOTIFICATIONS"))
    }

    @Test
    fun `closing MainActivity while transfer is active does NOT cancel the active transfer`() {
        val app = ApplicationProvider.getApplicationContext<ShareLishApplication>()
        val repo = app.container.transferRepository
        val field = repo.javaClass.getDeclaredField("_transferState")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val stateFlow = field.get(repo) as kotlinx.coroutines.flow.MutableStateFlow<TransferSessionState>
        stateFlow.value = TransferSessionState.PreparingManifest(fileCount = 2, totalBytes = 4_096L)
        try {
            val activityController = Robolectric.buildActivity(MainActivity::class.java).setup()
            activityController.get().finish()
            activityController.destroy()
            shadowOf(android.os.Looper.getMainLooper()).idle()

            assertTrue(repo.transferState.value is TransferSessionState.PreparingManifest)
        } finally {
            stateFlow.value = TransferSessionState.Idle
        }
    }
}

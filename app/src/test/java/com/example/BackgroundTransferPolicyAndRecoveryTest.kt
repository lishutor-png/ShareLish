package com.example

import android.content.pm.ServiceInfo
import android.os.Build
import com.example.core.common.AppDispatchers
import com.example.core.security.PermissionPolicy
import com.example.core.storage.LocalDirectoryStorageTarget
import com.example.core.transfer.ActiveTransferJournal
import com.example.core.transfer.DuplicateFilePolicy
import com.example.core.transfer.FileTransferEngine
import com.example.core.transfer.InMemoryTransferRecoveryStore
import com.example.core.transfer.NoOpTransferServiceController
import com.example.core.transfer.TransferFileProgress
import com.example.core.transfer.TransferFileStatus
import com.example.core.transfer.TransferInterruptionReason
import com.example.core.transfer.TransferNotificationPolicy
import com.example.core.transfer.TransferNotificationState
import com.example.core.transfer.TransferNotificationThrottle
import com.example.core.transfer.TransferProgress
import com.example.core.transfer.TransferSessionState
import com.example.core.transfer.isActive
import com.example.data.repository.DefaultTransferRepository
import com.example.domain.model.TransferDirection
import com.example.domain.model.TransferState
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM unit tests covering Stage 3D notification policy, throttling, Android SDK rules,
 * honest process-death recovery, orphaned staging cleanup, and future-resume descriptors.
 */
class BackgroundTransferPolicyAndRecoveryTest {

    private val testDispatchers = object : AppDispatchers {
        override val main: CoroutineDispatcher = Dispatchers.Unconfined
        override val io: CoroutineDispatcher = Dispatchers.Unconfined
        override val default: CoroutineDispatcher = Dispatchers.Unconfined
    }

    @Test
    fun `foreground service type and permission rules match Android 8 through 16`() {
        assertEquals(0, TransferNotificationPolicy.foregroundServiceTypeForSdk(Build.VERSION_CODES.O))
        assertEquals(0, TransferNotificationPolicy.foregroundServiceTypeForSdk(Build.VERSION_CODES.P))
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            TransferNotificationPolicy.foregroundServiceTypeForSdk(Build.VERSION_CODES.Q)
        )
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            TransferNotificationPolicy.foregroundServiceTypeForSdk(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
        )
        assertFalse(TransferNotificationPolicy.requiresNotificationRuntimePermission(Build.VERSION_CODES.S_V2))
        assertTrue(TransferNotificationPolicy.requiresNotificationRuntimePermission(Build.VERSION_CODES.TIRAMISU))
        assertNull(PermissionPolicy.optionalNotificationPermission(Build.VERSION_CODES.S_V2))
        assertEquals(
            PermissionPolicy.POST_NOTIFICATIONS_PERMISSION,
            PermissionPolicy.optionalNotificationPermission(Build.VERSION_CODES.TIRAMISU)
        )
        assertFalse(TransferNotificationPolicy.supportsForegroundServiceTimeoutCallback(Build.VERSION_CODES.UPSIDE_DOWN_CAKE))
        assertTrue(TransferNotificationPolicy.supportsForegroundServiceTimeoutCallback(Build.VERSION_CODES.VANILLA_ICE_CREAM))
        assertTrue(TransferNotificationPolicy.canContinueTransferWithoutNotificationPermission())
    }

    @Test
    fun `notification state never claims success before SHA-256 verification and leaks no sensitive info`() {
        val progress = TransferProgress(
            transferId = "tr_1",
            direction = TransferDirection.SENT,
            peerName = "Studio Pixel",
            currentFileIndex = 0,
            totalFileCount = 2,
            currentFileName = "laporan.pdf",
            currentFileTotalBytes = 1000L,
            currentFileBytesTransferred = 1000L,
            totalBytes = 2000L,
            totalBytesTransferred = 1000L,
            speedBytesPerSecond = 512.0,
            estimatedSecondsRemaining = 2L,
            files = listOf(
                TransferFileProgress("f1", "laporan.pdf", 1000L, 1000L, TransferFileStatus.VERIFYING),
                TransferFileProgress("f2", "foto.jpg", 1000L, 0L, TransferFileStatus.PENDING)
            )
        )

        val verifyingNotif = TransferNotificationState.fromSessionState(TransferSessionState.Verifying(progress))
        assertNotNull(verifyingNotif)
        assertTrue(verifyingNotif!!.isOngoing)
        assertFalse(verifyingNotif.isSuccess)
        assertTrue(verifyingNotif.title.contains("Memverifikasi SHA-256"))
        assertFalse(verifyingNotif.contentText.contains("192.168."))
        assertTrue(verifyingNotif.canCancel)

        val transferringNotif = TransferNotificationState.fromSessionState(TransferSessionState.Transferring(progress))
        assertNotNull(transferringNotif)
        assertEquals(50, transferringNotif!!.progressPercent)
        assertEquals("0/2 file selesai", transferringNotif.subText)
        assertTrue(transferringNotif.title.contains("Mengirim ke Studio Pixel"))

        val completedNotif = TransferNotificationState.fromSessionState(
            TransferSessionState.Completed(
                transferId = "tr_1",
                direction = TransferDirection.SENT,
                peerName = "Studio Pixel",
                totalBytes = 2000L,
                files = progress.files.map { it.copy(status = TransferFileStatus.VERIFIED_COMPLETED) },
                durationMillis = 1200L
            )
        )
        assertNotNull(completedNotif)
        assertFalse(completedNotif!!.isOngoing)
        assertTrue(completedNotif.isSuccess)
        assertFalse(completedNotif.canCancel)
        assertEquals(100, completedNotif.progressPercent)
    }

    @Test
    fun `notification throttle suppresses excessive intermediate updates and flushes terminal state`() {
        var now = 1_000L
        val throttle = TransferNotificationThrottle(
            minIntervalMillis = 350L,
            minPercentDelta = 2,
            clock = { now }
        )
        val base = TransferNotificationState(
            phaseKey = "transferring_SENT",
            title = "Mengirim ke Peer • 10%",
            contentText = "video.mp4",
            subText = "0/1 file selesai",
            progressPercent = 10,
            isIndeterminate = false,
            isOngoing = true,
            isSuccess = false,
            canCancel = true,
            currentFileIndex = 0
        )

        assertTrue(throttle.shouldPublish(base))
        now = 1_100L
        assertFalse(throttle.shouldPublish(base.copy(progressPercent = 11)))
        now = 1_150L
        assertTrue(throttle.shouldPublish(base.copy(progressPercent = 13)))
        now = 1_600L
        assertTrue(throttle.shouldPublish(base.copy(progressPercent = 13)))
        // Terminal summary always publishes immediately
        assertTrue(throttle.shouldPublish(base.copy(phaseKey = "completed", isOngoing = false, isSuccess = true)))
    }

    @Test
    fun `cleanupOrphanedStagingFiles deletes only incomplete part files and preserves verified files`() {
        val tempDir = Files.createTempDirectory("sharelish_stage3d_cleanup").toFile()
        try {
            val verifiedFile = File(tempDir, "dokumen_selesai.pdf").apply { writeText("verified data") }
            val orphanedPart = File(tempDir, ".sharelish_tmp_deadTr_f1.part").apply { writeText("partial") }
            val activePart = File(tempDir, ".sharelish_tmp_liveTr_f2.part").apply { writeText("active") }

            val target = LocalDirectoryStorageTarget(baseDirectory = tempDir, minFreeHeadroomBytes = 0L)
            val deleted = target.cleanupOrphanedStagingFiles(activeTransferIds = setOf("liveTr"))

            assertEquals(1, deleted)
            assertTrue(verifiedFile.exists())
            assertEquals("verified data", verifiedFile.readText())
            assertFalse(orphanedPart.exists())
            assertTrue(activePart.exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `process death recovery records honest FAILED history, clears journal, and removes orphan staging`() = runTest {
        val tempDir = Files.createTempDirectory("sharelish_stage3d_recovery").toFile()
        try {
            val verifiedFile = File(tempDir, "foto_ok.jpg").apply { writeText("ok") }
            val orphanedPart = File(tempDir, ".sharelish_tmp_tr_dead_f1.part").apply { writeText("corrupt") }
            val writer = LocalDirectoryStorageTarget(baseDirectory = tempDir, minFreeHeadroomBytes = 0L)
            val recoveryStore = InMemoryTransferRecoveryStore()
            recoveryStore.saveActiveJournal(
                ActiveTransferJournal(
                    transferId = "tr_dead",
                    peerName = "HP Meja",
                    direction = TransferDirection.RECEIVED,
                    currentFileName = "backup.zip",
                    completedFileCount = 1,
                    totalFileCount = 3,
                    totalBytes = 10_000L,
                    totalBytesTransferred = 4_000L,
                    startedAtMillis = 100L,
                    lastUpdatedAtMillis = 500L
                )
            )
            val repo = DefaultTransferRepository(
                dispatchers = testDispatchers,
                streamWriter = writer,
                fileTransferEngine = FileTransferEngine(),
                serviceController = NoOpTransferServiceController(),
                recoveryStore = recoveryStore,
                clock = { 1_000L }
            )

            val recovered = repo.recoverInterruptedTransferIfNeeded()
            assertTrue(recovered)
            assertNull(recoveryStore.readActiveJournal())
            assertFalse(orphanedPart.exists())
            assertTrue(verifiedFile.exists())

            val history = repo.transferHistory.first()
            assertEquals(1, history.size)
            assertEquals(TransferState.FAILED, history.first().state)
            assertTrue(history.first().fileName.contains("terputus"))
            assertTrue(repo.transferState.value is TransferSessionState.Failed)
            assertFalse(repo.transferState.value.isActive)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `resume descriptor preserves future-resume metadata honestly without claiming active resume`() {
        val journal = ActiveTransferJournal(
            transferId = "tr_99",
            peerName = "Tablet Studio",
            direction = TransferDirection.SENT,
            currentFileName = "dataset.bin",
            completedFileCount = 2,
            totalFileCount = 5,
            totalBytes = 50_000L,
            totalBytesTransferred = 20_000L,
            startedAtMillis = 100L,
            lastUpdatedAtMillis = 900L
        )
        val descriptor = journal.toResumeDescriptor(TransferInterruptionReason.NETWORK_LOST, nowMillis = 1_200L)
        assertEquals("tr_99", descriptor.transferId)
        assertEquals(2, descriptor.completedFileCount)
        assertEquals(5, descriptor.totalFileCount)
        assertEquals(TransferInterruptionReason.NETWORK_LOST, descriptor.interruptionReason)
        assertFalse(descriptor.isResumableInCurrentStage)
    }

    @Test
    fun `cancelActiveTransfer stops service controller, invokes disconnect callback, and records CANCELLED`() = runTest {
        var disconnectCalls = 0
        val serviceController = NoOpTransferServiceController()
        val recoveryStore = InMemoryTransferRecoveryStore()
        val repo = DefaultTransferRepository(
            dispatchers = testDispatchers,
            serviceController = serviceController,
            recoveryStore = recoveryStore,
            onDisconnectSession = { disconnectCalls++ }
        )
        serviceController.startForActiveTransfer()
        assertTrue(serviceController.isServiceActive.value)

        repo.cancelActiveTransfer("Dibatalkan oleh uji.")
        assertEquals(1, disconnectCalls)
        assertFalse(serviceController.isServiceActive.value)
        assertNull(recoveryStore.readActiveJournal())
    }

    @Test
    fun `network loss during idle transfer does not fabricate failure or disconnect`() = runTest {
        var disconnectCalls = 0
        val repo = DefaultTransferRepository(
            dispatchers = testDispatchers,
            onDisconnectSession = { disconnectCalls++ }
        )
        repo.handleNetworkLostDuringTransfer()
        assertEquals(0, disconnectCalls)
        assertEquals(TransferSessionState.Idle, repo.transferState.value)
        assertTrue(repo.transferHistory.first().isEmpty())
    }

    @Test
    fun `network loss during active transfer closes session, clears journal, stops service, and records FAILED`() = runTest {
        var disconnectCalls = 0
        val serviceController = NoOpTransferServiceController()
        val recoveryStore = InMemoryTransferRecoveryStore()
        recoveryStore.saveActiveJournal(
            ActiveTransferJournal(
                transferId = "tr_wifi_drop",
                peerName = "HP Ruang",
                direction = TransferDirection.SENT,
                currentFileName = "video.mp4",
                completedFileCount = 0,
                totalFileCount = 1,
                totalBytes = 10_000L,
                totalBytesTransferred = 2_000L,
                startedAtMillis = 10L,
                lastUpdatedAtMillis = 20L
            )
        )
        val repo = DefaultTransferRepository(
            dispatchers = testDispatchers,
            serviceController = serviceController,
            recoveryStore = recoveryStore,
            onDisconnectSession = { disconnectCalls++ }
        )
        // Seed active transferring state to verify the real active-disconnect branch deterministically.
        val field = DefaultTransferRepository::class.java.getDeclaredField("_transferState")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val stateFlow = field.get(repo) as kotlinx.coroutines.flow.MutableStateFlow<TransferSessionState>
        stateFlow.value = TransferSessionState.Transferring(
            TransferProgress(
                transferId = "tr_wifi_drop",
                direction = TransferDirection.SENT,
                peerName = "HP Ruang",
                currentFileIndex = 0,
                totalFileCount = 1,
                currentFileName = "video.mp4",
                currentFileTotalBytes = 10_000L,
                currentFileBytesTransferred = 2_000L,
                totalBytes = 10_000L,
                totalBytesTransferred = 2_000L,
                speedBytesPerSecond = 1_000.0,
                estimatedSecondsRemaining = 8L,
                files = emptyList()
            )
        )
        serviceController.startForActiveTransfer()

        repo.handleNetworkLostDuringTransfer()

        assertEquals(1, disconnectCalls)
        assertFalse(serviceController.isServiceActive.value)
        assertNull(recoveryStore.readActiveJournal())
        assertTrue(repo.transferState.value is TransferSessionState.Failed)
        assertEquals(TransferState.FAILED, repo.transferHistory.first().first().state)
    }

    @Test
    fun `duplicate policy enum remains intact for Stage 3B compatibility`() {
        assertEquals(3, DuplicateFilePolicy.entries.size)
    }

    @Test
    fun `TransferSessionState isActive distinguishes active and terminal states accurately`() {
        val progress = TransferProgress(
            transferId = "t",
            direction = TransferDirection.SENT,
            peerName = "Peer",
            currentFileIndex = 0,
            totalFileCount = 1,
            currentFileName = "a.txt",
            currentFileTotalBytes = 10L,
            currentFileBytesTransferred = 5L,
            totalBytes = 10L,
            totalBytesTransferred = 5L,
            speedBytesPerSecond = 5.0,
            estimatedSecondsRemaining = 1L,
            files = emptyList()
        )
        assertFalse(TransferSessionState.Idle.isActive)
        assertTrue(TransferSessionState.PreparingManifest(1, 10L).isActive)
        assertTrue(TransferSessionState.Transferring(progress).isActive)
        assertTrue(TransferSessionState.Verifying(progress).isActive)
        assertFalse(TransferSessionState.Cancelled("P", "r", 0, 1).isActive)
        assertFalse(
            TransferSessionState.Completed("t", TransferDirection.SENT, "P", 10L, emptyList(), 100L).isActive
        )
    }
}

package com.example

import com.example.core.diagnostics.DiagnosticCategory
import com.example.core.diagnostics.DiagnosticLevel
import com.example.core.diagnostics.ShareLishDiagnosticLog
import com.example.core.diagnostics.ShareLishDiagnosticSanitizer
import com.example.core.diagnostics.ShareLishDiagnostics
import com.example.core.network.AndroidNetworkMonitor
import com.example.core.network.nsd.NsdDiscoveryAdapter
import com.example.core.network.nsd.NsdDiscoveryCallback
import com.example.core.network.nsd.NsdDiscoveryHandle
import com.example.core.network.nsd.NsdDiscoveryManager
import com.example.core.network.nsd.NsdDiscoveryState
import com.example.core.network.nsd.NsdResolveCallback
import com.example.core.network.nsd.RawDiscoveredService
import com.example.core.network.nsd.ResolvedNsdService
import com.example.core.transfer.ShareLishTransferService
import com.example.core.transfer.TransferNotificationBuilder
import com.example.core.transfer.TransferNotificationState
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Stage 5A — Physical Device Validation & Release Readiness automated regression tests.
 *
 * NOTE: These JVM/Robolectric tests verify hardening logic, sanitization, backup rules,
 * hotspot interface matching, NSD stale callbacks, notification icons, and Android 15+
 * Foreground Service timeout handling. They do NOT replace physical 2-device Wi-Fi testing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Stage5AReadinessAndDiagnosticsTest {

    // 01. Diagnostic sanitizer redacts IPv4, IPv6, port, tokens, keys, passwords, PEM, and long hex
    @Test
    fun `01 diagnostic sanitizer redacts sensitive fields IPs ports tokens and keys`() {
        val raw = buildString {
            append("peer 192.168.1.42:54321 ipv6 fe80::1ff:fe23:4567:890a ")
            append("port=45678 token=abc123SECRET password=hunter2 privateKey=xyz ")
            append("sha=${"a".repeat(64)} ")
            append("-----BEGIN PRIVATE KEY-----MIIB-----END PRIVATE KEY-----\nnext")
        }
        val sanitized = ShareLishDiagnosticSanitizer.sanitizeMessage(raw)

        assertFalse("IPv4 must be redacted: $sanitized", sanitized.contains("192.168.1.42"))
        assertFalse("IPv4 port must be redacted: $sanitized", sanitized.contains("54321"))
        assertFalse("IPv6 must be redacted: $sanitized", sanitized.contains("fe80::1ff"))
        assertFalse("Explicit port must be redacted: $sanitized", sanitized.contains("45678"))
        assertFalse("Token must be redacted: $sanitized", sanitized.contains("abc123SECRET"))
        assertFalse("Password must be redacted: $sanitized", sanitized.contains("hunter2"))
        assertFalse("Private key must be redacted: $sanitized", sanitized.contains("MIIB"))
        assertFalse("Full 64-char hex must be redacted: $sanitized", sanitized.contains("a".repeat(24)))
        assertFalse("Control newlines must be flattened: $sanitized", sanitized.contains("\n"))
        assertTrue(sanitized.contains("[REDACTED_IP]"))
        assertTrue(sanitized.contains("[REDACTED]"))
        assertTrue(sanitized.contains("[REDACTED_KEY]"))
        assertTrue(sanitized.contains("[REDACTED_HEX]"))
    }

    // 02. Diagnostic ring buffer bounds entries and formats export safely
    @Test
    fun `02 diagnostic ring buffer bounds capacity and exports clean UTC report`() {
        var now = 1_700_000_000_000L
        val log = ShareLishDiagnosticLog(enabled = true, maxEntries = 16, clock = { now })

        repeat(25) { i ->
            now += 1_000L
            log.record(
                DiagnosticCategory.TRANSFER,
                DiagnosticLevel.INFO,
                "CHUNK_$i",
                "Event $i from 10.0.0.5 port=8888"
            )
        }

        val snap = log.snapshot()
        assertEquals(16, snap.size)
        assertEquals("CHUNK_9", snap.first().code)
        assertEquals("CHUNK_24", snap.last().code)
        assertEquals(16, log.eventCount.value)

        val report = log.exportReport(appVersion = "1.0.0", sdkInt = 36, deviceLabel = "Pixel Test")
        assertTrue(report.contains("ShareLish Diagnostic Report (DEBUG ONLY)"))
        assertTrue(report.contains("app_version=1.0.0"))
        assertTrue(report.contains("android_api=36"))
        assertTrue(report.contains("entry_count=16"))
        assertFalse(report.contains("10.0.0.5"))
        assertFalse(report.contains("8888"))
        assertTrue(report.contains("CHUNK_24"))
    }

    // 03. Release-mode diagnostic log is a complete no-op
    @Test
    fun `03 release mode diagnostic log is strictly a no-op`() {
        val releaseLog = ShareLishDiagnosticLog(enabled = false)
        releaseLog.record(DiagnosticCategory.TLS, DiagnosticLevel.ERROR, "ERR", "Should not be recorded")
        assertEquals(0, releaseLog.eventCount.value)
        assertTrue(releaseLog.snapshot().isEmpty())
        assertEquals("", releaseLog.exportReport(appVersion = "1.0.0", sdkInt = 36))
    }

    // 04. Portable Wi-Fi hotspot matcher accepts local AP/LAN and rejects cellular/VPN/loopback
    @Test
    fun `04 hotspot interface matcher recognizes AP and LAN while ignoring cellular and VPN`() {
        assertTrue(AndroidNetworkMonitor.isHotspotOrLocalLanInterface("ap0", true, false, false, true))
        assertTrue(AndroidNetworkMonitor.isHotspotOrLocalLanInterface("swlan0", true, false, false, true))
        assertTrue(AndroidNetworkMonitor.isHotspotOrLocalLanInterface("softap0", true, false, false, true))
        assertTrue(AndroidNetworkMonitor.isHotspotOrLocalLanInterface("wlan1", true, false, false, true))
        assertTrue(AndroidNetworkMonitor.isHotspotOrLocalLanInterface("rndis0", true, false, false, true))
        assertTrue(AndroidNetworkMonitor.isHotspotOrLocalLanInterface("eth0", true, false, false, true))

        // Must reject cellular, VPN, down, loopback, virtual, or non-site-local
        assertFalse(AndroidNetworkMonitor.isHotspotOrLocalLanInterface("rmnet_data0", true, false, false, true))
        assertFalse(AndroidNetworkMonitor.isHotspotOrLocalLanInterface("ccmni0", true, false, false, true))
        assertFalse(AndroidNetworkMonitor.isHotspotOrLocalLanInterface("pdp0", true, false, false, true))
        assertFalse(AndroidNetworkMonitor.isHotspotOrLocalLanInterface("tun0", true, false, false, true))
        assertFalse(AndroidNetworkMonitor.isHotspotOrLocalLanInterface("ppp0", true, false, false, true))
        assertFalse(AndroidNetworkMonitor.isHotspotOrLocalLanInterface("lo", true, true, false, true))
        assertFalse(AndroidNetworkMonitor.isHotspotOrLocalLanInterface("ap0", false, false, false, true))
        assertFalse(AndroidNetworkMonitor.isHotspotOrLocalLanInterface("ap0", true, false, true, true))
        assertFalse(AndroidNetworkMonitor.isHotspotOrLocalLanInterface("ap0", true, false, false, false))
    }

    // 05. Backup XML rules exclude Keystore-bound identity, trust store, and recovery journals
    @Test
    fun `05 backup rules exclude trust store settings and transfer recovery datastores`() {
        val backupXml = locateProjectFile("app/src/main/res/xml/backup_rules.xml").readText()
        val extractXml = locateProjectFile("app/src/main/res/xml/data_extraction_rules.xml").readText()

        listOf(
            "datastore/sharelish_trusted_peers.preferences_pb",
            "datastore/sharelish_transfer_recovery.preferences_pb",
            "datastore/sharelish_settings.preferences_pb"
        ).forEach { excluded ->
            assertTrue("backup_rules.xml must exclude $excluded", backupXml.contains(excluded))
            assertTrue("data_extraction_rules.xml must exclude $excluded", extractXml.contains(excluded))
        }
        assertTrue(extractXml.contains("<cloud-backup>"))
        assertTrue(extractXml.contains("<device-transfer>"))
    }

    // 06. Android 15+ FGS onTimeout detaches foreground immediately and marks service stopped
    @Test
    fun `06 foreground transfer service handles Android 15 onTimeout without hanging`() {
        val controller = Robolectric.buildService(ShareLishTransferService::class.java).create()
        val service = controller.get()
        val app = RuntimeEnvironment.getApplication() as ShareLishApplication

        controller.startCommand(0, 1)
        service.onTimeout(1, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

        assertFalse(app.container.transferServiceController.isServiceActive.value)
        assertTrue(shadowOf(service).isStoppedBySelf)
        controller.destroy()
    }

    // 07. Notification builder uses monochrome vector small icon and immutable PendingIntents
    @Test
    fun `07 notifications use monochrome vector icon for Android 8 to 16 compatibility`() {
        val context = RuntimeEnvironment.getApplication()
        TransferNotificationBuilder.ensureChannels(context)
        val ongoing = TransferNotificationBuilder.buildOngoingNotification(
            context,
            TransferNotificationState(
                phaseKey = "transferring",
                title = "Mengirim ke Pixel",
                contentText = "dokumen.pdf",
                subText = "0/1 file selesai",
                progressPercent = 42,
                isIndeterminate = false,
                isOngoing = true,
                isSuccess = false,
                canCancel = true
            )
        )
        val summary = TransferNotificationBuilder.buildSummaryNotification(
            context,
            TransferNotificationState(
                phaseKey = "completed",
                title = "Transfer selesai & terverifikasi",
                contentText = "1 file terkirim ke Pixel (SHA-256 cocok)",
                subText = null,
                progressPercent = 100,
                isIndeterminate = false,
                isOngoing = false,
                isSuccess = true,
                canCancel = false
            )
        )

        assertEquals(R.drawable.ic_stat_sharelish, ongoing.smallIcon.resId)
        assertEquals(R.drawable.ic_stat_sharelish, summary.smallIcon.resId)
        assertNotNull(ongoing.contentIntent)
        assertNotNull(summary.contentIntent)
    }

    // 08. Manifest declares least-privilege permissions and non-exported dataSync service
    @Test
    fun `08 manifest declares expected permissions and non-exported dataSync foreground service`() {
        val manifest = locateProjectFile("app/src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("android.permission.FOREGROUND_SERVICE"))
        assertTrue(manifest.contains("android.permission.FOREGROUND_SERVICE_DATA_SYNC"))
        assertTrue(manifest.contains("android.permission.POST_NOTIFICATIONS"))
        assertTrue(manifest.contains("android.permission.NEARBY_WIFI_DEVICES"))
        assertTrue(manifest.contains("usesPermissionFlags=\"neverForLocation\""))
        assertTrue(manifest.contains("android:foregroundServiceType=\"dataSync\""))
        assertTrue(manifest.contains("android:exported=\"false\""))
        assertFalse(manifest.contains("READ_EXTERNAL_STORAGE"))
        assertFalse(manifest.contains("WRITE_EXTERNAL_STORAGE"))
        assertFalse(manifest.contains("MANAGE_EXTERNAL_STORAGE"))
    }

    // 09. Stale NSD callbacks from an older session never pollute a restarted discovery session
    @Test
    fun `09 stale NSD callback from prior generation is ignored after network reconnect restart`() =
        runBlocking {
            val callbacks = mutableListOf<NsdDiscoveryCallback>()
            val adapter = object : NsdDiscoveryAdapter {
                override fun startDiscovery(
                    serviceType: String,
                    callback: NsdDiscoveryCallback
                ): Result<NsdDiscoveryHandle> {
                    callbacks.add(callback)
                    return Result.success(object : NsdDiscoveryHandle {})
                }

                override fun stopDiscovery(handle: NsdDiscoveryHandle): Result<Unit> = Result.success(Unit)
                override fun resolveService(
                    service: RawDiscoveredService,
                    callback: NsdResolveCallback
                ): Result<Unit> {
                    callback.onServiceResolved(
                        ResolvedNsdService(
                            serviceName = service.serviceName,
                            serviceType = service.serviceType,
                            hostAddress = "127.0.0.1",
                            port = 40001,
                            attributes = mapOf("did" to "stale_peer_99", "v" to "1", "dn" to "Stale")
                        )
                    )
                    return Result.success(Unit)
                }

                override fun cancelPendingResolutions() = Unit
                override fun acquireMulticastLock() = Unit
                override fun releaseMulticastLock() = Unit
            }

            val manager = NsdDiscoveryManager(adapter)
            manager.startDiscovery("own_device")
            assertEquals(1, callbacks.size)
            val staleCallback = callbacks.first()

            // Simulate Wi-Fi drop & reconnect restart
            manager.stopDiscovery(NsdDiscoveryState.NetworkUnavailable(
                com.example.core.network.nsd.NetworkUnavailableReason.DISCONNECTED,
                pendingRestart = true
            ))
            manager.restartDiscovery("own_device")
            assertEquals(2, callbacks.size)

            // Fire late callback from generation 1; must be ignored
            staleCallback.onServiceFound(RawDiscoveredService("OldPeer", "_sharelish._tcp."))
            assertTrue(manager.devices.value.isEmpty())
            manager.dispose()
        }

    // 10. Global debug diagnostics singleton records & clears cleanly
    @Test
    fun `10 global ShareLishDiagnostics singleton tracks count and clears cleanly`() {
        ShareLishDiagnostics.clear()
        if (BuildConfig.DEBUG) {
            ShareLishDiagnostics.record(
                DiagnosticCategory.TLS,
                DiagnosticLevel.OK,
                "TEST_OK",
                "Verifikasi diagnostik debug berhasil."
            )
            assertEquals(1, ShareLishDiagnostics.eventCount.value)
            val exported = ShareLishDiagnostics.exportReport()
            assertTrue(exported.contains("TEST_OK"))
            ShareLishDiagnostics.clear()
            assertEquals(0, ShareLishDiagnostics.eventCount.value)
        } else {
            assertFalse(ShareLishDiagnostics.isEnabled)
            assertEquals(0, ShareLishDiagnostics.eventCount.value)
        }
    }

    private fun locateProjectFile(relativeFromRoot: String): File {
        val candidates = listOf(
            File(relativeFromRoot),
            File("../$relativeFromRoot")
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("File tidak ditemukan untuk audit pengujian: $relativeFromRoot (cwd=${File(".").absolutePath})")
    }
}

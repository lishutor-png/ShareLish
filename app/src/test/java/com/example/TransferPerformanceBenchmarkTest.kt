package com.example

import com.example.core.security.DeviceCertificateIdentity
import com.example.core.security.DeviceCertificateIdentityProvider
import com.example.core.security.InMemoryTrustedPeerStore
import com.example.core.security.MutualTlsTransportConfig
import com.example.core.security.X509CertificateBuilder
import com.example.core.storage.FileIntegrityVerifier
import com.example.core.storage.LocalDirectoryStorageTarget
import com.example.core.storage.LocalFileStreamReader
import com.example.core.transfer.DuplicateFilePolicy
import com.example.core.transfer.FileTransferEngine
import com.example.core.transfer.SelectedLocalFile
import com.example.core.transfer.TransferApprovalDecision
import com.example.core.transfer.TransferCancellationManager
import com.example.core.transfer.TransferConfig
import com.example.core.transfer.TransferFileStatus
import com.example.core.transfer.TransferPerformanceRecorder
import com.example.core.transfer.TransferSessionState
import java.io.File
import java.net.Socket
import java.nio.file.Files
import java.util.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Real JVM `127.0.0.1` loopback mutual-TLS benchmarks & performance verification tests.
 *
 * IMPORTANT: Loopback numbers measure CPU/TLS/framing/buffer/SHA-256 efficiency on this build host,
 * NOT real-world Wi-Fi radio speed between two physical Android devices.
 */
class TransferPerformanceBenchmarkTest {

    private fun fixedProvider(id: DeviceCertificateIdentity): DeviceCertificateIdentityProvider =
        object : DeviceCertificateIdentityProvider {
            override fun getOrCreateIdentity(deviceId: String): DeviceCertificateIdentity = id
        }

    private fun createDeterministicFile(dir: File, name: String, sizeBytes: Int, seed: Long = 42L): File {
        val file = File(dir, name)
        val rng = Random(seed)
        val block = ByteArray(64 * 1024)
        file.outputStream().buffered(64 * 1024).use { out ->
            var remaining = sizeBytes
            while (remaining > 0) {
                val n = minOf(remaining, block.size)
                rng.nextBytes(block)
                out.write(block, 0, n)
                remaining -= n
            }
        }
        return file
    }

    private suspend fun runMutualTlsTransfer(
        sourceFiles: List<File>,
        destDir: File,
        bufferSizeBytes: Int,
        label: String,
        printOutput: Boolean = true
    ): Triple<TransferSessionState, TransferSessionState, com.example.core.transfer.TransferPerformanceMetrics?> {
        val serverId = X509CertificateBuilder.generateEcIdentity("ShareLish-benchSrv")
        val clientId = X509CertificateBuilder.generateEcIdentity("ShareLish-benchCli")
        val serverTrust = InMemoryTrustedPeerStore().apply {
            trustPeer("cli_b", "Sender", clientId.fingerprintSha256)
        }
        val clientTrust = InMemoryTrustedPeerStore().apply {
            trustPeer("srv_b", "Receiver", serverId.fingerprintSha256)
        }
        val serverTls = MutualTlsTransportConfig(fixedProvider(serverId), serverTrust, rejectUntrustedInHandshake = true)
        val clientTls = MutualTlsTransportConfig(fixedProvider(clientId), clientTrust, rejectUntrustedInHandshake = true)
        val serverSocket = serverTls.createServerSocket("srv_b", requestedPort = 0, backlog = 4)
        val port = serverSocket.localPort
        val config = TransferConfig(chunkSizeBytes = bufferSizeBytes, progressThrottleMs = 150L)
        val senderRecorder = TransferPerformanceRecorder()
        val receiverRecorder = TransferPerformanceRecorder()
        val senderEngine = FileTransferEngine(config = config, performanceRecorder = senderRecorder)
        val receiverEngine = FileTransferEngine(config = config, performanceRecorder = receiverRecorder)
        val reader = LocalFileStreamReader()
        val writer = LocalDirectoryStorageTarget(destDir, minFreeHeadroomBytes = 0L)
        val selected = sourceFiles.mapIndexed { idx, f ->
            SelectedLocalFile(
                fileId = "bf_$idx",
                uriString = f.absolutePath,
                displayName = f.name,
                sizeBytes = f.length(),
                mimeType = "application/octet-stream"
            )
        }
        val totalBytes = sourceFiles.sumOf { it.length() }
        var sawPremature100 = false

        val startedNanos = System.nanoTime()
        var tlsProto = ""
        val (sendRes, recvRes) = try {
            coroutineScope {
                val serverJob = async(Dispatchers.IO) {
                    val accepted = serverSocket.accept()
                    val info = serverTls.verifyServerHandshake(accepted, "srv_b", 10_000)
                    runCatching { accepted.tcpNoDelay = true }
                    runCatching { accepted.sendBufferSize = 256 * 1024 }
                    runCatching { accepted.receiveBufferSize = 256 * 1024 }
                    tlsProto = info.protocol
                    accepted.use { sock ->
                        val manifestFrame = com.example.core.network.tcp.TransferProtocol.readFrame(sock.getInputStream())
                        receiverEngine.receiveTransfer(
                            manifestFrame = manifestFrame,
                            input = sock.getInputStream(),
                            output = sock.getOutputStream(),
                            localDeviceId = "srv_b",
                            sessionId = "bench_sess",
                            peerName = "Sender",
                            storageWriter = writer,
                            cancellationManager = TransferCancellationManager(),
                            onRequestApproval = {
                                TransferApprovalDecision(approved = true, duplicatePolicy = DuplicateFilePolicy.OVERWRITE_EXPLICIT)
                            },
                            onStateChanged = { st ->
                                if (st is TransferSessionState.Transferring && st.progress.overallPercent >= 100) {
                                    sawPremature100 = true
                                }
                                if (st is TransferSessionState.Verifying && st.progress.overallPercent >= 100) {
                                    sawPremature100 = true
                                }
                            },
                            isTlsEncrypted = true,
                            tlsProtocol = info.protocol
                        )
                    }
                }
                val clientJob = async(Dispatchers.IO) {
                    val raw = Socket("127.0.0.1", port)
                    runCatching { raw.tcpNoDelay = true }
                    runCatching { raw.sendBufferSize = 256 * 1024 }
                    runCatching { raw.receiveBufferSize = 256 * 1024 }
                    val (sslSock, info) = clientTls.wrapAndHandshakeClient(
                        rawSocket = raw,
                        hostAddress = "127.0.0.1",
                        port = port,
                        localDeviceId = "cli_b",
                        expectedPeerDeviceId = "srv_b",
                        handshakeTimeoutMs = 10_000
                    )
                    runCatching { sslSock.tcpNoDelay = true }
                    sslSock.use { sock ->
                        senderEngine.sendFiles(
                            input = sock.getInputStream(),
                            output = sock.getOutputStream(),
                            localDeviceId = "cli_b",
                            sessionId = "bench_sess",
                            peerName = "Receiver",
                            selectedFiles = selected,
                            streamReader = reader,
                            cancellationManager = TransferCancellationManager(),
                            onStateChanged = { st ->
                                if (st is TransferSessionState.Transferring && st.progress.overallPercent >= 100) {
                                    sawPremature100 = true
                                }
                                if (st is TransferSessionState.Verifying && st.progress.overallPercent >= 100) {
                                    sawPremature100 = true
                                }
                            },
                            isTlsEncrypted = true,
                            tlsProtocol = info.protocol
                        )
                    }
                }
                clientJob.await() to serverJob.await()
            }
        } finally {
            serverSocket.close()
        }
        assertTrue("overallPercent must never reach 100 before SHA-256 verification", !sawPremature100)
        val elapsedMs = ((System.nanoTime() - startedNanos) / 1_000_000.0).coerceAtLeast(1.0)
        val mib = totalBytes.toDouble() / (1024.0 * 1024.0)
        val mibPerSec = mib / (elapsedMs / 1_000.0)
        val metrics = receiverRecorder.latestMetrics.value
        if (printOutput) {
            println(
                "BENCH_AFTER [$label] buf=${bufferSizeBytes / 1024}KiB tls=$tlsProto size=${"%.2f".format(mib)}MiB " +
                    "elapsed=${"%.1f".format(elapsedMs)}ms throughput=${"%.2f".format(mibPerSec)}MiB/s | " +
                    (metrics?.toSummaryLine() ?: "no-metrics")
            )
        }
        return Triple(sendRes, recvRes, metrics)
    }

    @Test
    fun `benchmark mutual TLS loopback across 16KiB 32KiB 64KiB 128KiB buffers and multi-file`() = runBlocking {
        val tempDir = Files.createTempDirectory("sharelish_bench").toFile()
        try {
            val file1MiB = createDeterministicFile(tempDir, "f1m.bin", 1 * 1024 * 1024, seed = 1L)
            val file10MiB = createDeterministicFile(tempDir, "f10m.bin", 10 * 1024 * 1024, seed = 2L)
            val file100MiB = createDeterministicFile(tempDir, "f100m.bin", 100 * 1024 * 1024, seed = 3L)
            val smallDir = File(tempDir, "small").apply { mkdirs() }
            val smallFiles = (1..25).map { idx ->
                createDeterministicFile(smallDir, "small_$idx.bin", 64 * 1024, seed = 100L + idx)
            }
            val expected10MSha = file10MiB.inputStream().use { FileIntegrityVerifier().computeSha256(it).second }
            val expected100MSha = file100MiB.inputStream().use { FileIntegrityVerifier().computeSha256(it).second }

            // Warmup JIT + Conscrypt TLS so 16/32/64/128 KiB buffer comparison is apples-to-apples
            val warmupDest = File(tempDir, "out_warmup").apply { mkdirs() }
            runMutualTlsTransfer(listOf(file1MiB), warmupDest, 64 * 1024, "warmup", printOutput = false)

            for (bufKiB in listOf(16, 32, 64, 128)) {
                val dest = File(tempDir, "out_10m_$bufKiB").apply { mkdirs() }
                val (s, r, m) = runMutualTlsTransfer(listOf(file10MiB), dest, bufKiB * 1024, "10MiB")
                assertTrue(s is TransferSessionState.Completed)
                assertTrue(r is TransferSessionState.Completed)
                assertTrue(m != null && m.isTlsEncrypted && m.tlsProtocol.startsWith("TLSv1."))
                val outFile = File(dest, "f10m.bin")
                assertEquals(file10MiB.length(), outFile.length())
                assertEquals(expected10MSha, outFile.inputStream().use { FileIntegrityVerifier().computeSha256(it).second })
            }

            // 1 MiB, 100 MiB, and 25 x 64 KiB small multi-file at 64 KiB buffer (and 128 KiB 100 MiB check)
            val d1 = File(tempDir, "out_1m").apply { mkdirs() }
            val (s1, r1, _) = runMutualTlsTransfer(listOf(file1MiB), d1, 64 * 1024, "1MiB")
            assertTrue(s1 is TransferSessionState.Completed && r1 is TransferSessionState.Completed)

            val d100_64 = File(tempDir, "out_100m_64").apply { mkdirs() }
            val (s100_64, r100_64, _) = runMutualTlsTransfer(listOf(file100MiB), d100_64, 64 * 1024, "100MiB")
            assertTrue(s100_64 is TransferSessionState.Completed && r100_64 is TransferSessionState.Completed)
            assertEquals(file100MiB.length(), File(d100_64, "f100m.bin").length())
            assertEquals(expected100MSha, File(d100_64, "f100m.bin").inputStream().use { FileIntegrityVerifier().computeSha256(it).second })

            val d100_128 = File(tempDir, "out_100m_128").apply { mkdirs() }
            val (s100_128, r100_128, _) = runMutualTlsTransfer(listOf(file100MiB), d100_128, 128 * 1024, "100MiB")
            assertTrue(s100_128 is TransferSessionState.Completed && r100_128 is TransferSessionState.Completed)
            assertEquals(file100MiB.length(), File(d100_128, "f100m.bin").length())

            val dSmall = File(tempDir, "out_small25").apply { mkdirs() }
            val (ss, rs, ms) = runMutualTlsTransfer(smallFiles, dSmall, 64 * 1024, "25x64KiB")
            assertTrue(ss is TransferSessionState.Completed && rs is TransferSessionState.Completed)
            assertEquals(25, (rs as TransferSessionState.Completed).files.count { it.status == TransferFileStatus.VERIFIED_COMPLETED })
            assertEquals(25, ms?.succeededFileCount)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}

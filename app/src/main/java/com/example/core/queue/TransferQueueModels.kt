package com.example.core.queue

import com.example.core.storage.FileIntegrityVerifier
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64

enum class TransferQueueJobType {
    FILES,
    FOLDER
}

enum class TransferQueueDirection {
    SEND,
    RECEIVE
}

enum class TransferQueueStatus {
    QUEUED,
    PREPARING,
    WAITING_FOR_CONNECTION,
    WAITING_FOR_APPROVAL,
    TRANSFERRING,
    PAUSED,
    RESUMABLE,
    VERIFYING,
    COMPLETED,
    FAILED,
    CANCELLED;

    val isActive: Boolean
        get() = this == PREPARING ||
            this == WAITING_FOR_CONNECTION ||
            this == WAITING_FOR_APPROVAL ||
            this == TRANSFERRING ||
            this == VERIFYING

    val isTerminal: Boolean
        get() = this == COMPLETED || this == FAILED || this == CANCELLED
}

/**
 * Validated state machine preventing illegal queue transitions.
 */
object TransferQueueStateMachine {
    private val allowedTransitions: Map<TransferQueueStatus, Set<TransferQueueStatus>> = mapOf(
        TransferQueueStatus.QUEUED to setOf(
            TransferQueueStatus.PREPARING,
            TransferQueueStatus.WAITING_FOR_CONNECTION,
            TransferQueueStatus.RESUMABLE,
            TransferQueueStatus.CANCELLED,
            TransferQueueStatus.FAILED
        ),
        TransferQueueStatus.PREPARING to setOf(
            TransferQueueStatus.WAITING_FOR_CONNECTION,
            TransferQueueStatus.WAITING_FOR_APPROVAL,
            TransferQueueStatus.TRANSFERRING,
            TransferQueueStatus.PAUSED,
            TransferQueueStatus.RESUMABLE,
            TransferQueueStatus.CANCELLED,
            TransferQueueStatus.FAILED
        ),
        TransferQueueStatus.WAITING_FOR_CONNECTION to setOf(
            TransferQueueStatus.PREPARING,
            TransferQueueStatus.WAITING_FOR_APPROVAL,
            TransferQueueStatus.TRANSFERRING,
            TransferQueueStatus.PAUSED,
            TransferQueueStatus.RESUMABLE,
            TransferQueueStatus.CANCELLED,
            TransferQueueStatus.FAILED
        ),
        TransferQueueStatus.WAITING_FOR_APPROVAL to setOf(
            TransferQueueStatus.TRANSFERRING,
            TransferQueueStatus.PAUSED,
            TransferQueueStatus.RESUMABLE,
            TransferQueueStatus.CANCELLED,
            TransferQueueStatus.FAILED
        ),
        TransferQueueStatus.TRANSFERRING to setOf(
            TransferQueueStatus.VERIFYING,
            TransferQueueStatus.PAUSED,
            TransferQueueStatus.RESUMABLE,
            TransferQueueStatus.COMPLETED,
            TransferQueueStatus.CANCELLED,
            TransferQueueStatus.FAILED
        ),
        TransferQueueStatus.VERIFYING to setOf(
            TransferQueueStatus.TRANSFERRING,
            TransferQueueStatus.COMPLETED,
            TransferQueueStatus.RESUMABLE,
            TransferQueueStatus.CANCELLED,
            TransferQueueStatus.FAILED
        ),
        TransferQueueStatus.PAUSED to setOf(
            TransferQueueStatus.QUEUED,
            TransferQueueStatus.PREPARING,
            TransferQueueStatus.WAITING_FOR_CONNECTION,
            TransferQueueStatus.RESUMABLE,
            TransferQueueStatus.CANCELLED,
            TransferQueueStatus.FAILED
        ),
        TransferQueueStatus.RESUMABLE to setOf(
            TransferQueueStatus.QUEUED,
            TransferQueueStatus.PREPARING,
            TransferQueueStatus.WAITING_FOR_CONNECTION,
            TransferQueueStatus.TRANSFERRING,
            TransferQueueStatus.CANCELLED,
            TransferQueueStatus.FAILED
        ),
        TransferQueueStatus.FAILED to setOf(
            TransferQueueStatus.QUEUED,
            TransferQueueStatus.PREPARING,
            TransferQueueStatus.CANCELLED
        ),
        TransferQueueStatus.CANCELLED to setOf(
            TransferQueueStatus.QUEUED
        ),
        TransferQueueStatus.COMPLETED to emptySet()
    )

    fun canTransition(from: TransferQueueStatus, to: TransferQueueStatus): Boolean {
        if (from == to) return true
        return allowedTransitions[from]?.contains(to) == true
    }

    fun requireTransition(from: TransferQueueStatus, to: TransferQueueStatus) {
        require(canTransition(from, to)) {
            "Transisi status antrean tidak valid: $from -> $to"
        }
    }
}

/**
 * Durable queue item representing a single file-batch or folder transfer job.
 *
 * Security guarantee:
 * NEVER stores private keys, TLS session tokens, passwords, raw IP addresses, or ports.
 */
data class TransferQueueItem(
    val transferId: String,
    val jobName: String,
    val type: TransferQueueJobType,
    val direction: TransferQueueDirection,
    val totalItems: Int,
    val completedItems: Int = 0,
    val failedItems: Int = 0,
    val totalSizeBytes: Long = 0L,
    val verifiedBytes: Long = 0L,
    val status: TransferQueueStatus = TransferQueueStatus.QUEUED,
    val createdAtMillis: Long,
    val updatedAtMillis: Long = createdAtMillis,
    val peerDeviceId: String = "",
    val peerDisplayName: String = "",
    val errorMessage: String? = null,
    val pauseRequestedAfterCurrentFile: Boolean = false,
    val sourceRef: String = "",
    val canRetry: Boolean = false,
    val isResumable: Boolean = false
) {
    /**
     * Strictly caps reported progress at <= 99% until [status] == [TransferQueueStatus.COMPLETED].
     */
    val progressPercent: Int
        get() = when {
            status == TransferQueueStatus.COMPLETED -> 100
            totalSizeBytes > 0L -> {
                val raw = ((verifiedBytes.toDouble() / totalSizeBytes.toDouble()) * 100.0).toInt()
                raw.coerceIn(0, 99)
            }
            totalItems > 0 -> {
                val raw = ((completedItems.toDouble() / totalItems.toDouble()) * 100.0).toInt()
                raw.coerceIn(0, 99)
            }
            else -> 0
        }
}

/**
 * Binary codec for persisting transfer queue snapshots with magic header "SLQT" and a
 * 32-byte SHA-256 integrity trailer verified in constant time.
 */
object TransferQueueCodec {
    private const val MAGIC = 0x534C5154 // "SLQT"
    private const val FORMAT_VERSION = 1
    private const val MAX_ITEMS = 250
    private const val MAX_ENCODED_BYTES = 512 * 1024
    private const val SHA_BYTES = 32
    private val shaVerifier = FileIntegrityVerifier()

    fun encodeToBase64(items: List<TransferQueueItem>): String {
        val bounded = items.take(MAX_ITEMS)
        val baos = ByteArrayOutputStream()
        val dos = DataOutputStream(baos)
        dos.writeInt(MAGIC)
        dos.writeInt(FORMAT_VERSION)
        dos.writeInt(bounded.size)
        for (item in bounded) {
            writeStr(dos, item.transferId.take(64))
            writeStr(dos, item.jobName.take(200))
            writeStr(dos, item.type.name)
            writeStr(dos, item.direction.name)
            dos.writeInt(item.totalItems.coerceAtLeast(0))
            dos.writeInt(item.completedItems.coerceAtLeast(0))
            dos.writeInt(item.failedItems.coerceAtLeast(0))
            dos.writeLong(item.totalSizeBytes.coerceAtLeast(0L))
            dos.writeLong(item.verifiedBytes.coerceAtLeast(0L))
            writeStr(dos, item.status.name)
            dos.writeLong(item.createdAtMillis)
            dos.writeLong(item.updatedAtMillis)
            writeStr(dos, item.peerDeviceId.take(64))
            writeStr(dos, item.peerDisplayName.take(120))
            writeStr(dos, item.errorMessage.orEmpty().take(240))
            dos.writeBoolean(item.pauseRequestedAfterCurrentFile)
            writeStr(dos, item.sourceRef.take(512))
            dos.writeBoolean(item.canRetry)
            dos.writeBoolean(item.isResumable)
        }
        dos.flush()
        val body = baos.toByteArray()
        val digest = shaVerifier.createSha256Digest().digest(body)
        val combined = ByteArray(body.size + digest.size)
        System.arraycopy(body, 0, combined, 0, body.size)
        System.arraycopy(digest, 0, combined, body.size, digest.size)
        require(combined.size <= MAX_ENCODED_BYTES) { "Ukuran snapshot antrean melebihi batas." }
        return Base64.getEncoder().encodeToString(combined)
    }

    fun decodeFromBase64(encoded: String): List<TransferQueueItem>? {
        if (encoded.isBlank()) return emptyList()
        return runCatching {
            val combined = Base64.getDecoder().decode(encoded)
            if (combined.size < 12 + SHA_BYTES || combined.size > MAX_ENCODED_BYTES) {
                return@runCatching null
            }
            val bodyLen = combined.size - SHA_BYTES
            val body = combined.copyOfRange(0, bodyLen)
            val storedDigest = combined.copyOfRange(bodyLen, combined.size)
            val actualDigest = shaVerifier.createSha256Digest().digest(body)
            if (!MessageDigest.isEqual(storedDigest, actualDigest)) {
                return@runCatching null
            }

            val dis = DataInputStream(ByteArrayInputStream(body))
            if (dis.readInt() != MAGIC) return@runCatching null
            if (dis.readInt() != FORMAT_VERSION) return@runCatching null
            val count = dis.readInt()
            if (count !in 0..MAX_ITEMS) return@runCatching null

            val list = ArrayList<TransferQueueItem>(count)
            repeat(count) {
                val transferId = readStr(dis, 128)
                val jobName = readStr(dis, 512)
                val type = TransferQueueJobType.valueOf(readStr(dis, 32))
                val direction = TransferQueueDirection.valueOf(readStr(dis, 32))
                val totalItems = dis.readInt()
                val completedItems = dis.readInt()
                val failedItems = dis.readInt()
                val totalSizeBytes = dis.readLong()
                val verifiedBytes = dis.readLong()
                val status = TransferQueueStatus.valueOf(readStr(dis, 64))
                val createdAt = dis.readLong()
                val updatedAt = dis.readLong()
                val peerDeviceId = readStr(dis, 128)
                val peerDisplayName = readStr(dis, 256)
                val errorMessage = readStr(dis, 512).ifBlank { null }
                val pauseReq = dis.readBoolean()
                val sourceRef = readStr(dis, 1024)
                val canRetry = dis.readBoolean()
                val isResumable = dis.readBoolean()

                list.add(
                    TransferQueueItem(
                        transferId = transferId,
                        jobName = jobName,
                        type = type,
                        direction = direction,
                        totalItems = totalItems.coerceAtLeast(0),
                        completedItems = completedItems.coerceIn(0, totalItems.coerceAtLeast(0)),
                        failedItems = failedItems.coerceAtLeast(0),
                        totalSizeBytes = totalSizeBytes.coerceAtLeast(0L),
                        verifiedBytes = verifiedBytes.coerceAtLeast(0L),
                        status = status,
                        createdAtMillis = createdAt,
                        updatedAtMillis = updatedAt,
                        peerDeviceId = peerDeviceId,
                        peerDisplayName = peerDisplayName,
                        errorMessage = errorMessage,
                        pauseRequestedAfterCurrentFile = pauseReq,
                        sourceRef = sourceRef,
                        canRetry = canRetry,
                        isResumable = isResumable
                    )
                )
            }
            list
        }.getOrNull()
    }

    private fun writeStr(dos: DataOutputStream, value: String) {
        val bytes = value.toByteArray(StandardCharsets.UTF_8)
        dos.writeInt(bytes.size)
        dos.write(bytes)
    }

    private fun readStr(dis: DataInputStream, maxBytes: Int): String {
        val len = dis.readInt()
        require(len in 0..maxBytes) { "Panjang field antrean tidak valid." }
        val buf = ByteArray(len)
        dis.readFully(buf)
        return String(buf, StandardCharsets.UTF_8)
    }
}

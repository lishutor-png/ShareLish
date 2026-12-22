package com.example.core.transfer

import com.example.core.network.tcp.ProtocolErrorCode
import com.example.core.network.tcp.ProtocolException
import com.example.core.network.tcp.ProtocolFrame
import com.example.core.network.tcp.ProtocolMessageType
import com.example.core.network.tcp.TransferProtocol
import com.example.core.security.SessionAuthenticator
import com.example.core.storage.FileCommitResult
import com.example.core.storage.FileIntegrityVerifier
import com.example.core.storage.FileNameSanitizer
import com.example.core.storage.FileStreamReader
import com.example.core.storage.FileStreamWriter
import com.example.core.storage.ResumableStagedFileWriteHandle
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * Fresh mutual-TLS session context required for every resumable transfer attempt.
 * Old session tokens are NEVER reused across resume attempts.
 */
data class ResumeHandshakeContext(
    val sessionId: String,
    val sessionToken: String,
    val localDeviceId: String,
    val peerDeviceId: String,
    val peerName: String,
    val localCertFingerprintSha256: String,
    val peerCertFingerprintSha256: String,
    val tlsProtocol: String,
    val localCapabilities: ResumeCapabilities = ResumeCapabilities.LOCAL_SUPPORTED,
    val remoteCapabilities: ResumeCapabilities = ResumeCapabilities.LOCAL_SUPPORTED
)

/**
 * Explicit UI & service states for Stage 4B resumable transfer lifecycle.
 * Progress percent is strictly capped at <= 99 until final full-file SHA-256 verification succeeds.
 */
sealed interface ResumeSessionState {
    val transferId: String
    val peerName: String

    data class WaitingReconnect(
        override val transferId: String,
        override val peerName: String,
        val verifiedBytes: Long,
        val totalBytes: Long,
        val verifiedPercent: Int
    ) : ResumeSessionState

    data class CheckingFiles(
        override val transferId: String,
        override val peerName: String
    ) : ResumeSessionState

    data class VerifyingChunks(
        override val transferId: String,
        override val peerName: String,
        val verifiedBytes: Long,
        val totalBytes: Long
    ) : ResumeSessionState

    data class Resuming(
        override val transferId: String,
        override val peerName: String,
        val currentFileName: String,
        val verifiedBytes: Long,
        val totalBytes: Long,
        val verifiedPercent: Int,
        val skippedVerifiedChunks: Int,
        val resentChunks: Int
    ) : ResumeSessionState

    data class VerifyingFinal(
        override val transferId: String,
        override val peerName: String,
        val currentFileName: String
    ) : ResumeSessionState

    data class Completed(
        override val transferId: String,
        override val peerName: String,
        val completedFileCount: Int,
        val totalFileCount: Int,
        val totalBytes: Long,
        val skippedVerifiedChunks: Int,
        val resentChunks: Int,
        val savedFileNames: List<String>
    ) : ResumeSessionState

    data class Invalid(
        override val transferId: String,
        override val peerName: String,
        val errorCode: ResumeErrorCode,
        val message: String
    ) : ResumeSessionState

    data class Failed(
        override val transferId: String,
        override val peerName: String,
        val errorCode: ResumeErrorCode,
        val message: String,
        val verifiedBytes: Long,
        val totalBytes: Long
    ) : ResumeSessionState

    data class Cancelled(
        override val transferId: String,
        override val peerName: String,
        val verifiedBytes: Long,
        val totalBytes: Long
    ) : ResumeSessionState
}

/**
 * Prevents replayed resume authorization requests using `(transferId, resumeNonce)`.
 */
class ResumeReplayGuard(
    private val maxTrackedEntries: Int = 512
) {
    private val seen = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val order = ArrayDeque<String>()

    @Synchronized
    fun tryConsume(transferId: String, resumeNonce: String): Boolean {
        if (transferId.isBlank() || resumeNonce.isBlank()) return false
        val key = "$transferId|$resumeNonce"
        if (!seen.add(key)) return false
        order.addLast(key)
        while (order.size > maxTrackedEntries) {
            val oldest = order.removeFirst()
            seen.remove(oldest)
        }
        return true
    }

    @Synchronized
    fun clear() {
        seen.clear()
        order.clear()
    }
}

data class ResumeManifestPayload(
    val transferId: String,
    val resumeMetadataVersion: Int,
    val senderDeviceId: String,
    val receiverDeviceId: String,
    val chunkSizeBytes: Int,
    val files: List<ResumeManifestFileItem>
)

data class ResumeManifestFileItem(
    val fileId: String,
    val sanitizedFileName: String,
    val sizeBytes: Long,
    val mimeType: String,
    val totalChunkCount: Int,
    val sourceFingerprintSha256: String
)

data class ResumeStatusFileItem(
    val fileId: String,
    val alreadyCommitted: Boolean,
    val verifiedChunkIndices: Set<Int>
)

data class ResumeStatusResponsePayload(
    val accepted: Boolean,
    val errorCodeName: String,
    val message: String,
    val resumeNonce: String,
    val fileStatuses: List<ResumeStatusFileItem>
)

data class ResumeAuthProofPayload(
    val transferId: String,
    val resumeNonce: String,
    val agreedChunkStateDigest: String,
    val proof: String
)

data class ResumeReadyPayload(
    val accepted: Boolean,
    val errorCodeName: String,
    val message: String
)

data class ResumeChunkPacket(
    val fileId: String,
    val chunkIndex: Int,
    val chunkOffset: Long,
    val chunkSha256: String,
    val data: ByteArray
)

/**
 * Strict bounded binary codec for Stage 4B optional resume protocol frames (codes 24..27).
 */
object ResumeProtocolCodec {
    private val shaVerifier = FileIntegrityVerifier()

    fun encodeResumeManifest(payload: ResumeManifestPayload): ByteArray {
        val baos = ByteArrayOutputStream()
        val dos = DataOutputStream(baos)
        writeStr(dos, payload.transferId)
        dos.writeInt(payload.resumeMetadataVersion)
        writeStr(dos, payload.senderDeviceId)
        writeStr(dos, payload.receiverDeviceId)
        dos.writeInt(payload.chunkSizeBytes)
        dos.writeInt(payload.files.size)
        for (f in payload.files) {
            writeStr(dos, f.fileId)
            writeStr(dos, f.sanitizedFileName)
            dos.writeLong(f.sizeBytes)
            writeStr(dos, f.mimeType)
            dos.writeInt(f.totalChunkCount)
            writeStr(dos, f.sourceFingerprintSha256)
        }
        dos.flush()
        return baos.toByteArray()
    }

    fun decodeResumeManifest(bytes: ByteArray): ResumeManifestPayload {
        val dis = DataInputStream(ByteArrayInputStream(bytes))
        val transferId = readStr(dis, 128)
        val version = dis.readInt()
        val senderId = readStr(dis, 128)
        val receiverId = readStr(dis, 128)
        val chunkSize = dis.readInt()
        val fileCount = dis.readInt()
        if (transferId.isBlank() || fileCount < 0 || fileCount > TransferManifestCodec.MAX_FILES_PER_TRANSFER) {
            throw ProtocolException(ProtocolErrorCode.MALFORMED_PAYLOAD, "Manifest resume tidak valid.")
        }
        if (chunkSize < TransferConfig.MIN_CHUNK_SIZE_BYTES || chunkSize > TransferConfig.MAX_CHUNK_SIZE_BYTES) {
            throw ProtocolException(ProtocolErrorCode.MALFORMED_PAYLOAD, "Ukuran chunk resume di luar batas.")
        }
        val seenIds = HashSet<String>(fileCount)
        val files = buildList(fileCount) {
            repeat(fileCount) {
                val fileId = readStr(dis, 128)
                val safeName = readStr(dis, FileNameSanitizer.MAX_FILENAME_UTF8_BYTES)
                FileNameSanitizer.validateSafeFileNameOrThrow(safeName)
                if (fileId.isBlank() || !seenIds.add(fileId)) {
                    throw ProtocolException(ProtocolErrorCode.MALFORMED_PAYLOAD, "ID file resume duplikat/kosong.")
                }
                val size = dis.readLong()
                val mime = readStr(dis, 256)
                val totalChunks = dis.readInt()
                val sourceFp = readStr(dis, FileIntegrityVerifier.SHA256_HEX_LENGTH)
                if (size < 0L || totalChunks != ResumableFileMetadata.computeChunkCount(size, chunkSize)) {
                    throw ProtocolException(ProtocolErrorCode.MALFORMED_PAYLOAD, "Metadata chunk resume tidak konsisten.")
                }
                if (sourceFp.isNotEmpty() && !shaVerifier.isValidSha256Hex(sourceFp)) {
                    throw ProtocolException(ProtocolErrorCode.MALFORMED_PAYLOAD, "Fingerprint sumber tidak valid.")
                }
                add(ResumeManifestFileItem(fileId, safeName, size, mime, totalChunks, sourceFp))
            }
        }
        if (dis.available() != 0) {
            throw ProtocolException(ProtocolErrorCode.MALFORMED_PAYLOAD, "Byte sisa pada manifest resume.")
        }
        return ResumeManifestPayload(transferId, version, senderId, receiverId, chunkSize, files)
    }

    fun encodeStatusResponse(payload: ResumeStatusResponsePayload): ByteArray {
        val baos = ByteArrayOutputStream()
        val dos = DataOutputStream(baos)
        dos.writeBoolean(payload.accepted)
        writeStr(dos, payload.errorCodeName)
        writeStr(dos, payload.message)
        writeStr(dos, payload.resumeNonce)
        dos.writeInt(payload.fileStatuses.size)
        for (item in payload.fileStatuses) {
            writeStr(dos, item.fileId)
            dos.writeBoolean(item.alreadyCommitted)
            val sorted = item.verifiedChunkIndices.sorted()
            dos.writeInt(sorted.size)
            for (idx in sorted) {
                dos.writeInt(idx)
            }
        }
        dos.flush()
        return baos.toByteArray()
    }

    fun decodeStatusResponse(bytes: ByteArray): ResumeStatusResponsePayload {
        val dis = DataInputStream(ByteArrayInputStream(bytes))
        val accepted = dis.readBoolean()
        val codeName = readStr(dis, 64)
        val message = readStr(dis, 512)
        val nonce = readStr(dis, 128)
        val count = dis.readInt()
        if (count < 0 || count > TransferManifestCodec.MAX_FILES_PER_TRANSFER) {
            throw ProtocolException(ProtocolErrorCode.MALFORMED_PAYLOAD, "Status file resume tidak valid.")
        }
        val items = buildList(count) {
            repeat(count) {
                val fileId = readStr(dis, 128)
                val committed = dis.readBoolean()
                val idxCount = dis.readInt()
                if (idxCount < 0 || idxCount > 65_536) {
                    throw ProtocolException(ProtocolErrorCode.MALFORMED_PAYLOAD, "Jumlah indeks chunk tidak valid.")
                }
                val indices = LinkedHashSet<Int>(idxCount)
                repeat(idxCount) {
                    val idx = dis.readInt()
                    if (idx < 0) throw ProtocolException(ProtocolErrorCode.MALFORMED_PAYLOAD, "Indeks chunk negatif.")
                    indices.add(idx)
                }
                add(ResumeStatusFileItem(fileId, committed, indices))
            }
        }
        if (dis.available() != 0) {
            throw ProtocolException(ProtocolErrorCode.MALFORMED_PAYLOAD, "Byte sisa pada status resume.")
        }
        return ResumeStatusResponsePayload(accepted, codeName, message, nonce, items)
    }

    fun encodeAuthProof(payload: ResumeAuthProofPayload): ByteArray {
        val baos = ByteArrayOutputStream()
        val dos = DataOutputStream(baos)
        writeStr(dos, payload.transferId)
        writeStr(dos, payload.resumeNonce)
        writeStr(dos, payload.agreedChunkStateDigest)
        writeStr(dos, payload.proof)
        dos.flush()
        return baos.toByteArray()
    }

    fun decodeAuthProof(bytes: ByteArray): ResumeAuthProofPayload {
        val dis = DataInputStream(ByteArrayInputStream(bytes))
        val transferId = readStr(dis, 128)
        val nonce = readStr(dis, 128)
        val digest = readStr(dis, FileIntegrityVerifier.SHA256_HEX_LENGTH)
        val proof = readStr(dis, 256)
        if (dis.available() != 0) {
            throw ProtocolException(ProtocolErrorCode.MALFORMED_PAYLOAD, "Byte sisa pada auth proof resume.")
        }
        return ResumeAuthProofPayload(transferId, nonce, digest, proof)
    }

    fun encodeReady(payload: ResumeReadyPayload): ByteArray {
        val baos = ByteArrayOutputStream()
        val dos = DataOutputStream(baos)
        dos.writeBoolean(payload.accepted)
        writeStr(dos, payload.errorCodeName)
        writeStr(dos, payload.message)
        dos.flush()
        return baos.toByteArray()
    }

    fun decodeReady(bytes: ByteArray): ResumeReadyPayload {
        val dis = DataInputStream(ByteArrayInputStream(bytes))
        val accepted = dis.readBoolean()
        val codeName = readStr(dis, 64)
        val message = readStr(dis, 512)
        if (dis.available() != 0) {
            throw ProtocolException(ProtocolErrorCode.MALFORMED_PAYLOAD, "Byte sisa pada frame RESUME_READY.")
        }
        return ResumeReadyPayload(accepted, codeName, message)
    }

    fun encodeResumeChunk(packet: ResumeChunkPacket): ByteArray {
        val baos = ByteArrayOutputStream(packet.data.size + 128)
        val dos = DataOutputStream(baos)
        writeStr(dos, packet.fileId)
        dos.writeInt(packet.chunkIndex)
        dos.writeLong(packet.chunkOffset)
        writeStr(dos, packet.chunkSha256)
        dos.writeInt(packet.data.size)
        dos.write(packet.data)
        dos.flush()
        return baos.toByteArray()
    }

    fun decodeResumeChunk(bytes: ByteArray): ResumeChunkPacket {
        val dis = DataInputStream(ByteArrayInputStream(bytes))
        val fileId = readStr(dis, 128)
        val chunkIndex = dis.readInt()
        val chunkOffset = dis.readLong()
        val chunkSha = readStr(dis, FileIntegrityVerifier.SHA256_HEX_LENGTH)
        val dataLen = dis.readInt()
        if (chunkIndex < 0 || chunkOffset < 0L || dataLen < 0 || dataLen > TransferConfig.MAX_CHUNK_SIZE_BYTES) {
            throw ProtocolException(ProtocolErrorCode.MALFORMED_PAYLOAD, "Header chunk resume tidak valid.")
        }
        if (!shaVerifier.isValidSha256Hex(chunkSha)) {
            throw ProtocolException(ProtocolErrorCode.MALFORMED_PAYLOAD, "Hash SHA-256 chunk tidak valid.")
        }
        val data = ByteArray(dataLen)
        try {
            dis.readFully(data)
        } catch (e: EOFException) {
            throw ProtocolException(ProtocolErrorCode.MALFORMED_PAYLOAD, "Payload chunk terpotong.", e)
        }
        if (dis.available() != 0) {
            throw ProtocolException(ProtocolErrorCode.MALFORMED_PAYLOAD, "Byte sisa pada chunk resume.")
        }
        return ResumeChunkPacket(fileId, chunkIndex, chunkOffset, chunkSha, data)
    }

    private fun writeStr(dos: DataOutputStream, value: String) {
        val bytes = value.toByteArray(StandardCharsets.UTF_8)
        dos.writeInt(bytes.size)
        dos.write(bytes)
    }

    private fun readStr(dis: DataInputStream, maxBytes: Int): String {
        val len = dis.readInt()
        if (len < 0 || len > maxBytes) {
            throw ProtocolException(ProtocolErrorCode.MALFORMED_PAYLOAD, "Panjang field resume tidak valid: $len")
        }
        val bytes = ByteArray(len)
        try {
            dis.readFully(bytes)
        } catch (e: EOFException) {
            throw ProtocolException(ProtocolErrorCode.MALFORMED_PAYLOAD, "Field resume terpotong.", e)
        }
        return String(bytes, StandardCharsets.UTF_8)
    }
}

/**
 * Chunk-based resumable transfer engine (Stage 4B).
 *
 * Security & Integrity Guarantees:
 * - Never activates resume unless both peers negotiate [ResumeCapabilities].
 * - Requires a fresh mutual-TLS session per resume; rejects changed peer certificates.
 * - Receiver independently verifies every chunk on disk via SHA-256 before trusting it.
 * - Fresh TLS-bound HMAC-SHA256 authorization binds transfer, files, cert fingerprints, and chunk state.
 * - [ResumeReplayGuard] rejects replayed resume requests.
 * - Never resends verified chunks. Resends missing/corrupted chunks only.
 * - Mandatory full-file SHA-256 verification + `fd.sync()` before atomic commit.
 * - Progress capped at <= 99% until final SHA-256 passes and all files commit.
 */
class TransferResumeEngine(
    private val integrityVerifier: FileIntegrityVerifier = FileIntegrityVerifier(),
    private val authenticator: SessionAuthenticator = SessionAuthenticator(),
    private val replayGuard: ResumeReplayGuard = ResumeReplayGuard(),
    private val sourceIdentityValidator: SourceIdentityValidator = SourceIdentityValidator(integrityVerifier),
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    fun computeFileIdsDigest(fileIds: List<String>): String {
        val digest = integrityVerifier.createSha256Digest()
        val canonical = fileIds.sorted().joinToString("|")
        digest.update(canonical.toByteArray(StandardCharsets.UTF_8))
        return integrityVerifier.finalizeHex(digest)
    }

    fun computeChunkStateDigest(verifiedChunksByFileId: Map<String, Set<Int>>): String {
        val digest = integrityVerifier.createSha256Digest()
        val canonical = verifiedChunksByFileId.keys.sorted().joinToString(";") { fileId ->
            val indices = verifiedChunksByFileId[fileId].orEmpty().sorted().joinToString(",")
            "$fileId:$indices"
        }
        digest.update(canonical.toByteArray(StandardCharsets.UTF_8))
        return integrityVerifier.finalizeHex(digest)
    }

    suspend fun sendResumable(
        input: InputStream,
        output: OutputStream,
        handshake: ResumeHandshakeContext,
        journal: ActiveTransferJournal,
        streamReader: FileStreamReader,
        recoveryStore: TransferRecoveryStore,
        cancellationManager: TransferCancellationManager,
        onStateChanged: (ResumeSessionState) -> Unit
    ): ResumeSessionState {
        val tid = journal.transferId
        val peerName = handshake.peerName.ifBlank { journal.peerName }

        // 1. Capability negotiation gate
        if (!ResumeCapabilities.isNegotiated(handshake.localCapabilities, handshake.remoteCapabilities)) {
            return ResumeSessionState.Invalid(
                tid, peerName, ResumeErrorCode.UNSUPPORTED_BY_PEER,
                "Perangkat tujuan tidak mendukung fitur lanjutkan transfer."
            ).also(onStateChanged)
        }

        // 2. Journal validity & peer certificate pinning check
        if (!journal.isResumable) {
            return ResumeSessionState.Invalid(
                tid, peerName, ResumeErrorCode.JOURNAL_MISSING_OR_CORRUPT,
                "Catatan transfer tidak dapat dilanjutkan."
            ).also(onStateChanged)
        }
        if (journal.peerCertFingerprintSha256.isNotEmpty() &&
            !journal.peerCertFingerprintSha256.equals(handshake.peerCertFingerprintSha256, ignoreCase = true)
        ) {
            return ResumeSessionState.Invalid(
                tid, peerName, ResumeErrorCode.PEER_CERTIFICATE_CHANGED,
                "Identitas sertifikat perangkat penerima berubah. Transfer dihentikan demi keamanan."
            ).also(onStateChanged)
        }

        val generation = cancellationManager.startNewTransfer()
        onStateChanged(ResumeSessionState.CheckingFiles(tid, peerName))

        // 3. Strongly validate all uncompleted source files before sending any resume frames
        //    (size, SAF permission revocation, chunk fingerprints / full-file SHA-256 on change).
        val validatedFiles = journal.files.toMutableList()
        for (i in validatedFiles.indices) {
            val file = validatedFiles[i]
            if (file.isCompletedAndCommitted) continue
            val identity = sourceIdentityValidator.validate(file, streamReader)
            if (!identity.isValid) {
                return ResumeSessionState.Invalid(
                    tid, peerName, identity.toResumeErrorCode(), identity.message
                ).also(onStateChanged)
            }
            if (!identity.verifiedFullSha256.isNullOrEmpty() && file.sourceFingerprintSha256.isEmpty()) {
                validatedFiles[i] = file.copy(sourceFingerprintSha256 = identity.verifiedFullSha256)
            }
        }
        val effectiveJournal = if (validatedFiles != journal.files) {
            journal.copy(files = validatedFiles)
        } else {
            journal
        }

        // 4. Send RESUME_MANIFEST
        val manifestPayload = ResumeManifestPayload(
            transferId = tid,
            resumeMetadataVersion = journal.resumeMetadataVersion,
            senderDeviceId = handshake.localDeviceId,
            receiverDeviceId = handshake.peerDeviceId,
            chunkSizeBytes = journal.chunkSizeBytes,
            files = effectiveJournal.files.map { f ->
                ResumeManifestFileItem(
                    fileId = f.fileId,
                    sanitizedFileName = f.sanitizedFileName,
                    sizeBytes = f.sizeBytes,
                    mimeType = f.mimeType,
                    totalChunkCount = f.totalChunkCount,
                    sourceFingerprintSha256 = f.sourceFingerprintSha256
                )
            }
        )
        try {
            TransferProtocol.writeFrame(
                output,
                ProtocolFrame(
                    type = ProtocolMessageType.RESUME_MANIFEST,
                    deviceId = handshake.localDeviceId,
                    sessionId = handshake.sessionId,
                    requestId = tid,
                    payload = ResumeProtocolCodec.encodeResumeManifest(manifestPayload)
                )
            )
        } catch (e: IOException) {
            return markPausedAndFail(
                journal, recoveryStore, tid, peerName, ResumeErrorCode.DISCONNECTED,
                "Koneksi terputus saat mengirim metadata lanjutkan transfer.", onStateChanged
            )
        }

        // 5. Read receiver's verified disk chunk status + fresh resumeNonce
        val statusFrame = try {
            TransferProtocol.readFrame(input)
        } catch (e: IOException) {
            return markPausedAndFail(
                journal, recoveryStore, tid, peerName, ResumeErrorCode.DISCONNECTED,
                "Koneksi terputus saat memeriksa bagian file di penerima.", onStateChanged
            )
        }
        if (statusFrame.type != ProtocolMessageType.RESUME_STATUS_RESPONSE) {
            return ResumeSessionState.Invalid(
                tid, peerName, ResumeErrorCode.METADATA_MISMATCH,
                "Respons status resume dari penerima tidak valid."
            ).also(onStateChanged)
        }
        val statusResp = try {
            ResumeProtocolCodec.decodeStatusResponse(statusFrame.payload)
        } catch (e: ProtocolException) {
            return ResumeSessionState.Invalid(
                tid, peerName, ResumeErrorCode.METADATA_MISMATCH,
                e.message ?: "Payload status resume tidak valid."
            ).also(onStateChanged)
        }
        if (!statusResp.accepted) {
            val code = runCatching { ResumeErrorCode.valueOf(statusResp.errorCodeName) }
                .getOrDefault(ResumeErrorCode.REJECTED_BY_PEER)
            return ResumeSessionState.Invalid(
                tid, peerName, code, statusResp.message.ifBlank { "Penerima menolak melanjutkan transfer." }
            ).also(onStateChanged)
        }

        // 6. Compute and send TLS-bound HMAC-SHA256 resume authorization bound to fresh session & nonce
        val verifiedMap = statusResp.fileStatuses.associate { it.fileId to it.verifiedChunkIndices }
        val committedSet = statusResp.fileStatuses.filter { it.alreadyCommitted }.mapTo(HashSet()) { it.fileId }
        val fileIdsDigest = computeFileIdsDigest(journal.files.map { it.fileId })
        val chunkStateDigest = computeChunkStateDigest(verifiedMap)
        val proof = authenticator.computeResumeAuthorizationProof(
            sessionToken = handshake.sessionToken,
            sessionId = handshake.sessionId,
            requestId = tid,
            transferId = tid,
            fileIdsDigest = fileIdsDigest,
            resumeMetadataVersion = journal.resumeMetadataVersion,
            chunkSizeBytes = journal.chunkSizeBytes,
            senderDeviceId = handshake.localDeviceId,
            receiverDeviceId = handshake.peerDeviceId,
            senderCertFingerprintSha256 = handshake.localCertFingerprintSha256,
            receiverCertFingerprintSha256 = handshake.peerCertFingerprintSha256,
            tlsProtocol = handshake.tlsProtocol,
            resumeNonce = statusResp.resumeNonce,
            agreedChunkStateDigest = chunkStateDigest
        )

        try {
            TransferProtocol.writeFrame(
                output,
                ProtocolFrame(
                    type = ProtocolMessageType.RESUME_AUTH_PROOF,
                    deviceId = handshake.localDeviceId,
                    sessionId = handshake.sessionId,
                    requestId = tid,
                    payload = ResumeProtocolCodec.encodeAuthProof(
                        ResumeAuthProofPayload(tid, statusResp.resumeNonce, chunkStateDigest, proof)
                    )
                )
            )
        } catch (e: IOException) {
            return markPausedAndFail(
                journal, recoveryStore, tid, peerName, ResumeErrorCode.DISCONNECTED,
                "Koneksi terputus saat mengautentikasi sesi resume.", onStateChanged
            )
        }

        val readyFrame = try {
            TransferProtocol.readFrame(input)
        } catch (e: IOException) {
            return markPausedAndFail(
                journal, recoveryStore, tid, peerName, ResumeErrorCode.DISCONNECTED,
                "Koneksi terputus saat menunggu konfirmasi kesiapan resume.", onStateChanged
            )
        }
        if (readyFrame.type != ProtocolMessageType.RESUME_READY) {
            return ResumeSessionState.Invalid(
                tid, peerName, ResumeErrorCode.INVALID_AUTHORIZATION,
                "Respons otorisasi resume tidak valid."
            ).also(onStateChanged)
        }
        val ready = try {
            ResumeProtocolCodec.decodeReady(readyFrame.payload)
        } catch (e: ProtocolException) {
            return ResumeSessionState.Invalid(
                tid, peerName, ResumeErrorCode.INVALID_AUTHORIZATION,
                e.message ?: "Payload RESUME_READY tidak valid."
            ).also(onStateChanged)
        }
        if (!ready.accepted) {
            val code = runCatching { ResumeErrorCode.valueOf(ready.errorCodeName) }
                .getOrDefault(ResumeErrorCode.INVALID_AUTHORIZATION)
            return ResumeSessionState.Invalid(
                tid, peerName, code, ready.message.ifBlank { "Otorisasi lanjutkan transfer ditolak." }
            ).also(onStateChanged)
        }

        // 7. Stream ONLY missing/corrupted chunks
        val mutableFiles = effectiveJournal.files.toMutableList()
        var currentJournal = effectiveJournal.copy(
            status = TransferResumeStatus.RESUMING,
            lastUpdatedAtMillis = clock()
        )
        recoveryStore.saveResumableJournal(currentJournal)

        var skippedVerifiedChunks = 0
        var resentChunks = 0
        val savedNames = ArrayList<String>()
        val chunkBuf = ByteArray(journal.chunkSizeBytes)

        for (fileIdx in mutableFiles.indices) {
            val fileMeta = mutableFiles[fileIdx]
            if (fileMeta.isCompletedAndCommitted || fileMeta.fileId in committedSet) {
                if (!fileMeta.isCompletedAndCommitted) {
                    mutableFiles[fileIdx] = fileMeta.copy(
                        isCompletedAndCommitted = true,
                        verifiedBytes = fileMeta.sizeBytes
                    )
                }
                skippedVerifiedChunks += fileMeta.totalChunkCount
                savedNames.add(fileMeta.savedDisplayName)
                continue
            }

            if (cancellationManager.isCancelled(generation)) {
                sendCancelBestEffort(output, handshake, tid, cancellationManager.cancelReason)
                val cancelledJournal = currentJournal.copy(
                    files = mutableFiles,
                    status = TransferResumeStatus.WAITING_RECONNECT,
                    lastUpdatedAtMillis = clock()
                )
                recoveryStore.saveResumableJournal(cancelledJournal)
                return ResumeSessionState.Cancelled(
                    tid, peerName, cancelledJournal.verifiedBytes, cancelledJournal.totalBytes
                ).also(onStateChanged)
            }

            val verifiedIndices = verifiedMap[fileMeta.fileId].orEmpty()
            var fileVerifiedBytes = verifiedIndices.sumOf { idx ->
                val offset = idx.toLong() * fileMeta.chunkSizeBytes.toLong()
                minOf(fileMeta.chunkSizeBytes.toLong(), (fileMeta.sizeBytes - offset).coerceAtLeast(0L))
            }

            // Send FILE_START for this resumed file
            try {
                TransferProtocol.writeFrame(
                    output,
                    ProtocolFrame(
                        type = ProtocolMessageType.FILE_START,
                        deviceId = handshake.localDeviceId,
                        sessionId = handshake.sessionId,
                        requestId = tid,
                        payload = TransferProtocol.encodeFields(
                            fileMeta.fileId,
                            fileMeta.sanitizedFileName,
                            fileMeta.sizeBytes.toString(),
                            fileMeta.chunkSizeBytes.toString()
                        )
                    )
                )
            } catch (e: IOException) {
                return markPausedAndFail(
                    currentJournal.copy(files = mutableFiles), recoveryStore, tid, peerName,
                    ResumeErrorCode.DISCONNECTED, "Koneksi terputus saat memulai lanjutkan file.", onStateChanged
                )
            }

            val updatedHashes = Array(fileMeta.totalChunkCount) { idx ->
                fileMeta.verifiedChunkHashes.getOrNull(idx).orEmpty()
            }

            for (chunkIdx in 0 until fileMeta.totalChunkCount) {
                if (chunkIdx in verifiedIndices) {
                    skippedVerifiedChunks++
                    continue
                }

                if (cancellationManager.isCancelled(generation)) {
                    sendCancelBestEffort(output, handshake, tid, cancellationManager.cancelReason)
                    val cancelledJournal = currentJournal.copy(
                        files = mutableFiles,
                        status = TransferResumeStatus.WAITING_RECONNECT,
                        lastUpdatedAtMillis = clock()
                    )
                    recoveryStore.saveResumableJournal(cancelledJournal)
                    return ResumeSessionState.Cancelled(
                        tid, peerName, cancelledJournal.verifiedBytes, cancelledJournal.totalBytes
                    ).also(onStateChanged)
                }

                val offset = chunkIdx.toLong() * fileMeta.chunkSizeBytes.toLong()
                val expectedLen = minOf(fileMeta.chunkSizeBytes.toLong(), fileMeta.sizeBytes - offset).toInt()
                val read = try {
                    streamReader.readChunkAt(fileMeta.sourceRef, offset, expectedLen, chunkBuf)
                } catch (e: IOException) {
                    return ResumeSessionState.Invalid(
                        tid, peerName, ResumeErrorCode.SOURCE_UNAVAILABLE,
                        "Gagal membaca file sumber '${fileMeta.sanitizedFileName}'."
                    ).also(onStateChanged)
                }
                if (read != expectedLen) {
                    return ResumeSessionState.Invalid(
                        tid, peerName, ResumeErrorCode.SOURCE_CHANGED,
                        "Isi atau ukuran file sumber '${fileMeta.sanitizedFileName}' berubah saat resume."
                    ).also(onStateChanged)
                }

                val chunkBytes = if (read == chunkBuf.size) chunkBuf else chunkBuf.copyOf(read)
                val chunkSha = integrityVerifier.computeChunkSha256Hex(chunkBytes, 0, read)
                try {
                    TransferProtocol.writeFrame(
                        output,
                        ProtocolFrame(
                            type = ProtocolMessageType.FILE_CHUNK,
                            deviceId = handshake.localDeviceId,
                            sessionId = handshake.sessionId,
                            requestId = tid,
                            payload = ResumeProtocolCodec.encodeResumeChunk(
                                ResumeChunkPacket(fileMeta.fileId, chunkIdx, offset, chunkSha, chunkBytes)
                            )
                        )
                    )
                } catch (e: IOException) {
                    mutableFiles[fileIdx] = fileMeta.copy(
                        verifiedBytes = fileVerifiedBytes.coerceAtMost(fileMeta.sizeBytes),
                        verifiedChunkHashes = updatedHashes.toList()
                    )
                    return markPausedAndFail(
                        currentJournal.copy(files = mutableFiles), recoveryStore, tid, peerName,
                        ResumeErrorCode.DISCONNECTED, "Koneksi terputus saat melanjutkan pengiriman file.", onStateChanged
                    )
                }

                resentChunks++
                updatedHashes[chunkIdx] = chunkSha
                fileVerifiedBytes += read
                val updatedFile = fileMeta.copy(
                    verifiedBytes = fileVerifiedBytes.coerceAtMost(fileMeta.sizeBytes),
                    verifiedChunkHashes = updatedHashes.toList()
                )
                mutableFiles[fileIdx] = updatedFile
                val totalVerified = mutableFiles.sumOf { it.verifiedBytes }
                val pct = cappedPercent(totalVerified, journal.totalBytes, false)
                onStateChanged(
                    ResumeSessionState.Resuming(
                        transferId = tid,
                        peerName = peerName,
                        currentFileName = fileMeta.sanitizedFileName,
                        verifiedBytes = totalVerified,
                        totalBytes = journal.totalBytes,
                        verifiedPercent = pct,
                        skippedVerifiedChunks = skippedVerifiedChunks,
                        resentChunks = resentChunks
                    )
                )
            }

            // Compute final full-file SHA-256 on sender (if not already stored) to transmit with FILE_END
            val fullSha = fileMeta.sourceFingerprintSha256.ifEmpty {
                try {
                    streamReader.openBufferedStream(fileMeta.sourceRef, fileMeta.chunkSizeBytes).use { s ->
                        integrityVerifier.computeSha256(s, fileMeta.chunkSizeBytes).second
                    }
                } catch (e: IOException) {
                    return ResumeSessionState.Invalid(
                        tid, peerName, ResumeErrorCode.SOURCE_UNAVAILABLE,
                        "Gagal menghitung verifikasi akhir file sumber."
                    ).also(onStateChanged)
                }
            }

            onStateChanged(ResumeSessionState.VerifyingFinal(tid, peerName, fileMeta.sanitizedFileName))
            try {
                TransferProtocol.writeFrame(
                    output,
                    ProtocolFrame(
                        type = ProtocolMessageType.FILE_END,
                        deviceId = handshake.localDeviceId,
                        sessionId = handshake.sessionId,
                        requestId = tid,
                        payload = TransferProtocol.encodeFields(fileMeta.fileId, fullSha)
                    )
                )
            } catch (e: IOException) {
                return markPausedAndFail(
                    currentJournal.copy(files = mutableFiles), recoveryStore, tid, peerName,
                    ResumeErrorCode.DISCONNECTED, "Koneksi terputus saat menunggu verifikasi akhir file.", onStateChanged
                )
            }

            // Wait for receiver FILE_VERIFIED
            val verifyFrame = try {
                TransferProtocol.readFrame(input)
            } catch (e: IOException) {
                return markPausedAndFail(
                    currentJournal.copy(files = mutableFiles), recoveryStore, tid, peerName,
                    ResumeErrorCode.DISCONNECTED, "Koneksi terputus sebelum konfirmasi SHA-256 akhir.", onStateChanged
                )
            }
            when (verifyFrame.type) {
                ProtocolMessageType.FILE_VERIFIED -> {
                    val fields = runCatching { TransferProtocol.decodeFields(verifyFrame.payload, 3) }.getOrNull()
                    val savedName = fields?.getOrNull(1).orEmpty().ifBlank { fileMeta.sanitizedFileName }
                    val rxSha = fields?.getOrNull(2).orEmpty()
                    if (!integrityVerifier.verifySha256Hex(fullSha, rxSha)) {
                        return ResumeSessionState.Failed(
                            tid, peerName, ResumeErrorCode.FINAL_SHA256_MISMATCH,
                            "Checksum SHA-256 akhir dari penerima tidak cocok.",
                            mutableFiles.sumOf { it.verifiedBytes }, journal.totalBytes
                        ).also(onStateChanged)
                    }
                    savedNames.add(savedName)
                    mutableFiles[fileIdx] = mutableFiles[fileIdx].copy(
                        verifiedBytes = fileMeta.sizeBytes,
                        sourceFingerprintSha256 = fullSha,
                        isCompletedAndCommitted = true,
                        savedDisplayName = savedName
                    )
                    currentJournal = currentJournal.copy(
                        files = mutableFiles,
                        completedFileCount = mutableFiles.count { it.isCompletedAndCommitted },
                        totalBytesTransferred = mutableFiles.sumOf { it.verifiedBytes },
                        lastUpdatedAtMillis = clock()
                    )
                    recoveryStore.saveResumableJournal(currentJournal)
                }

                ProtocolMessageType.FILE_ERROR -> {
                    val fields = runCatching { TransferProtocol.decodeFields(verifyFrame.payload, 2) }.getOrNull()
                    val reason = fields?.getOrNull(1).orEmpty().ifBlank { "Verifikasi akhir gagal di penerima." }
                    val code = if (fields?.getOrNull(0) == ResumeErrorCode.FINAL_SHA256_MISMATCH.name) {
                        ResumeErrorCode.FINAL_SHA256_MISMATCH
                    } else {
                        ResumeErrorCode.IO_ERROR
                    }
                    return ResumeSessionState.Failed(
                        tid, peerName, code, reason,
                        mutableFiles.sumOf { it.verifiedBytes }, journal.totalBytes
                    ).also(onStateChanged)
                }

                ProtocolMessageType.TRANSFER_CANCEL -> {
                    return ResumeSessionState.Cancelled(
                        tid, peerName, mutableFiles.sumOf { it.verifiedBytes }, journal.totalBytes
                    ).also(onStateChanged)
                }

                else -> {
                    return ResumeSessionState.Failed(
                        tid, peerName, ResumeErrorCode.METADATA_MISMATCH,
                        "Respons verifikasi file tidak valid.",
                        mutableFiles.sumOf { it.verifiedBytes }, journal.totalBytes
                    ).also(onStateChanged)
                }
            }
        }

        // All files verified & committed! Clear resumable journal cleanly.
        recoveryStore.removeResumableJournal(tid)
        return ResumeSessionState.Completed(
            transferId = tid,
            peerName = peerName,
            completedFileCount = mutableFiles.size,
            totalFileCount = mutableFiles.size,
            totalBytes = journal.totalBytes,
            skippedVerifiedChunks = skippedVerifiedChunks,
            resentChunks = resentChunks,
            savedFileNames = savedNames
        ).also(onStateChanged)
    }

    suspend fun receiveResumable(
        input: InputStream,
        output: OutputStream,
        handshake: ResumeHandshakeContext,
        journal: ActiveTransferJournal,
        streamWriter: FileStreamWriter,
        recoveryStore: TransferRecoveryStore,
        cancellationManager: TransferCancellationManager,
        duplicatePolicy: DuplicateFilePolicy = DuplicateFilePolicy.AUTO_RENAME,
        onStateChanged: (ResumeSessionState) -> Unit
    ): ResumeSessionState {
        val tid = journal.transferId
        val peerName = handshake.peerName.ifBlank { journal.peerName }

        // 1. Capability negotiation gate
        if (!ResumeCapabilities.isNegotiated(handshake.localCapabilities, handshake.remoteCapabilities)) {
            return ResumeSessionState.Invalid(
                tid, peerName, ResumeErrorCode.UNSUPPORTED_BY_PEER,
                "Perangkat pengirim tidak mendukung fitur lanjutkan transfer."
            ).also(onStateChanged)
        }

        // 2. Peer cert pinning
        if (journal.peerCertFingerprintSha256.isNotEmpty() &&
            !journal.peerCertFingerprintSha256.equals(handshake.peerCertFingerprintSha256, ignoreCase = true)
        ) {
            return ResumeSessionState.Invalid(
                tid, peerName, ResumeErrorCode.PEER_CERTIFICATE_CHANGED,
                "Identitas sertifikat perangkat pengirim berubah. Transfer dihentikan demi keamanan."
            ).also(onStateChanged)
        }

        val generation = cancellationManager.startNewTransfer()
        onStateChanged(ResumeSessionState.CheckingFiles(tid, peerName))

        // 3. Receive RESUME_MANIFEST
        val manifestFrame = try {
            TransferProtocol.readFrame(input)
        } catch (e: IOException) {
            return markPausedAndFail(
                journal, recoveryStore, tid, peerName, ResumeErrorCode.DISCONNECTED,
                "Koneksi terputus saat menerima metadata lanjutkan transfer.", onStateChanged
            )
        }
        if (manifestFrame.type != ProtocolMessageType.RESUME_MANIFEST) {
            return ResumeSessionState.Invalid(
                tid, peerName, ResumeErrorCode.METADATA_MISMATCH,
                "Frame RESUME_MANIFEST tidak valid."
            ).also(onStateChanged)
        }
        val manifest = try {
            ResumeProtocolCodec.decodeResumeManifest(manifestFrame.payload)
        } catch (e: ProtocolException) {
            sendStatusError(output, handshake, tid, ResumeErrorCode.METADATA_MISMATCH, e.message.orEmpty())
            return ResumeSessionState.Invalid(
                tid, peerName, ResumeErrorCode.METADATA_MISMATCH, e.message ?: "Manifest resume rusak."
            ).also(onStateChanged)
        }

        // Validate manifest matches local durable journal exactly
        if (manifest.transferId != journal.transferId ||
            manifest.resumeMetadataVersion != journal.resumeMetadataVersion ||
            manifest.chunkSizeBytes != journal.chunkSizeBytes ||
            manifest.files.size != journal.files.size ||
            (journal.senderDeviceId.isNotEmpty() && manifest.senderDeviceId != journal.senderDeviceId) ||
            (journal.receiverDeviceId.isNotEmpty() && manifest.receiverDeviceId != journal.receiverDeviceId)
        ) {
            val msg = "Metadata lanjutkan transfer tidak cocok dengan catatan lokal."
            sendStatusError(output, handshake, tid, ResumeErrorCode.METADATA_MISMATCH, msg)
            return ResumeSessionState.Invalid(tid, peerName, ResumeErrorCode.METADATA_MISMATCH, msg)
                .also(onStateChanged)
        }

        val journalByFileId = journal.files.associateBy { it.fileId }
        for (mf in manifest.files) {
            val jf = journalByFileId[mf.fileId]
            if (jf == null || jf.sizeBytes != mf.sizeBytes || jf.totalChunkCount != mf.totalChunkCount) {
                val msg = "Daftar atau ukuran file tidak cocok dengan catatan lokal."
                sendStatusError(output, handshake, tid, ResumeErrorCode.METADATA_MISMATCH, msg)
                return ResumeSessionState.Invalid(tid, peerName, ResumeErrorCode.METADATA_MISMATCH, msg)
                    .also(onStateChanged)
            }
        }

        // 4. Independently verify every `.part` staging file on disk via SHA-256
        onStateChanged(ResumeSessionState.VerifyingChunks(tid, peerName, journal.verifiedBytes, journal.totalBytes))
        val verifiedMap = LinkedHashMap<String, Set<Int>>()
        val fileStatuses = ArrayList<ResumeStatusFileItem>(journal.files.size)

        for (jf in journal.files) {
            if (jf.isCompletedAndCommitted) {
                verifiedMap[jf.fileId] = (0 until jf.totalChunkCount).toSet()
                fileStatuses.add(ResumeStatusFileItem(jf.fileId, true, (0 until jf.totalChunkCount).toSet()))
                continue
            }
            val result = streamWriter.verifyAndInspectStagingChunks(
                transferId = tid,
                fileId = jf.fileId,
                expectedSizeBytes = jf.sizeBytes,
                chunkSizeBytes = jf.chunkSizeBytes,
                expectedChunkHashes = jf.verifiedChunkHashes,
                integrityVerifier = integrityVerifier
            )
            if (result.exceedsExpectedSize) {
                val msg = "Ukuran file staging '${jf.sanitizedFileName}' melebihi ukuran yang diharapkan."
                sendStatusError(output, handshake, tid, ResumeErrorCode.STAGING_SIZE_EXCEEDED, msg)
                return ResumeSessionState.Invalid(tid, peerName, ResumeErrorCode.STAGING_SIZE_EXCEEDED, msg)
                    .also(onStateChanged)
            }
            verifiedMap[jf.fileId] = result.validChunkIndices
            fileStatuses.add(ResumeStatusFileItem(jf.fileId, false, result.validChunkIndices))
        }

        // 5. Generate fresh one-time resumeNonce & send receiver-computed chunk status
        val resumeNonce = authenticator.generateNonce()
        val statusPayload = ResumeStatusResponsePayload(
            accepted = true,
            errorCodeName = "",
            message = "OK",
            resumeNonce = resumeNonce,
            fileStatuses = fileStatuses
        )
        try {
            TransferProtocol.writeFrame(
                output,
                ProtocolFrame(
                    type = ProtocolMessageType.RESUME_STATUS_RESPONSE,
                    deviceId = handshake.localDeviceId,
                    sessionId = handshake.sessionId,
                    requestId = tid,
                    payload = ResumeProtocolCodec.encodeStatusResponse(statusPayload)
                )
            )
        } catch (e: IOException) {
            return markPausedAndFail(
                journal, recoveryStore, tid, peerName, ResumeErrorCode.DISCONNECTED,
                "Koneksi terputus saat mengirim status verifikasi staging.", onStateChanged
            )
        }

        // 6. Receive and validate fresh TLS-bound RESUME_AUTH_PROOF + replay guard
        val authFrame = try {
            TransferProtocol.readFrame(input)
        } catch (e: IOException) {
            return markPausedAndFail(
                journal, recoveryStore, tid, peerName, ResumeErrorCode.DISCONNECTED,
                "Koneksi terputus saat menunggu otorisasi resume.", onStateChanged
            )
        }
        if (authFrame.type != ProtocolMessageType.RESUME_AUTH_PROOF) {
            sendReady(output, handshake, tid, false, ResumeErrorCode.INVALID_AUTHORIZATION, "Frame otorisasi tidak valid.")
            return ResumeSessionState.Invalid(
                tid, peerName, ResumeErrorCode.INVALID_AUTHORIZATION, "Frame otorisasi resume tidak valid."
            ).also(onStateChanged)
        }
        val authPayload = try {
            ResumeProtocolCodec.decodeAuthProof(authFrame.payload)
        } catch (e: ProtocolException) {
            sendReady(output, handshake, tid, false, ResumeErrorCode.INVALID_AUTHORIZATION, e.message.orEmpty())
            return ResumeSessionState.Invalid(
                tid, peerName, ResumeErrorCode.INVALID_AUTHORIZATION, e.message ?: "Auth proof rusak."
            ).also(onStateChanged)
        }

        if (authPayload.transferId != tid || authPayload.resumeNonce != resumeNonce) {
            sendReady(output, handshake, tid, false, ResumeErrorCode.INVALID_AUTHORIZATION, "Nonce atau ID transfer tidak cocok.")
            return ResumeSessionState.Invalid(
                tid, peerName, ResumeErrorCode.INVALID_AUTHORIZATION, "Nonce atau ID transfer resume tidak cocok."
            ).also(onStateChanged)
        }

        if (!replayGuard.tryConsume(tid, authPayload.resumeNonce)) {
            sendReady(output, handshake, tid, false, ResumeErrorCode.REPLAY_DETECTED, "Permintaan resume berulang ditolak.")
            return ResumeSessionState.Invalid(
                tid, peerName, ResumeErrorCode.REPLAY_DETECTED, "Permintaan resume terdeteksi sebagai replay."
            ).also(onStateChanged)
        }

        val expectedFileIdsDigest = computeFileIdsDigest(journal.files.map { it.fileId })
        val expectedChunkStateDigest = computeChunkStateDigest(verifiedMap)
        val proofOk = authPayload.agreedChunkStateDigest.equals(expectedChunkStateDigest, ignoreCase = true) &&
            authenticator.verifyResumeAuthorizationProof(
                expectedToken = handshake.sessionToken,
                sessionId = handshake.sessionId,
                requestId = tid,
                transferId = tid,
                fileIdsDigest = expectedFileIdsDigest,
                resumeMetadataVersion = journal.resumeMetadataVersion,
                chunkSizeBytes = journal.chunkSizeBytes,
                senderDeviceId = handshake.peerDeviceId,
                receiverDeviceId = handshake.localDeviceId,
                senderCertFingerprintSha256 = handshake.peerCertFingerprintSha256,
                receiverCertFingerprintSha256 = handshake.localCertFingerprintSha256,
                tlsProtocol = handshake.tlsProtocol,
                resumeNonce = resumeNonce,
                agreedChunkStateDigest = expectedChunkStateDigest,
                providedProof = authPayload.proof
            )

        if (!proofOk) {
            sendReady(output, handshake, tid, false, ResumeErrorCode.INVALID_AUTHORIZATION, "Otorisasi HMAC resume gagal.")
            return ResumeSessionState.Invalid(
                tid, peerName, ResumeErrorCode.INVALID_AUTHORIZATION,
                "Otorisasi keamanan lanjutkan transfer tidak valid."
            ).also(onStateChanged)
        }

        try {
            sendReady(output, handshake, tid, true, null, "OK")
        } catch (e: IOException) {
            return markPausedAndFail(
                journal, recoveryStore, tid, peerName, ResumeErrorCode.DISCONNECTED,
                "Koneksi terputus saat mengirim RESUME_READY.", onStateChanged
            )
        }

        // 7. Receive missing/corrupted chunks into `.part` staging, verify final SHA-256, sync & commit
        val mutableFiles = journal.files.toMutableList()
        var currentJournal = journal.copy(status = TransferResumeStatus.RESUMING, lastUpdatedAtMillis = clock())
        recoveryStore.saveResumableJournal(currentJournal)

        val savedNames = ArrayList<String>()
        var skippedVerifiedChunks = 0
        var receivedChunks = 0

        for (fileIdx in mutableFiles.indices) {
            val fileMeta = mutableFiles[fileIdx]
            if (fileMeta.isCompletedAndCommitted) {
                skippedVerifiedChunks += fileMeta.totalChunkCount
                savedNames.add(fileMeta.savedDisplayName)
                continue
            }

            val startFrame = try {
                TransferProtocol.readFrame(input)
            } catch (e: IOException) {
                return markPausedAndFail(
                    currentJournal.copy(files = mutableFiles), recoveryStore, tid, peerName,
                    ResumeErrorCode.DISCONNECTED, "Koneksi terputus saat menunggu file.", onStateChanged
                )
            }
            if (startFrame.type == ProtocolMessageType.TRANSFER_CANCEL) {
                return ResumeSessionState.Cancelled(
                    tid, peerName, mutableFiles.sumOf { it.verifiedBytes }, journal.totalBytes
                ).also(onStateChanged)
            }
            if (startFrame.type != ProtocolMessageType.FILE_START) {
                return ResumeSessionState.Failed(
                    tid, peerName, ResumeErrorCode.METADATA_MISMATCH, "Frame FILE_START diharapkan.",
                    mutableFiles.sumOf { it.verifiedBytes }, journal.totalBytes
                ).also(onStateChanged)
            }

            val handle: ResumableStagedFileWriteHandle = try {
                streamWriter.openResumableStagedFile(
                    transferId = tid,
                    fileId = fileMeta.fileId,
                    rawFileName = fileMeta.sanitizedFileName,
                    expectedSizeBytes = fileMeta.sizeBytes,
                    mimeType = fileMeta.mimeType,
                    duplicatePolicy = duplicatePolicy,
                    bufferSizeBytes = fileMeta.chunkSizeBytes
                )
            } catch (e: com.example.core.storage.InsufficientStorageException) {
                sendFileErrorBestEffort(output, handshake, tid, ResumeErrorCode.INSUFFICIENT_STORAGE.name, e.message.orEmpty())
                return ResumeSessionState.Failed(
                    tid, peerName, ResumeErrorCode.INSUFFICIENT_STORAGE,
                    e.message ?: "Kapasitas penyimpanan tidak mencukupi.",
                    mutableFiles.sumOf { it.verifiedBytes }, journal.totalBytes
                ).also(onStateChanged)
            } catch (e: IOException) {
                sendFileErrorBestEffort(output, handshake, tid, ResumeErrorCode.IO_ERROR.name, e.message.orEmpty())
                return ResumeSessionState.Failed(
                    tid, peerName, ResumeErrorCode.IO_ERROR, e.message ?: "Gagal membuka staging.",
                    mutableFiles.sumOf { it.verifiedBytes }, journal.totalBytes
                ).also(onStateChanged)
            }

            val validIndices = verifiedMap[fileMeta.fileId].orEmpty().toMutableSet()
            skippedVerifiedChunks += validIndices.size
            val updatedHashes = Array(fileMeta.totalChunkCount) { idx ->
                if (idx in validIndices) fileMeta.verifiedChunkHashes.getOrNull(idx).orEmpty() else ""
            }
            var fileVerifiedBytes = validIndices.sumOf { idx ->
                val offset = idx.toLong() * fileMeta.chunkSizeBytes.toLong()
                minOf(fileMeta.chunkSizeBytes.toLong(), (fileMeta.sizeBytes - offset).coerceAtLeast(0L))
            }

            var fileDone = false
            try {
                while (!fileDone) {
                    if (cancellationManager.isCancelled(generation)) {
                        handle.pauseAndPreserve()
                        sendCancelBestEffort(output, handshake, tid, cancellationManager.cancelReason)
                        val cancelledJournal = currentJournal.copy(
                            files = mutableFiles,
                            status = TransferResumeStatus.WAITING_RECONNECT,
                            lastUpdatedAtMillis = clock()
                        )
                        recoveryStore.saveResumableJournal(cancelledJournal)
                        return ResumeSessionState.Cancelled(
                            tid, peerName, cancelledJournal.verifiedBytes, cancelledJournal.totalBytes
                        ).also(onStateChanged)
                    }

                    val frame = TransferProtocol.readFrame(input)
                    when (frame.type) {
                        ProtocolMessageType.FILE_CHUNK -> {
                            val packet = ResumeProtocolCodec.decodeResumeChunk(frame.payload)
                            if (packet.fileId != fileMeta.fileId ||
                                packet.chunkIndex !in 0 until fileMeta.totalChunkCount
                            ) {
                                handle.pauseAndPreserve()
                                return ResumeSessionState.Failed(
                                    tid, peerName, ResumeErrorCode.METADATA_MISMATCH,
                                    "Indeks chunk tidak sesuai dengan file aktif.",
                                    mutableFiles.sumOf { it.verifiedBytes }, journal.totalBytes
                                ).also(onStateChanged)
                            }
                            val expectedOffset = packet.chunkIndex.toLong() * fileMeta.chunkSizeBytes.toLong()
                            val expectedLen = minOf(
                                fileMeta.chunkSizeBytes.toLong(),
                                fileMeta.sizeBytes - expectedOffset
                            ).toInt()
                            if (packet.chunkOffset != expectedOffset || packet.data.size != expectedLen) {
                                handle.pauseAndPreserve()
                                return ResumeSessionState.Failed(
                                    tid, peerName, ResumeErrorCode.STAGING_CORRUPTED,
                                    "Offset atau ukuran chunk tidak valid.",
                                    mutableFiles.sumOf { it.verifiedBytes }, journal.totalBytes
                                ).also(onStateChanged)
                            }
                            val actualChunkSha = integrityVerifier.computeChunkSha256Hex(packet.data, 0, packet.data.size)
                            if (!integrityVerifier.verifySha256Hex(packet.chunkSha256, actualChunkSha)) {
                                handle.pauseAndPreserve()
                                sendFileErrorBestEffort(
                                    output, handshake, tid,
                                    ResumeErrorCode.STAGING_CORRUPTED.name,
                                    "Checksum chunk tidak cocok."
                                )
                                return ResumeSessionState.Failed(
                                    tid, peerName, ResumeErrorCode.STAGING_CORRUPTED,
                                    "Data chunk terkorupsi saat diterima.",
                                    mutableFiles.sumOf { it.verifiedBytes }, journal.totalBytes
                                ).also(onStateChanged)
                            }

                            handle.writeChunkAt(expectedOffset, packet.data, 0, packet.data.size)
                            // Stage 4C crash consistency invariant: sync chunk data to disk BEFORE
                            // updating the journal to claim this chunk is verified.
                            handle.flushAndSync()
                            receivedChunks++
                            if (validIndices.add(packet.chunkIndex)) {
                                fileVerifiedBytes += packet.data.size
                            }
                            updatedHashes[packet.chunkIndex] = actualChunkSha

                            mutableFiles[fileIdx] = fileMeta.copy(
                                verifiedBytes = fileVerifiedBytes.coerceAtMost(fileMeta.sizeBytes),
                                verifiedChunkHashes = updatedHashes.toList()
                            )
                            currentJournal = currentJournal.copy(
                                files = mutableFiles,
                                totalBytesTransferred = mutableFiles.sumOf { it.verifiedBytes },
                                lastUpdatedAtMillis = clock()
                            )
                            recoveryStore.saveResumableJournal(currentJournal)

                            val totalVerified = currentJournal.verifiedBytes
                            onStateChanged(
                                ResumeSessionState.Resuming(
                                    transferId = tid,
                                    peerName = peerName,
                                    currentFileName = fileMeta.sanitizedFileName,
                                    verifiedBytes = totalVerified,
                                    totalBytes = journal.totalBytes,
                                    verifiedPercent = cappedPercent(totalVerified, journal.totalBytes, false),
                                    skippedVerifiedChunks = skippedVerifiedChunks,
                                    resentChunks = receivedChunks
                                )
                            )
                        }

                        ProtocolMessageType.FILE_END -> {
                            val fields = TransferProtocol.decodeFields(frame.payload, 2)
                            val expectedFullSha = fields[1]
                            onStateChanged(ResumeSessionState.VerifyingFinal(tid, peerName, fileMeta.sanitizedFileName))

                            // Mandatory full-file SHA-256 verification over the entire `.part` file on disk
                            val actualFullSha = handle.computeFinalSha256(fileMeta.chunkSizeBytes)
                            val expectedPinnedSha = fileMeta.sourceFingerprintSha256
                            val shaMatches = integrityVerifier.verifySha256Hex(expectedFullSha, actualFullSha) &&
                                (expectedPinnedSha.isEmpty() || integrityVerifier.verifySha256Hex(expectedPinnedSha, actualFullSha))

                            if (!shaMatches) {
                                handle.abort()
                                sendFileErrorBestEffort(
                                    output, handshake, tid,
                                    ResumeErrorCode.FINAL_SHA256_MISMATCH.name,
                                    "Verifikasi SHA-256 akhir gagal; file staging dihapus."
                                )
                                return ResumeSessionState.Failed(
                                    tid, peerName, ResumeErrorCode.FINAL_SHA256_MISMATCH,
                                    "Checksum SHA-256 file akhir tidak cocok.",
                                    mutableFiles.sumOf { it.verifiedBytes }, journal.totalBytes
                                ).also(onStateChanged)
                            }

                            val commitResult = try {
                                handle.commit() // calls fd.sync() + atomic rename / IS_PENDING=0
                            } catch (e: com.example.core.storage.InsufficientStorageException) {
                                handle.pauseAndPreserve()
                                sendFileErrorBestEffort(output, handshake, tid, ResumeErrorCode.INSUFFICIENT_STORAGE.name, e.message.orEmpty())
                                return ResumeSessionState.Failed(
                                    tid, peerName, ResumeErrorCode.INSUFFICIENT_STORAGE,
                                    e.message ?: "Ruang penyimpanan tidak cukup saat menyimpan file akhir.",
                                    mutableFiles.sumOf { it.verifiedBytes }, journal.totalBytes
                                ).also(onStateChanged)
                            } catch (e: com.example.core.storage.MediaStorePublishException) {
                                handle.pauseAndPreserve()
                                sendFileErrorBestEffort(output, handshake, tid, ResumeErrorCode.MEDIACOMMIT_FAILED.name, e.message.orEmpty())
                                return ResumeSessionState.Failed(
                                    tid, peerName, ResumeErrorCode.MEDIACOMMIT_FAILED,
                                    e.message ?: "Gagal memublikasikan file ke folder tujuan.",
                                    mutableFiles.sumOf { it.verifiedBytes }, journal.totalBytes
                                ).also(onStateChanged)
                            } catch (e: com.example.core.storage.AtomicCommitFailedException) {
                                handle.pauseAndPreserve()
                                sendFileErrorBestEffort(output, handshake, tid, ResumeErrorCode.COMMIT_FAILED.name, e.message.orEmpty())
                                return ResumeSessionState.Failed(
                                    tid, peerName, ResumeErrorCode.COMMIT_FAILED,
                                    e.message ?: "Gagal memindahkan file terverifikasi ke tujuan akhir.",
                                    mutableFiles.sumOf { it.verifiedBytes }, journal.totalBytes
                                ).also(onStateChanged)
                            }
                            val savedName = when (commitResult) {
                                is FileCommitResult.Committed -> commitResult.savedDisplayName
                                is FileCommitResult.Skipped -> commitResult.displayName
                            }
                            savedNames.add(savedName)
                            mutableFiles[fileIdx] = fileMeta.copy(
                                verifiedBytes = fileMeta.sizeBytes,
                                verifiedChunkHashes = updatedHashes.toList(),
                                sourceFingerprintSha256 = actualFullSha,
                                isCompletedAndCommitted = true,
                                savedDisplayName = savedName
                            )
                            currentJournal = currentJournal.copy(
                                files = mutableFiles,
                                completedFileCount = mutableFiles.count { it.isCompletedAndCommitted },
                                totalBytesTransferred = mutableFiles.sumOf { it.verifiedBytes },
                                lastUpdatedAtMillis = clock()
                            )
                            recoveryStore.saveResumableJournal(currentJournal)

                            TransferProtocol.writeFrame(
                                output,
                                ProtocolFrame(
                                    type = ProtocolMessageType.FILE_VERIFIED,
                                    deviceId = handshake.localDeviceId,
                                    sessionId = handshake.sessionId,
                                    requestId = tid,
                                    payload = TransferProtocol.encodeFields(fileMeta.fileId, savedName, actualFullSha)
                                )
                            )
                            fileDone = true
                        }

                        ProtocolMessageType.TRANSFER_CANCEL -> {
                            handle.pauseAndPreserve()
                            val cancelledJournal = currentJournal.copy(
                                files = mutableFiles,
                                status = TransferResumeStatus.WAITING_RECONNECT,
                                lastUpdatedAtMillis = clock()
                            )
                            recoveryStore.saveResumableJournal(cancelledJournal)
                            return ResumeSessionState.Cancelled(
                                tid, peerName, cancelledJournal.verifiedBytes, cancelledJournal.totalBytes
                            ).also(onStateChanged)
                        }

                        else -> {
                            handle.pauseAndPreserve()
                            return ResumeSessionState.Failed(
                                tid, peerName, ResumeErrorCode.METADATA_MISMATCH,
                                "Frame tak terduga saat menerima chunk resume.",
                                mutableFiles.sumOf { it.verifiedBytes }, journal.totalBytes
                            ).also(onStateChanged)
                        }
                    }
                }
            } catch (e: IOException) {
                handle.pauseAndPreserve()
                return markPausedAndFail(
                    currentJournal.copy(files = mutableFiles), recoveryStore, tid, peerName,
                    ResumeErrorCode.DISCONNECTED, "Koneksi terputus saat menerima file; bagian terverifikasi disimpan.",
                    onStateChanged
                )
            }
        }

        // All files verified & committed atomically -> clear resumable journal!
        recoveryStore.removeResumableJournal(tid)
        return ResumeSessionState.Completed(
            transferId = tid,
            peerName = peerName,
            completedFileCount = mutableFiles.size,
            totalFileCount = mutableFiles.size,
            totalBytes = journal.totalBytes,
            skippedVerifiedChunks = skippedVerifiedChunks,
            resentChunks = receivedChunks,
            savedFileNames = savedNames
        ).also(onStateChanged)
    }

    private suspend fun markPausedAndFail(
        journal: ActiveTransferJournal,
        recoveryStore: TransferRecoveryStore,
        transferId: String,
        peerName: String,
        errorCode: ResumeErrorCode,
        message: String,
        onStateChanged: (ResumeSessionState) -> Unit
    ): ResumeSessionState {
        val paused = journal.copy(
            status = TransferResumeStatus.WAITING_RECONNECT,
            lastUpdatedAtMillis = clock()
        )
        runCatching { recoveryStore.saveResumableJournal(paused) }
        return ResumeSessionState.Failed(
            transferId = transferId,
            peerName = peerName,
            errorCode = errorCode,
            message = message,
            verifiedBytes = paused.verifiedBytes,
            totalBytes = paused.totalBytes
        ).also(onStateChanged)
    }

    private fun cappedPercent(verifiedBytes: Long, totalBytes: Long, isCompleted: Boolean): Int {
        if (totalBytes <= 0L) return if (isCompleted) 100 else 0
        val raw = ((verifiedBytes.toDouble() / totalBytes.toDouble()) * 100.0).toInt().coerceIn(0, 100)
        return if (!isCompleted && raw >= 100) 99 else raw
    }

    private fun sendStatusError(
        output: OutputStream,
        handshake: ResumeHandshakeContext,
        transferId: String,
        code: ResumeErrorCode,
        message: String
    ) {
        runCatching {
            TransferProtocol.writeFrame(
                output,
                ProtocolFrame(
                    type = ProtocolMessageType.RESUME_STATUS_RESPONSE,
                    deviceId = handshake.localDeviceId,
                    sessionId = handshake.sessionId,
                    requestId = transferId,
                    payload = ResumeProtocolCodec.encodeStatusResponse(
                        ResumeStatusResponsePayload(false, code.name, message, "", emptyList())
                    )
                )
            )
        }
    }

    private fun sendReady(
        output: OutputStream,
        handshake: ResumeHandshakeContext,
        transferId: String,
        accepted: Boolean,
        code: ResumeErrorCode?,
        message: String
    ) {
        runCatching {
            TransferProtocol.writeFrame(
                output,
                ProtocolFrame(
                    type = ProtocolMessageType.RESUME_READY,
                    deviceId = handshake.localDeviceId,
                    sessionId = handshake.sessionId,
                    requestId = transferId,
                    payload = ResumeProtocolCodec.encodeReady(
                        ResumeReadyPayload(accepted, code?.name.orEmpty(), message)
                    )
                )
            )
        }
    }

    private fun sendFileErrorBestEffort(
        output: OutputStream,
        handshake: ResumeHandshakeContext,
        transferId: String,
        errorCode: String,
        reason: String
    ) {
        runCatching {
            TransferProtocol.writeFrame(
                output,
                ProtocolFrame(
                    type = ProtocolMessageType.FILE_ERROR,
                    deviceId = handshake.localDeviceId,
                    sessionId = handshake.sessionId,
                    requestId = transferId,
                    payload = TransferProtocol.encodeFields(errorCode, reason)
                )
            )
        }
    }

    private fun sendCancelBestEffort(
        output: OutputStream,
        handshake: ResumeHandshakeContext,
        transferId: String,
        reason: String
    ) {
        runCatching {
            TransferProtocol.writeFrame(
                output,
                ProtocolFrame(
                    type = ProtocolMessageType.TRANSFER_CANCEL,
                    deviceId = handshake.localDeviceId,
                    sessionId = handshake.sessionId,
                    requestId = transferId,
                    payload = TransferProtocol.encodeFields(reason.ifBlank { "Dibatalkan." })
                )
            )
        }
    }
}

package com.example.core.network.tcp

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets

enum class ProtocolErrorCode {
    BAD_MAGIC,
    UNSUPPORTED_VERSION,
    UNKNOWN_MESSAGE_TYPE,
    PAYLOAD_TOO_LARGE,
    MALFORMED_PAYLOAD,
    UNEXPECTED_EOF
}

class ProtocolException(
    val errorCode: ProtocolErrorCode,
    message: String,
    cause: Throwable? = null
) : IOException(message, cause)

enum class ProtocolMessageType(val code: Byte) {
    HELLO(1),
    HELLO_ACK(2),
    SESSION_REQUEST(3),
    SESSION_APPROVE(4),
    SESSION_REJECT(5),
    AUTH_CONFIRM(6),
    AUTH_OK(7),
    AUTH_FAIL(8),
    HEARTBEAT_PING(9),
    HEARTBEAT_PONG(10),
    DISCONNECT(11),
    ERROR(12),
    // Stage 3B real file transfer streaming frames
    TRANSFER_MANIFEST(13),
    TRANSFER_APPROVE(14),
    TRANSFER_REJECT(15),
    FILE_START(16),
    FILE_CHUNK(17),
    FILE_END(18),
    FILE_VERIFIED(19),
    FILE_ERROR(20),
    TRANSFER_CANCEL(21),
    // Stage 3C TLS peer verification confirmation frames
    CODE_VERIFY_CONFIRM(22),
    CODE_VERIFY_REJECT(23),
    // Stage 4B optional capability-negotiated resumable transfer frames (v1 wire framing unchanged)
    RESUME_MANIFEST(24),
    RESUME_STATUS_RESPONSE(25),
    RESUME_AUTH_PROOF(26),
    RESUME_READY(27),
    // Stage 5B optional folder transfer frames (chunked to respect MAX_PAYLOAD_BYTES)
    FOLDER_MANIFEST(28),
    FOLDER_RESUME_STATUS(29);

    companion object {
        fun fromCode(code: Byte): ProtocolMessageType? =
            entries.firstOrNull { it.code == code }
    }
}

/**
 * Binary-safe length-prefixed protocol frame.
 * Never uses line-based readLine() parsing.
 */
data class ProtocolFrame(
    val protocolVersion: Int = TransferProtocol.CURRENT_VERSION,
    val type: ProtocolMessageType,
    val deviceId: String,
    val sessionId: String,
    val requestId: String,
    val payload: ByteArray = ByteArray(0)
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ProtocolFrame) return false
        return protocolVersion == other.protocolVersion &&
            type == other.type &&
            deviceId == other.deviceId &&
            sessionId == other.sessionId &&
            requestId == other.requestId &&
            payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var result = protocolVersion
        result = 31 * result + type.hashCode()
        result = 31 * result + deviceId.hashCode()
        result = 31 * result + sessionId.hashCode()
        result = 31 * result + requestId.hashCode()
        result = 31 * result + payload.contentHashCode()
        return result
    }
}

/**
 * ShareLish v1 framed wire protocol:
 *   [4 bytes magic: "SLSH"]
 *   [2 bytes protocolVersion: uint16]
 *   [1 byte messageType]
 *   [4 bytes bodyLength: uint32 bounded by MAX_FRAME_BODY_BYTES]
 *   [body: length-prefixed UTF-8 deviceId, sessionId, requestId, and raw payload bytes]
 */
object TransferProtocol {
    const val MAGIC: Int = 0x534C5348 // "SLSH"
    const val CURRENT_VERSION: Int = 1
    const val MAX_ID_BYTES: Int = 128
    const val MAX_PAYLOAD_BYTES: Int = 257 * 1024 // Bounds control & 256 KiB binary FILE_CHUNK frames safely
    const val MAX_FRAME_BODY_BYTES: Int = MAX_PAYLOAD_BYTES + (MAX_ID_BYTES * 4) + 32

    fun writeFrame(outputStream: OutputStream, frame: ProtocolFrame) {
        if (frame.protocolVersion != CURRENT_VERSION) {
            throw ProtocolException(
                ProtocolErrorCode.UNSUPPORTED_VERSION,
                "Unsupported protocol version: ${frame.protocolVersion}"
            )
        }
        if (frame.payload.size > MAX_PAYLOAD_BYTES) {
            throw ProtocolException(
                ProtocolErrorCode.PAYLOAD_TOO_LARGE,
                "Payload exceeds maximum allowed size (${frame.payload.size} > $MAX_PAYLOAD_BYTES)"
            )
        }

        val bodyStream = ByteArrayOutputStream()
        val bodyWriter = DataOutputStream(bodyStream)
        writeBoundedString(bodyWriter, frame.deviceId, MAX_ID_BYTES)
        writeBoundedString(bodyWriter, frame.sessionId, MAX_ID_BYTES)
        writeBoundedString(bodyWriter, frame.requestId, MAX_ID_BYTES)
        bodyWriter.writeInt(frame.payload.size)
        bodyWriter.write(frame.payload)
        bodyWriter.flush()
        val bodyBytes = bodyStream.toByteArray()

        if (bodyBytes.size > MAX_FRAME_BODY_BYTES) {
            throw ProtocolException(
                ProtocolErrorCode.PAYLOAD_TOO_LARGE,
                "Frame body exceeds limit: ${bodyBytes.size}"
            )
        }

        val headerWriter = DataOutputStream(outputStream)
        headerWriter.writeInt(MAGIC)
        headerWriter.writeShort(frame.protocolVersion)
        headerWriter.writeByte(frame.type.code.toInt())
        headerWriter.writeInt(bodyBytes.size)
        headerWriter.write(bodyBytes)
        headerWriter.flush()
    }

    fun readFrame(
        inputStream: InputStream,
        maxPayloadBytes: Int = MAX_PAYLOAD_BYTES
    ): ProtocolFrame {
        val reader = DataInputStream(inputStream)
        val magic = try {
            reader.readInt()
        } catch (e: EOFException) {
            throw ProtocolException(ProtocolErrorCode.UNEXPECTED_EOF, "Connection closed", e)
        }

        if (magic != MAGIC) {
            throw ProtocolException(
                ProtocolErrorCode.BAD_MAGIC,
                "Invalid protocol magic header"
            )
        }

        val version = try {
            reader.readUnsignedShort()
        } catch (e: EOFException) {
            throw ProtocolException(ProtocolErrorCode.UNEXPECTED_EOF, "Truncated version", e)
        }

        if (version != CURRENT_VERSION) {
            throw ProtocolException(
                ProtocolErrorCode.UNSUPPORTED_VERSION,
                "Versi protokol tidak kompatibel (v$version)."
            )
        }

        val typeCode = try {
            reader.readByte()
        } catch (e: EOFException) {
            throw ProtocolException(ProtocolErrorCode.UNEXPECTED_EOF, "Truncated message type", e)
        }

        val type = ProtocolMessageType.fromCode(typeCode)
            ?: throw ProtocolException(
                ProtocolErrorCode.UNKNOWN_MESSAGE_TYPE,
                "Unknown message type code: $typeCode"
            )

        val bodyLength = try {
            reader.readInt()
        } catch (e: EOFException) {
            throw ProtocolException(ProtocolErrorCode.UNEXPECTED_EOF, "Truncated body length", e)
        }

        val maxBody = maxPayloadBytes + (MAX_ID_BYTES * 4) + 32
        if (bodyLength < 0 || bodyLength > maxBody) {
            throw ProtocolException(
                ProtocolErrorCode.PAYLOAD_TOO_LARGE,
                "Invalid frame body length: $bodyLength"
            )
        }

        val bodyBytes = ByteArray(bodyLength)
        try {
            reader.readFully(bodyBytes)
        } catch (e: EOFException) {
            throw ProtocolException(ProtocolErrorCode.UNEXPECTED_EOF, "Truncated frame body", e)
        }

        val bodyReader = DataInputStream(ByteArrayInputStream(bodyBytes))
        val deviceId = readBoundedString(bodyReader, MAX_ID_BYTES)
        val sessionId = readBoundedString(bodyReader, MAX_ID_BYTES)
        val requestId = readBoundedString(bodyReader, MAX_ID_BYTES)

        val payloadLength = try {
            bodyReader.readInt()
        } catch (e: EOFException) {
            throw ProtocolException(ProtocolErrorCode.MALFORMED_PAYLOAD, "Missing payload length", e)
        }

        if (payloadLength < 0 || payloadLength > maxPayloadBytes) {
            throw ProtocolException(
                ProtocolErrorCode.PAYLOAD_TOO_LARGE,
                "Invalid payload length: $payloadLength"
            )
        }

        val payload = ByteArray(payloadLength)
        try {
            bodyReader.readFully(payload)
        } catch (e: EOFException) {
            throw ProtocolException(ProtocolErrorCode.MALFORMED_PAYLOAD, "Truncated payload", e)
        }

        if (bodyReader.available() != 0) {
            throw ProtocolException(
                ProtocolErrorCode.MALFORMED_PAYLOAD,
                "Unexpected trailing bytes in frame body"
            )
        }

        return ProtocolFrame(
            protocolVersion = version,
            type = type,
            deviceId = deviceId,
            sessionId = sessionId,
            requestId = requestId,
            payload = payload
        )
    }

    /**
     * Encodes structured UTF-8 string fields cleanly inside a control payload using length prefixes.
     */
    fun encodeFields(vararg fields: String): ByteArray {
        val baos = ByteArrayOutputStream()
        val dos = DataOutputStream(baos)
        dos.writeInt(fields.size)
        fields.forEach { writeBoundedString(dos, it, 4096) }
        dos.flush()
        return baos.toByteArray()
    }

    fun decodeFields(payload: ByteArray, expectedCount: Int? = null): List<String> {
        val dis = DataInputStream(ByteArrayInputStream(payload))
        val count = try {
            dis.readInt()
        } catch (e: EOFException) {
            throw ProtocolException(ProtocolErrorCode.MALFORMED_PAYLOAD, "Missing field count", e)
        }
        if (count < 0 || count > 32) {
            throw ProtocolException(ProtocolErrorCode.MALFORMED_PAYLOAD, "Invalid field count: $count")
        }
        if (expectedCount != null && count != expectedCount) {
            throw ProtocolException(
                ProtocolErrorCode.MALFORMED_PAYLOAD,
                "Expected $expectedCount fields, got $count"
            )
        }
        return buildList(count) {
            repeat(count) {
                add(readBoundedString(dis, 4096))
            }
        }
    }

    private fun writeBoundedString(dos: DataOutputStream, value: String, maxBytes: Int) {
        val bytes = value.toByteArray(StandardCharsets.UTF_8)
        if (bytes.size > maxBytes) {
            throw ProtocolException(
                ProtocolErrorCode.PAYLOAD_TOO_LARGE,
                "String field exceeds max size (${bytes.size} > $maxBytes)"
            )
        }
        dos.writeInt(bytes.size)
        dos.write(bytes)
    }

    private fun readBoundedString(dis: DataInputStream, maxBytes: Int): String {
        val length = try {
            dis.readInt()
        } catch (e: EOFException) {
            throw ProtocolException(ProtocolErrorCode.MALFORMED_PAYLOAD, "Missing string length", e)
        }
        if (length < 0 || length > maxBytes) {
            throw ProtocolException(
                ProtocolErrorCode.MALFORMED_PAYLOAD,
                "String length out of bounds: $length"
            )
        }
        val bytes = ByteArray(length)
        try {
            dis.readFully(bytes)
        } catch (e: EOFException) {
            throw ProtocolException(ProtocolErrorCode.MALFORMED_PAYLOAD, "Truncated string field", e)
        }
        return String(bytes, StandardCharsets.UTF_8)
    }

    internal fun readIntFrom(buf: ByteArray, offset: Int): Int {
        return ((buf[offset].toInt() and 0xFF) shl 24) or
            ((buf[offset + 1].toInt() and 0xFF) shl 16) or
            ((buf[offset + 2].toInt() and 0xFF) shl 8) or
            (buf[offset + 3].toInt() and 0xFF)
    }

    internal fun readUnsignedShortFrom(buf: ByteArray, offset: Int): Int {
        return ((buf[offset].toInt() and 0xFF) shl 8) or
            (buf[offset + 1].toInt() and 0xFF)
    }

    internal fun readLongFrom(buf: ByteArray, offset: Int): Long {
        return ((buf[offset].toLong() and 0xFFL) shl 56) or
            ((buf[offset + 1].toLong() and 0xFFL) shl 48) or
            ((buf[offset + 2].toLong() and 0xFFL) shl 40) or
            ((buf[offset + 3].toLong() and 0xFFL) shl 32) or
            ((buf[offset + 4].toLong() and 0xFFL) shl 24) or
            ((buf[offset + 5].toLong() and 0xFFL) shl 16) or
            ((buf[offset + 6].toLong() and 0xFFL) shl 8) or
            (buf[offset + 7].toLong() and 0xFFL)
    }

    internal fun writeIntTo(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value ushr 24).toByte()
        buf[offset + 1] = (value ushr 16).toByte()
        buf[offset + 2] = (value ushr 8).toByte()
        buf[offset + 3] = value.toByte()
    }

    internal fun writeShortTo(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value ushr 8).toByte()
        buf[offset + 1] = value.toByte()
    }

    internal fun writeLongTo(buf: ByteArray, offset: Int, value: Long) {
        buf[offset] = (value ushr 56).toByte()
        buf[offset + 1] = (value ushr 48).toByte()
        buf[offset + 2] = (value ushr 40).toByte()
        buf[offset + 3] = (value ushr 32).toByte()
        buf[offset + 4] = (value ushr 24).toByte()
        buf[offset + 5] = (value ushr 16).toByte()
        buf[offset + 6] = (value ushr 8).toByte()
        buf[offset + 7] = value.toByte()
    }

    internal fun readFully(input: InputStream, dest: ByteArray, offset: Int, length: Int) {
        var total = 0
        while (total < length) {
            val read = input.read(dest, offset + total, length - total)
            if (read < 0) {
                throw EOFException("Unexpected end of stream after $total/$length bytes")
            }
            total += read
        }
    }

    internal const val HEADER_SIZE_BYTES: Int = 11 // 4 magic + 2 version + 1 type + 4 bodyLength
}

/**
 * Reusable single-buffer writer for ShareLish v1 `FILE_CHUNK` frames.
 * Emits the exact same wire bytes as [TransferProtocol.writeFrame] with zero per-chunk
 * heap allocations and a single `output.write(buffer, 0, totalLength)` call.
 */
class FrameWriteBuffer(initialCapacity: Int = 72 * 1024) {
    private var buffer = ByteArray(initialCapacity.coerceAtLeast(1024))

    fun writeFileChunkFrame(
        output: OutputStream,
        deviceIdBytes: ByteArray,
        sessionIdBytes: ByteArray,
        requestIdBytes: ByteArray,
        fileIdBytes: ByteArray,
        chunkIndex: Long,
        data: ByteArray,
        dataLength: Int,
        flush: Boolean = false
    ) {
        if (deviceIdBytes.size > TransferProtocol.MAX_ID_BYTES ||
            sessionIdBytes.size > TransferProtocol.MAX_ID_BYTES ||
            requestIdBytes.size > TransferProtocol.MAX_ID_BYTES
        ) {
            throw ProtocolException(
                ProtocolErrorCode.PAYLOAD_TOO_LARGE,
                "Frame ID field exceeds max size"
            )
        }
        val payloadLength = 4 + fileIdBytes.size + 8 + 4 + dataLength
        if (payloadLength > TransferProtocol.MAX_PAYLOAD_BYTES) {
            throw ProtocolException(
                ProtocolErrorCode.PAYLOAD_TOO_LARGE,
                "Chunk payload exceeds maximum allowed size ($payloadLength > ${TransferProtocol.MAX_PAYLOAD_BYTES})"
            )
        }
        val bodyLength = 4 + deviceIdBytes.size +
            4 + sessionIdBytes.size +
            4 + requestIdBytes.size +
            4 + payloadLength
        if (bodyLength > TransferProtocol.MAX_FRAME_BODY_BYTES) {
            throw ProtocolException(
                ProtocolErrorCode.PAYLOAD_TOO_LARGE,
                "Chunk frame body exceeds limit: $bodyLength"
            )
        }

        val totalLength = TransferProtocol.HEADER_SIZE_BYTES + bodyLength
        if (buffer.size < totalLength) {
            buffer = ByteArray(totalLength)
        }
        val out = buffer
        var pos = 0

        // 11-byte header
        TransferProtocol.writeIntTo(out, pos, TransferProtocol.MAGIC); pos += 4
        TransferProtocol.writeShortTo(out, pos, TransferProtocol.CURRENT_VERSION); pos += 2
        out[pos++] = ProtocolMessageType.FILE_CHUNK.code
        TransferProtocol.writeIntTo(out, pos, bodyLength); pos += 4

        // Frame envelope IDs
        TransferProtocol.writeIntTo(out, pos, deviceIdBytes.size); pos += 4
        System.arraycopy(deviceIdBytes, 0, out, pos, deviceIdBytes.size); pos += deviceIdBytes.size

        TransferProtocol.writeIntTo(out, pos, sessionIdBytes.size); pos += 4
        System.arraycopy(sessionIdBytes, 0, out, pos, sessionIdBytes.size); pos += sessionIdBytes.size

        TransferProtocol.writeIntTo(out, pos, requestIdBytes.size); pos += 4
        System.arraycopy(requestIdBytes, 0, out, pos, requestIdBytes.size); pos += requestIdBytes.size

        // Chunk payload header + bytes
        TransferProtocol.writeIntTo(out, pos, payloadLength); pos += 4
        TransferProtocol.writeIntTo(out, pos, fileIdBytes.size); pos += 4
        System.arraycopy(fileIdBytes, 0, out, pos, fileIdBytes.size); pos += fileIdBytes.size
        TransferProtocol.writeLongTo(out, pos, chunkIndex); pos += 8
        TransferProtocol.writeIntTo(out, pos, dataLength); pos += 4
        System.arraycopy(data, 0, out, pos, dataLength); pos += dataLength

        output.write(out, 0, pos)
        if (flush) {
            output.flush()
        }
    }
}

/**
 * View into a [FrameReadBuffer]'s backing array valid ONLY until the next [FrameReadBuffer.readNext] call.
 * For `FILE_CHUNK` streaming, consumers read directly from [body] at `[payloadOffset, payloadOffset + payloadLength)`.
 */
class ReusableProtocolFrame(
    var type: ProtocolMessageType = ProtocolMessageType.ERROR,
    var body: ByteArray = ByteArray(0),
    var deviceIdOffset: Int = 0,
    var deviceIdLength: Int = 0,
    var sessionIdOffset: Int = 0,
    var sessionIdLength: Int = 0,
    var requestIdOffset: Int = 0,
    var requestIdLength: Int = 0,
    var payloadOffset: Int = 0,
    var payloadLength: Int = 0
) {
    fun copyPayload(): ByteArray {
        val copy = ByteArray(payloadLength)
        System.arraycopy(body, payloadOffset, copy, 0, payloadLength)
        return copy
    }

    fun toProtocolFrame(): ProtocolFrame = ProtocolFrame(
        protocolVersion = TransferProtocol.CURRENT_VERSION,
        type = type,
        deviceId = String(body, deviceIdOffset, deviceIdLength, StandardCharsets.UTF_8),
        sessionId = String(body, sessionIdOffset, sessionIdLength, StandardCharsets.UTF_8),
        requestId = String(body, requestIdOffset, requestIdLength, StandardCharsets.UTF_8),
        payload = copyPayload()
    )
}

/**
 * Reusable single-buffer reader for ShareLish v1 frames.
 * Reads the exact same wire layout as [TransferProtocol.readFrame] with zero per-chunk
 * heap allocations for high-throughput `FILE_CHUNK` streaming.
 */
class FrameReadBuffer(initialCapacity: Int = 72 * 1024) {
    private val header = ByteArray(TransferProtocol.HEADER_SIZE_BYTES)
    private var body = ByteArray(initialCapacity.coerceAtLeast(1024))
    private val reusableFrame = ReusableProtocolFrame()

    fun readNext(
        inputStream: InputStream,
        maxPayloadBytes: Int = TransferProtocol.MAX_PAYLOAD_BYTES
    ): ReusableProtocolFrame {
        try {
            TransferProtocol.readFully(inputStream, header, 0, TransferProtocol.HEADER_SIZE_BYTES)
        } catch (e: EOFException) {
            throw ProtocolException(ProtocolErrorCode.UNEXPECTED_EOF, "Connection closed", e)
        }

        val magic = TransferProtocol.readIntFrom(header, 0)
        if (magic != TransferProtocol.MAGIC) {
            throw ProtocolException(ProtocolErrorCode.BAD_MAGIC, "Invalid protocol magic header")
        }

        val version = TransferProtocol.readUnsignedShortFrom(header, 4)
        if (version != TransferProtocol.CURRENT_VERSION) {
            throw ProtocolException(
                ProtocolErrorCode.UNSUPPORTED_VERSION,
                "Versi protokol tidak kompatibel (v$version)."
            )
        }

        val typeCode = header[6]
        val type = ProtocolMessageType.fromCode(typeCode)
            ?: throw ProtocolException(
                ProtocolErrorCode.UNKNOWN_MESSAGE_TYPE,
                "Unknown message type code: $typeCode"
            )

        val bodyLength = TransferProtocol.readIntFrom(header, 7)
        val maxBody = maxPayloadBytes + (TransferProtocol.MAX_ID_BYTES * 4) + 32
        if (bodyLength < 0 || bodyLength > maxBody) {
            throw ProtocolException(
                ProtocolErrorCode.PAYLOAD_TOO_LARGE,
                "Invalid frame body length: $bodyLength"
            )
        }

        if (body.size < bodyLength) {
            body = ByteArray(bodyLength)
        }
        try {
            TransferProtocol.readFully(inputStream, body, 0, bodyLength)
        } catch (e: EOFException) {
            throw ProtocolException(ProtocolErrorCode.UNEXPECTED_EOF, "Truncated frame body", e)
        }

        var pos = 0
        fun nextBoundedSpan(maxBytes: Int): Pair<Int, Int> {
            if (pos + 4 > bodyLength) {
                throw ProtocolException(ProtocolErrorCode.MALFORMED_PAYLOAD, "Missing string length")
            }
            val len = TransferProtocol.readIntFrom(body, pos)
            pos += 4
            if (len < 0 || len > maxBytes || pos + len > bodyLength) {
                throw ProtocolException(ProtocolErrorCode.MALFORMED_PAYLOAD, "String length out of bounds: $len")
            }
            val offset = pos
            pos += len
            return offset to len
        }

        val (devOff, devLen) = nextBoundedSpan(TransferProtocol.MAX_ID_BYTES)
        val (sessOff, sessLen) = nextBoundedSpan(TransferProtocol.MAX_ID_BYTES)
        val (reqOff, reqLen) = nextBoundedSpan(TransferProtocol.MAX_ID_BYTES)

        if (pos + 4 > bodyLength) {
            throw ProtocolException(ProtocolErrorCode.MALFORMED_PAYLOAD, "Missing payload length")
        }
        val payloadLength = TransferProtocol.readIntFrom(body, pos)
        pos += 4
        if (payloadLength < 0 || payloadLength > maxPayloadBytes) {
            throw ProtocolException(ProtocolErrorCode.PAYLOAD_TOO_LARGE, "Invalid payload length: $payloadLength")
        }
        if (pos + payloadLength != bodyLength) {
            throw ProtocolException(
                ProtocolErrorCode.MALFORMED_PAYLOAD,
                "Malformed payload length or trailing bytes in frame body"
            )
        }

        reusableFrame.type = type
        reusableFrame.body = body
        reusableFrame.deviceIdOffset = devOff
        reusableFrame.deviceIdLength = devLen
        reusableFrame.sessionIdOffset = sessOff
        reusableFrame.sessionIdLength = sessLen
        reusableFrame.requestIdOffset = reqOff
        reusableFrame.requestIdLength = reqLen
        reusableFrame.payloadOffset = pos
        reusableFrame.payloadLength = payloadLength
        return reusableFrame
    }
}


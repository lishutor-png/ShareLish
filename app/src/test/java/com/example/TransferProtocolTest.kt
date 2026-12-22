package com.example

import com.example.core.network.tcp.ProtocolErrorCode
import com.example.core.network.tcp.ProtocolException
import com.example.core.network.tcp.ProtocolFrame
import com.example.core.network.tcp.ProtocolMessageType
import com.example.core.network.tcp.TransferProtocol
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class TransferProtocolTest {

    @Test
    fun `round trips framed message with binary payload accurately`() {
        val binaryPayload = byteArrayOf(0x00, 0x0A, 0x0D, 0x7F, -1, 42)
        val original = ProtocolFrame(
            protocolVersion = TransferProtocol.CURRENT_VERSION,
            type = ProtocolMessageType.SESSION_REQUEST,
            deviceId = "dev_abc123",
            sessionId = "sess_xyz789",
            requestId = "req_001",
            payload = binaryPayload
        )
        val out = ByteArrayOutputStream()
        TransferProtocol.writeFrame(out, original)

        val decoded = TransferProtocol.readFrame(ByteArrayInputStream(out.toByteArray()))
        assertEquals(original, decoded)
    }

    @Test
    fun `encodes and decodes structured UTF-8 fields with special characters`() {
        val encoded = TransferProtocol.encodeFields("HP Budi • Studio", "nonce+/=123")
        val decoded = TransferProtocol.decodeFields(encoded, expectedCount = 2)
        assertEquals(listOf("HP Budi • Studio", "nonce+/=123"), decoded)
    }

    @Test
    fun `rejects invalid magic header`() {
        val baos = ByteArrayOutputStream()
        val dos = DataOutputStream(baos)
        dos.writeInt(0x11223344)
        dos.writeShort(TransferProtocol.CURRENT_VERSION)
        dos.writeByte(ProtocolMessageType.HELLO.code.toInt())
        dos.writeInt(0)
        dos.flush()

        val ex = assertThrows(ProtocolException::class.java) {
            TransferProtocol.readFrame(ByteArrayInputStream(baos.toByteArray()))
        }
        assertEquals(ProtocolErrorCode.BAD_MAGIC, ex.errorCode)
    }

    @Test
    fun `rejects unsupported protocol version`() {
        val baos = ByteArrayOutputStream()
        val dos = DataOutputStream(baos)
        dos.writeInt(TransferProtocol.MAGIC)
        dos.writeShort(99)
        dos.writeByte(ProtocolMessageType.HELLO.code.toInt())
        dos.writeInt(0)
        dos.flush()

        val ex = assertThrows(ProtocolException::class.java) {
            TransferProtocol.readFrame(ByteArrayInputStream(baos.toByteArray()))
        }
        assertEquals(ProtocolErrorCode.UNSUPPORTED_VERSION, ex.errorCode)
    }

    @Test
    fun `rejects unknown message type code`() {
        val baos = ByteArrayOutputStream()
        val dos = DataOutputStream(baos)
        dos.writeInt(TransferProtocol.MAGIC)
        dos.writeShort(TransferProtocol.CURRENT_VERSION)
        dos.writeByte(120)
        dos.writeInt(0)
        dos.flush()

        val ex = assertThrows(ProtocolException::class.java) {
            TransferProtocol.readFrame(ByteArrayInputStream(baos.toByteArray()))
        }
        assertEquals(ProtocolErrorCode.UNKNOWN_MESSAGE_TYPE, ex.errorCode)
    }

    @Test
    fun `rejects oversized payload on write and read`() {
        val oversized = ByteArray(TransferProtocol.MAX_PAYLOAD_BYTES + 1)
        val out = ByteArrayOutputStream()
        val writeEx = assertThrows(ProtocolException::class.java) {
            TransferProtocol.writeFrame(
                out,
                ProtocolFrame(
                    type = ProtocolMessageType.HELLO,
                    deviceId = "d1",
                    sessionId = "s1",
                    requestId = "r1",
                    payload = oversized
                )
            )
        }
        assertEquals(ProtocolErrorCode.PAYLOAD_TOO_LARGE, writeEx.errorCode)

        val raw = ByteArrayOutputStream()
        val dos = DataOutputStream(raw)
        dos.writeInt(TransferProtocol.MAGIC)
        dos.writeShort(TransferProtocol.CURRENT_VERSION)
        dos.writeByte(ProtocolMessageType.HELLO.code.toInt())
        dos.writeInt(TransferProtocol.MAX_FRAME_BODY_BYTES + 500)
        dos.flush()

        val readEx = assertThrows(ProtocolException::class.java) {
            TransferProtocol.readFrame(ByteArrayInputStream(raw.toByteArray()))
        }
        assertEquals(ProtocolErrorCode.PAYLOAD_TOO_LARGE, readEx.errorCode)
    }

    @Test
    fun `rejects truncated frame stream`() {
        val partial = ByteArrayOutputStream().apply {
            DataOutputStream(this).apply {
                writeInt(TransferProtocol.MAGIC)
                writeShort(TransferProtocol.CURRENT_VERSION)
                flush()
            }
        }.toByteArray()

        val ex = assertThrows(ProtocolException::class.java) {
            TransferProtocol.readFrame(ByteArrayInputStream(partial))
        }
        assertEquals(ProtocolErrorCode.UNEXPECTED_EOF, ex.errorCode)
    }

    @Test
    fun `rejects trailing bytes inside frame body`() {
        val body = ByteArrayOutputStream().apply {
            DataOutputStream(this).apply {
                writeInt(1); write("a".toByteArray())
                writeInt(1); write("b".toByteArray())
                writeInt(1); write("c".toByteArray())
                writeInt(0)
                writeByte(0x7F) // unexpected trailing byte
                flush()
            }
        }.toByteArray()

        val frameBytes = ByteArrayOutputStream().apply {
            DataOutputStream(this).apply {
                writeInt(TransferProtocol.MAGIC)
                writeShort(TransferProtocol.CURRENT_VERSION)
                writeByte(ProtocolMessageType.HELLO.code.toInt())
                writeInt(body.size)
                write(body)
                flush()
            }
        }.toByteArray()

        val ex = assertThrows(ProtocolException::class.java) {
            TransferProtocol.readFrame(ByteArrayInputStream(frameBytes))
        }
        assertEquals(ProtocolErrorCode.MALFORMED_PAYLOAD, ex.errorCode)
    }
}

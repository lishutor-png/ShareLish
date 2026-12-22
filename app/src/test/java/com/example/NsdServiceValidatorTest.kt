package com.example

import com.example.core.network.nsd.InvalidServiceReason
import com.example.core.network.nsd.NsdServiceValidator
import com.example.core.network.nsd.ResolvedNsdService
import com.example.core.network.nsd.ServiceValidationResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NsdServiceValidatorTest {

    private val validator = NsdServiceValidator(supportedProtocolVersion = "1")

    private fun validResolved(
        serviceName: String = "Pixel Peer",
        serviceType: String = "_sharelish._tcp.",
        host: String = "192.168.1.42",
        port: Int = 45000,
        attrs: Map<String, String> = mapOf("v" to "1", "id" to "peer1234abcd", "name" to "Pixel Peer")
    ) = ResolvedNsdService(
        serviceName = serviceName,
        serviceType = serviceType,
        hostAddress = host,
        port = port,
        attributes = attrs
    )

    @Test
    fun `accepts valid compatible ShareLish service`() {
        val result = validator.validateResolvedService(
            resolved = validResolved(),
            ownDeviceId = "own9999xyz",
            nowMillis = 1234L
        )
        assertTrue(result is ServiceValidationResult.Valid)
        val device = (result as ServiceValidationResult.Valid).device
        assertEquals("peer1234abcd", device.deviceId)
        assertEquals("Pixel Peer", device.displayName)
        assertEquals("192.168.1.42", device.hostAddress)
        assertEquals(45000, device.port)
        assertEquals("1", device.protocolVersion)
        assertTrue(device.isOnline)
        assertTrue(device.isReadyToReceive)
    }

    @Test
    fun `rejects unsupported service type`() {
        val result = validator.validateResolvedService(
            resolved = validResolved(serviceType = "_http._tcp."),
            ownDeviceId = "own9999xyz"
        )
        assertEquals(
            ServiceValidationResult.Invalid(InvalidServiceReason.UNSUPPORTED_SERVICE_TYPE),
            result
        )
    }

    @Test
    fun `rejects missing or incompatible protocol version`() {
        val missingVersion = validator.validateResolvedService(
            resolved = validResolved(attrs = mapOf("id" to "peer1234abcd")),
            ownDeviceId = "own9999xyz"
        )
        assertEquals(
            ServiceValidationResult.Invalid(InvalidServiceReason.MISSING_PROTOCOL_VERSION),
            missingVersion
        )

        val incompatibleVersion = validator.validateResolvedService(
            resolved = validResolved(attrs = mapOf("v" to "2", "id" to "peer1234abcd")),
            ownDeviceId = "own9999xyz"
        )
        assertEquals(
            ServiceValidationResult.Invalid(InvalidServiceReason.INCOMPATIBLE_PROTOCOL_VERSION),
            incompatibleVersion
        )
    }

    @Test
    fun `rejects missing invalid and self device IDs`() {
        assertEquals(
            ServiceValidationResult.Invalid(InvalidServiceReason.MISSING_DEVICE_ID),
            validator.validateResolvedService(
                resolved = validResolved(attrs = mapOf("v" to "1")),
                ownDeviceId = "own9999xyz"
            )
        )

        assertEquals(
            ServiceValidationResult.Invalid(InvalidServiceReason.INVALID_DEVICE_ID),
            validator.validateResolvedService(
                resolved = validResolved(attrs = mapOf("v" to "1", "id" to "bad id!@#")),
                ownDeviceId = "own9999xyz"
            )
        )

        assertEquals(
            ServiceValidationResult.Invalid(InvalidServiceReason.SELF_DEVICE),
            validator.validateResolvedService(
                resolved = validResolved(attrs = mapOf("v" to "1", "id" to "own9999xyz")),
                ownDeviceId = "own9999xyz"
            )
        )
    }

    @Test
    fun `rejects invalid host address and invalid port`() {
        assertEquals(
            ServiceValidationResult.Invalid(InvalidServiceReason.INVALID_HOST_ADDRESS),
            validator.validateResolvedService(
                resolved = validResolved(host = "   "),
                ownDeviceId = "own9999xyz"
            )
        )

        assertEquals(
            ServiceValidationResult.Invalid(InvalidServiceReason.INVALID_PORT),
            validator.validateResolvedService(
                resolved = validResolved(port = 0),
                ownDeviceId = "own9999xyz"
            )
        )

        assertEquals(
            ServiceValidationResult.Invalid(InvalidServiceReason.INVALID_PORT),
            validator.validateResolvedService(
                resolved = validResolved(port = 70000),
                ownDeviceId = "own9999xyz"
            )
        )
    }

    @Test
    fun `normalizes trailing dot local suffix from OEM mDNS stacks`() {
        val result = validator.validateResolvedService(
            resolved = validResolved(serviceType = "_sharelish._tcp.local."),
            ownDeviceId = "own9999xyz",
            nowMillis = 5678L
        )
        assertTrue(result is ServiceValidationResult.Valid)
        val device = (result as ServiceValidationResult.Valid).device
        assertEquals("peer1234abcd", device.deviceId)
        assertEquals("192.168.1.42", device.hostAddress)
        assertEquals(45000, device.port)
    }

    @Test
    fun `rejects loopback and unspecified host addresses`() {
        val badHosts = listOf("0.0.0.0", "::", "::1", "localhost", "127.0.0.1", "127.0.1.1")
        badHosts.forEach { host ->
            assertEquals(
                "Expected INVALID_HOST_ADDRESS for $host",
                ServiceValidationResult.Invalid(InvalidServiceReason.INVALID_HOST_ADDRESS),
                validator.validateResolvedService(
                    resolved = validResolved(host = host),
                    ownDeviceId = "own9999xyz"
                )
            )
        }
    }
}

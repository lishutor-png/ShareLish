package com.example

import com.example.core.network.nsd.NsdServiceConfiguration
import com.example.core.network.nsd.NsdServiceNameSanitizer
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NsdServiceNameSanitizerTest {

    @Test
    fun `replaces special DNS-SD delimiters and collapses whitespace`() {
        val sanitized = NsdServiceNameSanitizer.sanitize("HP.Studio/Kerja:2026 @Lab!")
        assertEquals("HP Studio Kerja 2026 Lab", sanitized)
    }

    @Test
    fun `uses safe fallback when raw name is empty or only punctuation`() {
        assertEquals(
            NsdServiceConfiguration.FALLBACK_SERVICE_NAME,
            NsdServiceNameSanitizer.sanitize("   ...///:::   ")
        )
        assertEquals(
            NsdServiceConfiguration.FALLBACK_SERVICE_NAME,
            NsdServiceNameSanitizer.sanitize("")
        )
    }

    @Test
    fun `truncates multi-byte UTF-8 name within 63 bytes without corrupting characters`() {
        val longEmojiName = "ShareLish-" + "📱".repeat(25)
        val sanitized = NsdServiceNameSanitizer.sanitize(longEmojiName)
        val byteLength = sanitized.toByteArray(StandardCharsets.UTF_8).size
        assertTrue("Expected <= 63 UTF-8 bytes, got $byteLength", byteLength <= 63)
        assertFalse(sanitized.contains('\uFFFD'))
    }

    @Test
    fun `builds configuration with ShareLish service type, protocol version, and no PII keys`() {
        val config = NsdServiceConfiguration.create(
            rawDeviceName = "Pixel Studio",
            anonymousDeviceId = "a1b2c3d4e5f60708",
            port = 45678
        )

        assertEquals("_sharelish._tcp.", config.serviceType)
        assertEquals("1", config.protocolVersion)
        assertEquals("Pixel Studio", config.serviceName)
        assertEquals(45678, config.port)
        assertEquals(
            setOf("v", "id", "name"),
            config.txtAttributes.keys
        )
    }
}

package com.example.core.network.nsd

import java.nio.charset.StandardCharsets

/**
 * Configuration advertised via Android NSD (mDNS / DNS-SD) when Receive Mode is active.
 * Contains zero personally identifiable information (no owner name, email, phone, or address).
 */
data class NsdServiceConfiguration(
    val serviceName: String,
    val serviceType: String = SERVICE_TYPE,
    val port: Int,
    val protocolVersion: String = PROTOCOL_VERSION,
    val anonymousDeviceId: String
) {
    val txtAttributes: Map<String, String>
        get() = mapOf(
            TXT_KEY_VERSION to protocolVersion,
            TXT_KEY_DEVICE_ID to anonymousDeviceId,
            TXT_KEY_DEVICE_NAME to serviceName
        )

    companion object {
        const val SERVICE_TYPE = "_sharelish._tcp."
        const val PROTOCOL_VERSION = "1"
        const val FALLBACK_SERVICE_NAME = "ShareLish-Device"
        const val MAX_SERVICE_NAME_BYTES = 63

        const val TXT_KEY_VERSION = "v"
        const val TXT_KEY_DEVICE_ID = "id"
        const val TXT_KEY_DEVICE_NAME = "name"

        fun create(
            rawDeviceName: String,
            anonymousDeviceId: String,
            port: Int,
            protocolVersion: String = PROTOCOL_VERSION
        ): NsdServiceConfiguration {
            val safeName = NsdServiceNameSanitizer.sanitize(rawDeviceName)
            val safeId = NsdServiceNameSanitizer.sanitizeDeviceId(anonymousDeviceId)
            return NsdServiceConfiguration(
                serviceName = safeName,
                serviceType = SERVICE_TYPE,
                port = port,
                protocolVersion = protocolVersion,
                anonymousDeviceId = safeId
            )
        }
    }
}

/**
 * Sanitizes service names for safe mDNS / DNS-SD advertisement:
 * - Removes ISO control chars and problematic DNS-SD delimiters
 * - Collapses repeated whitespace
 * - Enforces the 63-byte RFC 6763 instance label limit without splitting UTF-8 characters
 */
object NsdServiceNameSanitizer {
    private val UNSUPPORTED_DELIMITERS = Regex("[./\\\\:;,@?#!*<>\"'`~]+")
    private val WHITESPACE_RUN = Regex("\\s+")
    private val NON_ALPHANUMERIC_ID = Regex("[^a-zA-Z0-9_-]")

    fun sanitize(rawName: String): String {
        val cleaned = rawName
            .filterNot { it.isISOControl() }
            .replace(UNSUPPORTED_DELIMITERS, " ")
            .replace(WHITESPACE_RUN, " ")
            .trim()

        if (cleaned.isEmpty()) {
            return NsdServiceConfiguration.FALLBACK_SERVICE_NAME
        }

        return truncateUtf8Bytes(cleaned, NsdServiceConfiguration.MAX_SERVICE_NAME_BYTES)
            .trim()
            .ifEmpty { NsdServiceConfiguration.FALLBACK_SERVICE_NAME }
    }

    fun sanitizeDeviceId(rawId: String): String {
        val cleaned = rawId.replace(NON_ALPHANUMERIC_ID, "").take(24)
        return cleaned.ifEmpty { "anon" }
    }

    private fun truncateUtf8Bytes(input: String, maxBytes: Int): String {
        if (input.toByteArray(StandardCharsets.UTF_8).size <= maxBytes) {
            return input
        }
        val builder = StringBuilder()
        var currentBytes = 0
        var index = 0
        while (index < input.length) {
            val codePoint = input.codePointAt(index)
            val charStr = String(Character.toChars(codePoint))
            val bytesNeeded = charStr.toByteArray(StandardCharsets.UTF_8).size
            if (currentBytes + bytesNeeded > maxBytes) {
                break
            }
            builder.append(charStr)
            currentBytes += bytesNeeded
            index += Character.charCount(codePoint)
        }
        return builder.toString()
    }
}

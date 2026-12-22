package com.example.core.network.nsd

/**
 * Validates discovered DNS-SD services before exposing them to the UI or Stage 3 transport layer.
 * Enforces:
 * - Exact service type match (_sharelish._tcp.)
 * - Compatible protocol version
 * - Valid non-empty anonymous device ID (never trusts service name as unique identity)
 * - Excludes this device's own advertisement
 * - Valid resolved host address and TCP port range
 */
sealed interface ServiceValidationResult {
    data class Valid(val device: DiscoveredDevice) : ServiceValidationResult
    data class Invalid(val reason: InvalidServiceReason) : ServiceValidationResult
}

enum class InvalidServiceReason {
    UNSUPPORTED_SERVICE_TYPE,
    MISSING_PROTOCOL_VERSION,
    INCOMPATIBLE_PROTOCOL_VERSION,
    MISSING_DEVICE_ID,
    INVALID_DEVICE_ID,
    SELF_DEVICE,
    INVALID_HOST_ADDRESS,
    INVALID_PORT
}

class NsdServiceValidator(
    private val supportedProtocolVersion: String = NsdServiceConfiguration.PROTOCOL_VERSION
) {
    private val allowedDeviceIdPattern = Regex("^[a-zA-Z0-9_-]{4,32}$")

    fun isServiceTypeCompatible(rawServiceType: String): Boolean {
        val normalized = normalizeServiceType(rawServiceType)
        return normalized == NsdServiceConfiguration.SERVICE_TYPE
    }

    fun validateResolvedService(
        resolved: ResolvedNsdService,
        ownDeviceId: String?,
        nowMillis: Long = System.currentTimeMillis()
    ): ServiceValidationResult {
        if (!isServiceTypeCompatible(resolved.serviceType)) {
            return ServiceValidationResult.Invalid(InvalidServiceReason.UNSUPPORTED_SERVICE_TYPE)
        }

        val version = resolved.attributes[NsdServiceConfiguration.TXT_KEY_VERSION]?.trim()
        if (version.isNullOrEmpty()) {
            return ServiceValidationResult.Invalid(InvalidServiceReason.MISSING_PROTOCOL_VERSION)
        }
        if (version != supportedProtocolVersion) {
            return ServiceValidationResult.Invalid(InvalidServiceReason.INCOMPATIBLE_PROTOCOL_VERSION)
        }

        val rawDeviceId = resolved.attributes[NsdServiceConfiguration.TXT_KEY_DEVICE_ID]?.trim()
        if (rawDeviceId.isNullOrEmpty()) {
            return ServiceValidationResult.Invalid(InvalidServiceReason.MISSING_DEVICE_ID)
        }
        if (!allowedDeviceIdPattern.matches(rawDeviceId)) {
            return ServiceValidationResult.Invalid(InvalidServiceReason.INVALID_DEVICE_ID)
        }

        if (!ownDeviceId.isNullOrBlank() && rawDeviceId == ownDeviceId) {
            return ServiceValidationResult.Invalid(InvalidServiceReason.SELF_DEVICE)
        }

        val host = resolved.hostAddress.trim()
        if (host.isEmpty() || isUnconnectableHost(host)) {
            return ServiceValidationResult.Invalid(InvalidServiceReason.INVALID_HOST_ADDRESS)
        }

        if (resolved.port !in 1..65535) {
            return ServiceValidationResult.Invalid(InvalidServiceReason.INVALID_PORT)
        }

        val candidateName = resolved.attributes[NsdServiceConfiguration.TXT_KEY_DEVICE_NAME]
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: resolved.serviceName

        val displayName = NsdServiceNameSanitizer.sanitize(candidateName)

        return ServiceValidationResult.Valid(
            DiscoveredDevice(
                deviceId = rawDeviceId,
                displayName = displayName,
                serviceName = resolved.serviceName,
                hostAddress = host,
                port = resolved.port,
                protocolVersion = version,
                isOnline = true,
                isReadyToReceive = true,
                lastSeenMillis = nowMillis
            )
        )
    }

    companion object {
        fun normalizeServiceType(rawType: String): String {
            var trimmed = rawType.trim().lowercase()
            if (trimmed.isEmpty()) return ""
            if (!trimmed.endsWith(".")) {
                trimmed = "$trimmed."
            }
            if (trimmed.endsWith(".local.")) {
                trimmed = trimmed.removeSuffix("local.")
            }
            return trimmed
        }

        private fun isUnconnectableHost(host: String): Boolean {
            val lower = host.lowercase()
            return lower == "0.0.0.0" ||
                lower == "::" ||
                lower == "::1" ||
                lower == "0:0:0:0:0:0:0:1" ||
                lower == "0:0:0:0:0:0:0:0" ||
                lower == "localhost" ||
                lower.startsWith("127.")
        }
    }
}

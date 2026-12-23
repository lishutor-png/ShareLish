package com.example.core.diagnostics

import com.example.BuildConfig
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.ArrayDeque
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class DiagnosticCategory {
    NETWORK,
    DISCOVERY,
    TLS,
    AUTH,
    APPROVAL,
    TRANSFER,
    VERIFY,
    RESUME,
    RECOVERY,
    TRUST,
    SERVICE,
    CRASH
}

enum class DiagnosticLevel {
    INFO,
    OK,
    WARN,
    ERROR
}

data class DiagnosticEvent(
    val timestampMillis: Long,
    val category: DiagnosticCategory,
    val level: DiagnosticLevel,
    val code: String,
    val message: String
)

/**
 * Defensive sanitizer guaranteeing diagnostic logs never carry sensitive material
 * (private keys, session tokens, passwords, raw IP addresses, ports, or file contents).
 */
object ShareLishDiagnosticSanitizer {
    private const val MAX_MESSAGE_LENGTH = 220
    private const val MAX_CODE_LENGTH = 48

    private val ipv4WithOptionalPortRegex =
        Regex("""\b(?:\d{1,3}\.){3}\d{1,3}(?::\d{1,5})?\b""")
    private val ipv6Regex =
        Regex("""\[?[0-9a-fA-F]{0,4}(?::[0-9a-fA-F]{0,4}){2,7}]?(?::\d{1,5})?""")
    private val portRegex =
        Regex("""(?i)\bport\s*[:=]\s*\d+\b""")
    private val sensitiveKeyValueRegex =
        Regex("""(?i)\b(token|sessionToken|privateKey|private_key|password|secret|authProof|proof|hmac|nonce|signature|key)\s*[:=]\s*[^\s,;]+""")
    private val longHexRegex =
        Regex("""\b[0-9a-fA-F]{24,}\b""")
    private val longBase64Regex =
        Regex("""\b[A-Za-z0-9+/=_-]{36,}\b""")
    private val pemBlockRegex =
        Regex("""-----BEGIN[^-]*-----.*?-----END[^-]*-----""", setOf(RegexOption.DOT_MATCHES_ALL))
    private val controlCharsRegex = Regex("""[\r\n\t\u0000-\u001F\u007F]""")

    fun sanitizeCode(raw: String): String {
        val cleaned = raw
            .replace(Regex("[^A-Za-z0-9_.-]"), "_")
            .trim('_')
            .take(MAX_CODE_LENGTH)
        return cleaned.ifBlank { "EVENT" }
    }

    fun sanitizeMessage(raw: String): String {
        var result = raw.replace(pemBlockRegex, "[REDACTED_KEY]")
        result = result.replace(controlCharsRegex, " ")
        result = result.replace(sensitiveKeyValueRegex) { match ->
            "${match.groupValues[1]}=[REDACTED]"
        }
        result = result.replace(ipv4WithOptionalPortRegex, "[REDACTED_IP]")
        result = result.replace(ipv6Regex) { match ->
            if (match.value.count { it == ':' } >= 2) "[REDACTED_IP]" else match.value
        }
        result = result.replace(portRegex, "port=[REDACTED]")
        result = result.replace(longHexRegex, "[REDACTED_HEX]")
        result = result.replace(longBase64Regex, "[REDACTED_TOKEN]")
        result = result.replace(Regex("\\s+"), " ").trim()
        return result.take(MAX_MESSAGE_LENGTH)
    }
}

/**
 * Thread-safe, bounded in-memory diagnostic ring buffer.
 * When [enabled] is false (release builds), all recording calls are immediate no-ops.
 * Logs are strictly informational and must NEVER influence authentication or trust decisions.
 */
class ShareLishDiagnosticLog(
    private val enabled: Boolean,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private val lock = Any()
    private val events = ArrayDeque<DiagnosticEvent>(maxEntries.coerceAtLeast(16))
    private val _eventCount = MutableStateFlow(0)
    val eventCount: StateFlow<Int> = _eventCount.asStateFlow()

    val isEnabled: Boolean get() = enabled

    fun record(
        category: DiagnosticCategory,
        level: DiagnosticLevel,
        code: String,
        message: String
    ) {
        if (!enabled) return
        val event = DiagnosticEvent(
            timestampMillis = clock(),
            category = category,
            level = level,
            code = ShareLishDiagnosticSanitizer.sanitizeCode(code),
            message = ShareLishDiagnosticSanitizer.sanitizeMessage(message)
        )
        val count = synchronized(lock) {
            if (events.size >= maxEntries) {
                events.removeFirst()
            }
            events.addLast(event)
            events.size
        }
        _eventCount.value = count
    }

    fun snapshot(): List<DiagnosticEvent> {
        if (!enabled) return emptyList()
        return synchronized(lock) { events.toList() }
    }

    fun clear() {
        if (!enabled) return
        synchronized(lock) {
            events.clear()
        }
        _eventCount.value = 0
    }

    fun exportReport(
        appVersion: String,
        sdkInt: Int,
        deviceLabel: String = "Android",
        lastCrashReport: String? = null
    ): String {
        if (!enabled) return ""
        val entries = snapshot()
        val generatedAt = ISO_FORMATTER.format(Instant.ofEpochMilli(clock()))
        val safeDevice = ShareLishDiagnosticSanitizer.sanitizeMessage(deviceLabel).ifBlank { "Android" }
        val sb = StringBuilder(entries.size * 96 + 512)
        sb.appendLine("ShareLish Diagnostic Report (DEBUG ONLY)")
        sb.appendLine("generated_at_utc=$generatedAt")
        sb.appendLine("app_version=$appVersion")
        sb.appendLine("android_api=$sdkInt")
        sb.appendLine("debug_enabled=$enabled")
        sb.appendLine("device=$safeDevice")
        sb.appendLine("privacy_notice=Tanpa private key, token sesi, password, isi file, IP, atau port.")
        sb.appendLine("has_saved_crash=${!lastCrashReport.isNullOrBlank()}")
        sb.appendLine("entry_count=${entries.size}")
        if (!lastCrashReport.isNullOrBlank()) {
            sb.appendLine("--- LAST_SAVED_CRASH ---")
            sb.appendLine(lastCrashReport.trim())
            sb.appendLine("--- END_LAST_SAVED_CRASH ---")
        }
        sb.appendLine("---")
        if (entries.isEmpty()) {
            sb.appendLine("(Belum ada catatan diagnostik pada sesi ini.)")
        } else {
            for (event in entries) {
                val ts = ISO_FORMATTER.format(Instant.ofEpochMilli(event.timestampMillis))
                sb.append(ts)
                    .append(" | ")
                    .append(event.level.name)
                    .append(" | ")
                    .append(event.category.name)
                    .append(" | ")
                    .append(event.code)
                    .append(" | ")
                    .appendLine(event.message)
            }
        }
        return sb.toString()
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 300
        private val ISO_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ISO_OFFSET_DATE_TIME.withZone(ZoneOffset.UTC)
    }
}

/**
 * Application-wide diagnostic sink.
 * Strictly enabled ONLY in debug builds (`BuildConfig.DEBUG == true`).
 */
object ShareLishDiagnostics {
    private val delegate = ShareLishDiagnosticLog(enabled = BuildConfig.DEBUG)
    @Volatile
    private var crashRecorder: DebugCrashRecorder? = null
    private val _hasSavedCrash = MutableStateFlow(false)
    val hasSavedCrash: StateFlow<Boolean> = _hasSavedCrash.asStateFlow()

    val isEnabled: Boolean get() = delegate.isEnabled
    val eventCount: StateFlow<Int> get() = delegate.eventCount

    fun attachCrashRecorder(recorder: DebugCrashRecorder) {
        if (!isEnabled || !recorder.isEnabled) return
        crashRecorder = recorder
        val saved = recorder.loadSavedCrashReport()
        if (!saved.isNullOrBlank()) {
            _hasSavedCrash.value = true
            val exceptionLine = saved.lineSequence()
                .firstOrNull { it.startsWith("exception=") }
                ?.removePrefix("exception=")
                ?.substringAfterLast('.')
                .orEmpty()
            val messageLine = saved.lineSequence()
                .firstOrNull { it.startsWith("message=") }
                ?.removePrefix("message=")
                .orEmpty()
            record(
                DiagnosticCategory.CRASH,
                DiagnosticLevel.ERROR,
                "LAST_CRASH_RESTORED",
                "Crash sebelumnya terdeteksi ($exceptionLine): $messageLine"
            )
        } else {
            _hasSavedCrash.value = false
        }
    }

    fun record(
        category: DiagnosticCategory,
        level: DiagnosticLevel,
        code: String,
        message: String
    ) {
        delegate.record(category, level, code, message)
    }

    fun recordNonFatal(
        category: DiagnosticCategory,
        component: String,
        throwable: Throwable,
        code: String = "NON_FATAL"
    ) {
        if (!isEnabled) return
        val summary = DebugCrashRecorder.summarizeNonFatal(component, throwable)
        delegate.record(category, DiagnosticLevel.ERROR, code, summary)
    }

    fun loadSavedCrashReport(): String? {
        if (!isEnabled) return null
        return crashRecorder?.loadSavedCrashReport()
    }

    fun snapshot(): List<DiagnosticEvent> = delegate.snapshot()

    fun clear() {
        delegate.clear()
        crashRecorder?.clearSavedCrashReport()
        _hasSavedCrash.value = false
    }

    fun safeApiLevel(): Int = runCatching { android.os.Build.VERSION.SDK_INT }.getOrDefault(0)

    fun exportReport(
        appVersion: String = BuildConfig.VERSION_NAME,
        sdkInt: Int = safeApiLevel(),
        deviceLabel: String = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}".trim()
    ): String = delegate.exportReport(
        appVersion = appVersion,
        sdkInt = sdkInt,
        deviceLabel = deviceLabel,
        lastCrashReport = loadSavedCrashReport()
    )
}

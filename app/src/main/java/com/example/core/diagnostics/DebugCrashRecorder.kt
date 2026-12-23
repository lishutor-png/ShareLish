package com.example.core.diagnostics

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.PrintWriter
import java.io.StringWriter
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Debug-only persistent crash recorder.
 *
 * When [enabled] is false (release builds), all methods are immediate no-ops and no file is written.
 * Captures sanitized exception metadata (exception class, sanitized message, thread, component,
 * and sanitized stack frames) synchronously so evidence survives process death ("Aplikasi terus berhenti").
 * NEVER stores private keys, tokens, passwords, file contents, raw IP addresses, or ports.
 */
class DebugCrashRecorder(
    private val enabled: Boolean,
    private val crashFile: File?,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private val lock = Any()
    private val handlerInstalled = AtomicBoolean(false)

    val isEnabled: Boolean get() = enabled

    fun installUncaughtExceptionHandler(
        componentLabel: String = "UncaughtException"
    ) {
        if (!enabled || crashFile == null) return
        if (!handlerInstalled.compareAndSet(false, true)) return

        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                saveCrashReport(
                    component = componentLabel,
                    threadName = thread.name.ifBlank { "unknown" },
                    throwable = throwable
                )
            }
            // Always chain to the prior handler so Android handles the fatal crash normally.
            previousHandler?.uncaughtException(thread, throwable)
        }
    }

    fun saveCrashReport(
        component: String,
        threadName: String,
        throwable: Throwable
    ): String {
        if (!enabled) return ""
        val targetFile = crashFile ?: return ""
        val formatted = formatCrashReport(
            timestampMillis = clock(),
            component = component,
            threadName = threadName,
            throwable = throwable
        )
        synchronized(lock) {
            runCatching {
                targetFile.parentFile?.mkdirs()
                FileOutputStream(targetFile, false).use { fos ->
                    fos.write(formatted.toByteArray(Charsets.UTF_8))
                    fos.flush()
                    runCatching { fos.fd.sync() }
                }
            }
        }
        return formatted
    }

    fun loadSavedCrashReport(): String? {
        if (!enabled) return null
        val targetFile = crashFile ?: return null
        return synchronized(lock) {
            runCatching {
                if (!targetFile.isFile || targetFile.length() == 0L) return@runCatching null
                val bytes = targetFile.readBytes()
                val text = if (bytes.size > MAX_FILE_BYTES) {
                    String(bytes, 0, MAX_FILE_BYTES, Charsets.UTF_8)
                } else {
                    String(bytes, Charsets.UTF_8)
                }
                text.takeIf { it.isNotBlank() }
            }.getOrNull()
        }
    }

    fun clearSavedCrashReport() {
        if (!enabled) return
        val targetFile = crashFile ?: return
        synchronized(lock) {
            runCatching {
                if (targetFile.exists()) targetFile.delete()
            }
        }
    }

    companion object {
        const val CRASH_FILE_NAME = "sharelish_debug_last_crash.txt"
        private const val MAX_STACK_LINES = 28
        private const val MAX_FILE_BYTES = 8 * 1024
        private const val MAX_STACK_LINE_CHARS = 220

        private val ISO_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ISO_OFFSET_DATE_TIME.withZone(ZoneOffset.UTC)

        fun createForContext(context: Context, enabled: Boolean): DebugCrashRecorder {
            val file = if (enabled) {
                File(context.filesDir, CRASH_FILE_NAME)
            } else {
                null
            }
            return DebugCrashRecorder(enabled = enabled, crashFile = file)
        }

        fun formatCrashReport(
            timestampMillis: Long,
            component: String,
            threadName: String,
            throwable: Throwable
        ): String {
            val safeTime = ISO_FORMATTER.format(Instant.ofEpochMilli(timestampMillis))
            val safeComponent = ShareLishDiagnosticSanitizer.sanitizeCode(component)
            val safeThread = ShareLishDiagnosticSanitizer.sanitizeMessage(threadName).ifBlank { "unknown" }
            val exceptionClass = throwable.javaClass.name
            val safeMessage = ShareLishDiagnosticSanitizer.sanitizeMessage(
                throwable.message.orEmpty()
            ).ifBlank { "(tanpa pesan)" }
            val sanitizedTrace = sanitizeStackTrace(throwable)

            val sb = StringBuilder(1024)
            sb.appendLine("timestamp_utc=$safeTime")
            sb.appendLine("component=$safeComponent")
            sb.appendLine("thread=$safeThread")
            sb.appendLine("exception=$exceptionClass")
            sb.appendLine("message=$safeMessage")
            sb.appendLine("stack_trace:")
            for (line in sanitizedTrace) {
                sb.appendLine("  $line")
            }
            return sb.toString().take(MAX_FILE_BYTES)
        }

        fun sanitizeStackTrace(throwable: Throwable): List<String> {
            val sw = StringWriter()
            PrintWriter(sw).use { pw ->
                throwable.printStackTrace(pw)
            }
            val rawLines = sw.toString().lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .take(MAX_STACK_LINES)
                .toList()
            return rawLines.map { line ->
                ShareLishDiagnosticSanitizer.sanitizeMessage(line).take(MAX_STACK_LINE_CHARS)
            }
        }

        fun summarizeNonFatal(component: String, throwable: Throwable): String {
            val safeComponent = ShareLishDiagnosticSanitizer.sanitizeCode(component)
            val safeClass = throwable.javaClass.simpleName.ifBlank { "Exception" }
            val safeMsg = ShareLishDiagnosticSanitizer.sanitizeMessage(throwable.message.orEmpty())
            val causeClass = throwable.cause?.javaClass?.simpleName?.takeIf { it.isNotBlank() && it != safeClass }
            val suffix = buildString {
                if (causeClass != null) append(" cause=").append(causeClass)
                if (safeMsg.isNotBlank()) append(": ").append(safeMsg)
            }
            return "$safeComponent [$safeClass]$suffix"
        }
    }
}

package com.nextgenfix.netmergepro.vpn.engine

import android.util.Log
import com.nextgenfix.netmergepro.model.LogLevel
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Structured diagnostic logger using tag `NetMergeVPN`.
 * Strictly logs protocol metadata, counters, and failure causes — NEVER payloads,
 * passwords, domain names, or personal user data.
 *
 * Maintains a bounded in-memory ring buffer so users can export diagnostic logs
 * via the zero-permission Storage Access Framework when troubleshooting.
 * Safely no-ops Android Log calls if invoked in pure JVM unit tests.
 */
object VpnLog {
    const val TAG = "NetMergeVPN"
    private const val MAX_BUFFER_ENTRIES = 250

    private val bufferLock = Any()
    private val ringBuffer = ArrayDeque<String>(MAX_BUFFER_ENTRIES)
    private val tsFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

    @Volatile
    var logLevel: LogLevel = LogLevel.STANDARD

    @Volatile
    var testSink: ((level: String, message: String) -> Unit)? = null

    fun i(message: String) {
        if (logLevel.priority < LogLevel.STANDARD.priority) {
            testSink?.invoke("I", message)
            return
        }
        record("I", message)
        try {
            Log.i(TAG, message)
        } catch (_: RuntimeException) {
            // Pure JVM unit test environment without Android Log shadow.
        }
    }

    fun w(message: String, throwable: Throwable? = null) {
        val full = formatWithThrowable(message, throwable)
        record("W", full)
        try {
            Log.w(TAG, full)
        } catch (_: RuntimeException) {
            // Pure JVM unit test environment.
        }
    }

    fun e(message: String, throwable: Throwable? = null) {
        val full = formatWithThrowable(message, throwable)
        record("E", full)
        try {
            Log.e(TAG, full)
        } catch (_: RuntimeException) {
            // Pure JVM unit test environment.
        }
    }

    fun d(message: String) {
        if (logLevel.priority < LogLevel.VERBOSE.priority) {
            testSink?.invoke("D", message)
            return
        }
        record("D", message)
        try {
            Log.d(TAG, message)
        } catch (_: RuntimeException) {
            // Pure JVM unit test environment.
        }
    }

    fun recentEntries(): List<String> = synchronized(bufferLock) {
        ringBuffer.toList()
    }

    fun clearBuffer() {
        synchronized(bufferLock) {
            ringBuffer.clear()
        }
    }

    fun exportDiagnosticText(
        appVersion: String = "1.0.0",
        buildStage: String = "Phase 9 · Final Integration",
        zoneId: ZoneId = ZoneId.systemDefault()
    ): String {
        val entries = recentEntries()
        val sb = StringBuilder()
        sb.append("NetMergePro Diagnostic Log\n")
        sb.append("Version: ").append(appVersion).append(" (").append(buildStage).append(")\n")
        sb.append("Log Level: ").append(logLevel.name).append('\n')
        sb.append("Timezone: ").append(zoneId.id).append('\n')
        sb.append("Entries: ").append(entries.size).append('\n')
        sb.append("Notice: Protocol metadata only — no packet payloads, URLs, or passwords.\n")
        sb.append("------------------------------------------------------------\n")
        if (entries.isEmpty()) {
            sb.append("(No diagnostic events recorded yet in this session.)\n")
        } else {
            entries.forEach { sb.append(it).append('\n') }
        }
        return sb.toString()
    }

    private fun record(level: String, message: String) {
        testSink?.invoke(level, message)
        val ts = try {
            Instant.now().atZone(ZoneId.systemDefault()).format(tsFormatter)
        } catch (_: RuntimeException) {
            System.currentTimeMillis().toString()
        }
        val line = "$ts [$level/$TAG] $message"
        synchronized(bufferLock) {
            if (ringBuffer.size >= MAX_BUFFER_ENTRIES) {
                ringBuffer.removeFirst()
            }
            ringBuffer.addLast(line)
        }
    }

    private fun formatWithThrowable(message: String, throwable: Throwable?): String =
        if (throwable != null) {
            "$message | ${throwable.javaClass.simpleName}: ${throwable.message ?: "no message"}"
        } else {
            message
        }

    /**
     * Thread-safe, bounded rate limiter for repeated diagnostic keys (e.g. protect failures
     * or repeated packet tuples). Logs the first [initialBurst] occurrences, then every [everyN]th.
     * Returns the cumulative count when it should be logged, or 0L if suppressed.
     */
    class RateLimiter(
        private val initialBurst: Long = 10L,
        private val everyN: Long = 50L,
        private val maxKeys: Int = 128
    ) {
        private val lock = Any()
        private val counts = LinkedHashMap<String, Long>(32, 0.75f, true)

        fun recordAndShouldLog(key: String): Long {
            val count = synchronized(lock) {
                val next = (counts[key] ?: 0L) + 1L
                counts[key] = next
                if (counts.size > maxKeys) {
                    val iterator = counts.entries.iterator()
                    if (iterator.hasNext()) {
                        iterator.next()
                        iterator.remove()
                    }
                }
                next
            }
            return if (count <= initialBurst || count % everyN == 0L) count else 0L
        }

        fun clear() {
            synchronized(lock) {
                counts.clear()
            }
        }
    }
}

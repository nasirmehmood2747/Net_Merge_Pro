package com.nextgenfix.netmergepro.model

import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * Sub-tabs displayed inside the Phase 8 Statistics & Analytics screen.
 */
enum class AnalyticsTab {
    LIVE,
    NETWORKS,
    HISTORY,
    APPS,
    RELIABILITY,
    ALERTS
}

/**
 * Historical time-range selection presets.
 */
enum class AnalyticsRange(val days: Int?) {
    HOUR_24(1),
    DAYS_7(7),
    DAYS_30(30),
    MONTH(null),
    CUSTOM(null)
}

/**
 * Aggregation granularity for historical consumption and speed charts.
 */
enum class AnalyticsGranularity {
    HOURLY,
    DAILY,
    WEEKLY,
    MONTHLY
}

/**
 * Bounded per-hour, per-network rollup of genuinely measured VPN-forwarded traffic.
 * [epochHourStartMs] is always aligned to a UTC hour boundary (UTC epoch ms).
 * Local-timezone grouping is performed strictly at query/display/export time.
 */
data class HourlyUsageBucket(
    val epochHourStartMs: Long,
    val networkType: NetworkType,
    val bytesSent: Long = 0L,
    val bytesReceived: Long = 0L,
    val connectedDurationMs: Long = 0L,
    val successfulConnections: Long = 0L,
    val failedConnections: Long = 0L,
    val dnsTimeouts: Long = 0L,
    val failoverEvents: Long = 0L,
    val speedSampleCount: Long = 0L,
    val maxDownloadBps: Long = 0L,
    val maxUploadBps: Long = 0L,
    val sumDownloadBps: Long = 0L,
    val sumUploadBps: Long = 0L
) {
    val totalBytes: Long get() = bytesSent + bytesReceived
    val avgDownloadBps: Long get() = if (speedSampleCount > 0L) sumDownloadBps / speedSampleCount else 0L
    val avgUploadBps: Long get() = if (speedSampleCount > 0L) sumUploadBps / speedSampleCount else 0L
}

/**
 * Summary record for a single completed or active VPN session.
 */
data class SessionAnalyticsRecord(
    val sessionId: String,
    val startedAtEpochMs: Long,
    val endedAtEpochMs: Long? = null,
    val durationMs: Long = 0L,
    val bytesSent: Long = 0L,
    val bytesReceived: Long = 0L,
    val wifiBytes: Long = 0L,
    val mobileBytes: Long = 0L,
    val ethernetBytes: Long = 0L,
    val successfulConnections: Long = 0L,
    val failedConnections: Long = 0L,
    val dnsTimeouts: Long = 0L,
    val failoverCount: Long = 0L,
    val interruptions: Long = 0L,
    val endReason: String = "Active"
) {
    val totalBytes: Long get() = bytesSent + bytesReceived
}

/**
 * Measured reliability counters per physical network type.
 * [uptimePercent] returns null when [measuredDurationMs] == 0 (never fakes 100%).
 */
data class ReliabilityNetworkStats(
    val networkType: NetworkType,
    val measuredDurationMs: Long = 0L,
    val availableDurationMs: Long = 0L,
    val lossEvents: Long = 0L,
    val recoveryEvents: Long = 0L,
    val connectFailures: Long = 0L,
    val dnsTimeouts: Long = 0L,
    val failoverEvents: Long = 0L
) {
    val uptimePercent: Float?
        get() = if (measuredDurationMs > 0L) {
            ((availableDurationMs.coerceIn(0L, measuredDurationMs).toDouble() / measuredDurationMs.toDouble()) * 100.0).toFloat()
        } else {
            null
        }
}

/**
 * User-configurable daily & monthly VPN-forwarded data usage limits and alert settings.
 * [autoDisconnectOnLimit] defaults strictly to false so connectivity is never interrupted
 * unless the user explicitly opts in.
 */
data class UsageAlertConfig(
    val dailyLimitBytes: Long? = null,
    val monthlyLimitBytes: Long? = null,
    val warningThresholdPercents: List<Int> = DEFAULT_THRESHOLDS,
    val notificationsEnabled: Boolean = true,
    val autoDisconnectOnLimit: Boolean = false
) {
    fun normalized(): UsageAlertConfig = copy(
        dailyLimitBytes = dailyLimitBytes?.takeIf { it > 0L },
        monthlyLimitBytes = monthlyLimitBytes?.takeIf { it > 0L },
        warningThresholdPercents = warningThresholdPercents
            .map { it.coerceIn(10, 100) }
            .distinct()
            .sorted()
            .ifEmpty { DEFAULT_THRESHOLDS }
    )

    companion object {
        val DEFAULT_THRESHOLDS = listOf(75, 90, 100)
        const val BYTES_PER_MB = 1_000_000L
        const val BYTES_PER_GB = 1_000_000_000L
    }
}

/**
 * Persistent record of a fired data-usage alert event.
 */
data class UsageAlertEvent(
    val id: String,
    val timestampEpochMs: Long,
    val scopeLabel: String,
    val thresholdPercent: Int,
    val usedBytes: Long,
    val limitBytes: Long,
    val actionTaken: String
)

/**
 * Bounded persistent snapshot of Phase 8 analytics data.
 */
data class UsageAnalyticsSnapshot(
    val hourlyBuckets: List<HourlyUsageBucket> = emptyList(),
    val sessions: List<SessionAnalyticsRecord> = emptyList(),
    val reliabilityByType: List<ReliabilityNetworkStats> = emptyList(),
    val alertHistory: List<UsageAlertEvent> = emptyList(),
    val firedAlertKeys: Set<String> = emptySet(),
    val sessionInterruptions: Long = 0L
) {
    fun bounded(): UsageAnalyticsSnapshot = copy(
        hourlyBuckets = hourlyBuckets
            .sortedBy { it.epochHourStartMs }
            .takeLast(MAX_HOURLY_BUCKETS),
        sessions = sessions
            .sortedByDescending { it.startedAtEpochMs }
            .take(MAX_SESSIONS),
        alertHistory = alertHistory
            .sortedByDescending { it.timestampEpochMs }
            .take(MAX_ALERT_EVENTS),
        firedAlertKeys = firedAlertKeys
            .toList()
            .takeLast(MAX_FIRED_KEYS)
            .toSet()
    )

    companion object {
        const val MAX_HOURLY_BUCKETS = 720 // 30 days * 24 hours
        const val MAX_SESSIONS = 100
        const val MAX_ALERT_EVENTS = 100
        const val MAX_FIRED_KEYS = 200
        const val HOUR_MS = 3_600_000L

        fun floorToUtcHour(epochMs: Long): Long {
            val safe = epochMs.coerceAtLeast(0L)
            return safe - (safe % HOUR_MS)
        }
    }
}

/**
 * Pure-JVM tab/newline codec for [UsageAlertConfig] stored in Jetpack DataStore Preferences.
 */
object UsageAlertConfigCodec {
    private val UTF8 = StandardCharsets.UTF_8

    fun encode(config: UsageAlertConfig): String {
        val norm = config.normalized()
        val daily = norm.dailyLimitBytes?.toString().orEmpty()
        val monthly = norm.monthlyLimitBytes?.toString().orEmpty()
        val thresholds = norm.warningThresholdPercents.joinToString(",")
        return listOf(
            "V1",
            daily,
            monthly,
            thresholds,
            norm.notificationsEnabled.toString(),
            norm.autoDisconnectOnLimit.toString()
        ).joinToString("\t")
    }

    fun decode(raw: String?): UsageAlertConfig {
        if (raw.isNullOrBlank()) return UsageAlertConfig()
        val parts = raw.split('\t')
        if (parts.size < 6 || parts[0] != "V1") return UsageAlertConfig()
        val daily = parts[1].toLongOrNull()?.takeIf { it > 0L }
        val monthly = parts[2].toLongOrNull()?.takeIf { it > 0L }
        val thresholds = parts[3]
            .split(',')
            .mapNotNull { it.trim().toIntOrNull() }
            .ifEmpty { UsageAlertConfig.DEFAULT_THRESHOLDS }
        val notify = parts[4].toBooleanStrictOrNull() ?: true
        val autoDisconnect = parts[5].toBooleanStrictOrNull() ?: false
        return UsageAlertConfig(
            dailyLimitBytes = daily,
            monthlyLimitBytes = monthly,
            warningThresholdPercents = thresholds,
            notificationsEnabled = notify,
            autoDisconnectOnLimit = autoDisconnect
        ).normalized()
    }
}

/**
 * Pure-JVM tab/newline codec for [UsageAnalyticsSnapshot] stored in Jetpack DataStore Preferences.
 * Resilient to malformed lines and enforces strict size caps.
 */
object AnalyticsCodec {
    private val UTF8 = StandardCharsets.UTF_8

    fun encode(snapshot: UsageAnalyticsSnapshot): String {
        val b = snapshot.bounded()
        val lines = ArrayList<String>(b.hourlyBuckets.size + b.sessions.size + b.reliabilityByType.size + b.alertHistory.size + 2)
        lines.add("M\t${b.sessionInterruptions.coerceAtLeast(0L)}")
        b.hourlyBuckets.forEach { h ->
            lines.add(
                listOf(
                    "H",
                    h.epochHourStartMs,
                    h.networkType.storageKey,
                    h.bytesSent,
                    h.bytesReceived,
                    h.connectedDurationMs,
                    h.successfulConnections,
                    h.failedConnections,
                    h.dnsTimeouts,
                    h.failoverEvents,
                    h.speedSampleCount,
                    h.maxDownloadBps,
                    h.maxUploadBps,
                    h.sumDownloadBps,
                    h.sumUploadBps
                ).joinToString("\t")
            )
        }
        b.sessions.forEach { s ->
            lines.add(
                listOf(
                    "S",
                    enc(s.sessionId),
                    s.startedAtEpochMs,
                    s.endedAtEpochMs?.toString().orEmpty(),
                    s.durationMs,
                    s.bytesSent,
                    s.bytesReceived,
                    s.wifiBytes,
                    s.mobileBytes,
                    s.ethernetBytes,
                    s.successfulConnections,
                    s.failedConnections,
                    s.dnsTimeouts,
                    s.failoverCount,
                    s.interruptions,
                    enc(s.endReason)
                ).joinToString("\t")
            )
        }
        b.reliabilityByType.forEach { r ->
            lines.add(
                listOf(
                    "R",
                    r.networkType.storageKey,
                    r.measuredDurationMs,
                    r.availableDurationMs,
                    r.lossEvents,
                    r.recoveryEvents,
                    r.connectFailures,
                    r.dnsTimeouts,
                    r.failoverEvents
                ).joinToString("\t")
            )
        }
        b.alertHistory.forEach { a ->
            lines.add(
                listOf(
                    "A",
                    enc(a.id),
                    a.timestampEpochMs,
                    enc(a.scopeLabel),
                    a.thresholdPercent,
                    a.usedBytes,
                    a.limitBytes,
                    enc(a.actionTaken)
                ).joinToString("\t")
            )
        }
        if (b.firedAlertKeys.isNotEmpty()) {
            lines.add("K\t" + b.firedAlertKeys.joinToString("\t") { enc(it) })
        }
        return lines.joinToString("\n")
    }

    fun decode(raw: String?): UsageAnalyticsSnapshot {
        if (raw.isNullOrBlank()) return UsageAnalyticsSnapshot()
        val buckets = mutableListOf<HourlyUsageBucket>()
        val sessions = mutableListOf<SessionAnalyticsRecord>()
        val reliability = mutableListOf<ReliabilityNetworkStats>()
        val alerts = mutableListOf<UsageAlertEvent>()
        val firedKeys = linkedSetOf<String>()
        var interruptions = 0L

        raw.lineSequence().forEach { line ->
            if (line.isBlank()) return@forEach
            val p = line.split('\t')
            when (p[0]) {
                "M" -> if (p.size >= 2) {
                    interruptions = p[1].toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                }
                "H" -> if (p.size >= 15) {
                    val hour = p[1].toLongOrNull() ?: return@forEach
                    val type = parseNetworkType(p[2]) ?: return@forEach
                    buckets.add(
                        HourlyUsageBucket(
                            epochHourStartMs = UsageAnalyticsSnapshot.floorToUtcHour(hour),
                            networkType = type,
                            bytesSent = p[3].toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
                            bytesReceived = p[4].toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
                            connectedDurationMs = p[5].toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
                            successfulConnections = p[6].toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
                            failedConnections = p[7].toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
                            dnsTimeouts = p[8].toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
                            failoverEvents = p[9].toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
                            speedSampleCount = p[10].toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
                            maxDownloadBps = p[11].toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
                            maxUploadBps = p[12].toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
                            sumDownloadBps = p[13].toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
                            sumUploadBps = p[14].toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                        )
                    )
                }
                "S" -> if (p.size >= 16) {
                    val id = dec(p[1])
                    val started = p[2].toLongOrNull() ?: return@forEach
                    sessions.add(
                        SessionAnalyticsRecord(
                            sessionId = id,
                            startedAtEpochMs = started,
                            endedAtEpochMs = p[3].toLongOrNull(),
                            durationMs = p[4].toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
                            bytesSent = p[5].toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
                            bytesReceived = p[6].toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
                            wifiBytes = p[7].toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
                            mobileBytes = p[8].toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
                            ethernetBytes = p[9].toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
                            successfulConnections = p[10].toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
                            failedConnections = p[11].toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
                            dnsTimeouts = p[12].toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
                            failoverCount = p[13].toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
                            interruptions = p[14].toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
                            endReason = dec(p[15]).ifBlank { "Ended" }
                        )
                    )
                }
                "R" -> if (p.size >= 9) {
                    val type = parseNetworkType(p[1]) ?: return@forEach
                    reliability.add(
                        ReliabilityNetworkStats(
                            networkType = type,
                            measuredDurationMs = p[2].toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
                            availableDurationMs = p[3].toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
                            lossEvents = p[4].toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
                            recoveryEvents = p[5].toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
                            connectFailures = p[6].toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
                            dnsTimeouts = p[7].toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
                            failoverEvents = p[8].toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                        )
                    )
                }
                "A" -> if (p.size >= 8) {
                    val ts = p[2].toLongOrNull() ?: return@forEach
                    val thresh = p[4].toIntOrNull() ?: return@forEach
                    alerts.add(
                        UsageAlertEvent(
                            id = dec(p[1]),
                            timestampEpochMs = ts,
                            scopeLabel = dec(p[3]),
                            thresholdPercent = thresh,
                            usedBytes = p[5].toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
                            limitBytes = p[6].toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
                            actionTaken = dec(p[7])
                        )
                    )
                }
                "K" -> {
                    for (i in 1 until p.size) {
                        val key = dec(p[i])
                        if (key.isNotBlank()) firedKeys.add(key)
                    }
                }
            }
        }

        return UsageAnalyticsSnapshot(
            hourlyBuckets = buckets,
            sessions = sessions,
            reliabilityByType = reliability,
            alertHistory = alerts,
            firedAlertKeys = firedKeys,
            sessionInterruptions = interruptions
        ).bounded()
    }

    private fun parseNetworkType(key: String): NetworkType? =
        NetworkType.entries.firstOrNull { it.storageKey == key }

    private fun enc(value: String): String = URLEncoder.encode(value, UTF8.name())

    private fun dec(value: String): String = try {
        URLDecoder.decode(value, UTF8.name())
    } catch (_: IllegalArgumentException) {
        value
    }
}

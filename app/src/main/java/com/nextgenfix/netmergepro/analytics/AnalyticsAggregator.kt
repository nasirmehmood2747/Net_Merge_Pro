package com.nextgenfix.netmergepro.analytics

import com.nextgenfix.netmergepro.model.AnalyticsGranularity
import com.nextgenfix.netmergepro.model.AnalyticsRange
import com.nextgenfix.netmergepro.model.HourlyUsageBucket
import com.nextgenfix.netmergepro.model.NetworkType
import com.nextgenfix.netmergepro.model.ReliabilityNetworkStats
import com.nextgenfix.netmergepro.model.UsageAnalyticsSnapshot
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.WeekFields
import java.util.Locale

/**
 * Aggregated consumption/speed bar item ready for charts and summary tables.
 */
data class AggregatedUsagePoint(
    val key: String,
    val label: String,
    val periodStartEpochMs: Long,
    val bytesSent: Long,
    val bytesReceived: Long,
    val wifiBytes: Long,
    val mobileBytes: Long,
    val ethernetBytes: Long,
    val avgDownloadBps: Long,
    val avgUploadBps: Long,
    val maxDownloadBps: Long,
    val maxUploadBps: Long,
    val successfulConnections: Long,
    val failedConnections: Long,
    val connectedDurationMs: Long
) {
    val totalBytes: Long get() = bytesSent + bytesReceived
}

/**
 * Combined per-network historical total and share over a selected range.
 */
data class HistoricalNetworkShare(
    val networkType: NetworkType,
    val bytesSent: Long,
    val bytesReceived: Long,
    val connectedDurationMs: Long,
    val successfulConnections: Long,
    val failedConnections: Long,
    val sharePercent: Float?
) {
    val totalBytes: Long get() = bytesSent + bytesReceived
}

/**
 * Pure, timezone-aware analytics aggregation engine operating exclusively on real stored buckets.
 */
object AnalyticsAggregator {

    private val hourFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.US)
    private val dayFormatter = DateTimeFormatter.ofPattern("MMM d", Locale.US)
    private val monthFormatter = DateTimeFormatter.ofPattern("MMM yy", Locale.US)

    fun filterBuckets(
        buckets: List<HourlyUsageBucket>,
        range: AnalyticsRange,
        nowEpochMs: Long,
        zoneId: ZoneId = ZoneId.systemDefault(),
        customStartDate: LocalDate? = null,
        customEndDate: LocalDate? = null
    ): List<HourlyUsageBucket> {
        if (buckets.isEmpty()) return emptyList()
        val nowInstant = Instant.ofEpochMilli(nowEpochMs)
        val today = nowInstant.atZone(zoneId).toLocalDate()

        val (startMs, endMs) = when (range) {
            AnalyticsRange.HOUR_24 -> {
                val end = UsageAnalyticsSnapshot.floorToUtcHour(nowEpochMs) + UsageAnalyticsSnapshot.HOUR_MS
                val start = end - (24L * UsageAnalyticsSnapshot.HOUR_MS)
                start to end
            }
            AnalyticsRange.DAYS_7 -> {
                val start = today.minusDays(6).atStartOfDay(zoneId).toInstant().toEpochMilli()
                val end = today.plusDays(1).atStartOfDay(zoneId).toInstant().toEpochMilli()
                start to end
            }
            AnalyticsRange.DAYS_30 -> {
                val start = today.minusDays(29).atStartOfDay(zoneId).toInstant().toEpochMilli()
                val end = today.plusDays(1).atStartOfDay(zoneId).toInstant().toEpochMilli()
                start to end
            }
            AnalyticsRange.MONTH -> {
                val ym = YearMonth.from(today)
                val start = ym.atDay(1).atStartOfDay(zoneId).toInstant().toEpochMilli()
                val end = ym.plusMonths(1).atDay(1).atStartOfDay(zoneId).toInstant().toEpochMilli()
                start to end
            }
            AnalyticsRange.CUSTOM -> {
                val sDate = customStartDate ?: today.minusDays(6)
                val eDate = customEndDate ?: today
                val orderedStart = if (sDate <= eDate) sDate else eDate
                val orderedEnd = if (sDate <= eDate) eDate else sDate
                val start = orderedStart.atStartOfDay(zoneId).toInstant().toEpochMilli()
                val end = orderedEnd.plusDays(1).atStartOfDay(zoneId).toInstant().toEpochMilli()
                start to end
            }
        }

        return buckets.filter { it.epochHourStartMs >= startMs && it.epochHourStartMs < endMs }
    }

    fun aggregate(
        buckets: List<HourlyUsageBucket>,
        granularity: AnalyticsGranularity,
        zoneId: ZoneId = ZoneId.systemDefault()
    ): List<AggregatedUsagePoint> {
        if (buckets.isEmpty()) return emptyList()

        data class MutableGroup(
            val key: String,
            val label: String,
            val startEpochMs: Long,
            var sent: Long = 0L,
            var recv: Long = 0L,
            var wifi: Long = 0L,
            var mobile: Long = 0L,
            var ethernet: Long = 0L,
            var speedSamples: Long = 0L,
            var sumDlBps: Long = 0L,
            var sumUlBps: Long = 0L,
            var maxDlBps: Long = 0L,
            var maxUlBps: Long = 0L,
            var ok: Long = 0L,
            var fail: Long = 0L,
            var connMs: Long = 0L
        )

        val weekFields = WeekFields.ISO
        val grouped = linkedMapOf<String, MutableGroup>()

        buckets.sortedBy { it.epochHourStartMs }.forEach { b ->
            val zdt = Instant.ofEpochMilli(b.epochHourStartMs).atZone(zoneId)
            val (key, label, startMs) = when (granularity) {
                AnalyticsGranularity.HOURLY -> {
                    val start = zdt.toInstant().toEpochMilli()
                    Triple(
                        "H_${b.epochHourStartMs}",
                        zdt.format(hourFormatter),
                        start
                    )
                }
                AnalyticsGranularity.DAILY -> {
                    val date = zdt.toLocalDate()
                    Triple(
                        "D_$date",
                        date.format(dayFormatter),
                        date.atStartOfDay(zoneId).toInstant().toEpochMilli()
                    )
                }
                AnalyticsGranularity.WEEKLY -> {
                    val weekYear = zdt.get(weekFields.weekBasedYear())
                    val weekNum = zdt.get(weekFields.weekOfWeekBasedYear())
                    val monday = zdt.toLocalDate().with(weekFields.dayOfWeek(), 1L)
                    Triple(
                        "W_${weekYear}_$weekNum",
                        "W$weekNum",
                        monday.atStartOfDay(zoneId).toInstant().toEpochMilli()
                    )
                }
                AnalyticsGranularity.MONTHLY -> {
                    val ym = YearMonth.from(zdt.toLocalDate())
                    Triple(
                        "M_$ym",
                        ym.atDay(1).format(monthFormatter),
                        ym.atDay(1).atStartOfDay(zoneId).toInstant().toEpochMilli()
                    )
                }
            }

            val g = grouped.getOrPut(key) { MutableGroup(key = key, label = label, startEpochMs = startMs) }
            g.sent += b.bytesSent
            g.recv += b.bytesReceived
            val total = b.totalBytes
            when (b.networkType) {
                NetworkType.WIFI -> g.wifi += total
                NetworkType.MOBILE -> g.mobile += total
                NetworkType.ETHERNET -> g.ethernet += total
            }
            g.speedSamples += b.speedSampleCount
            g.sumDlBps += b.sumDownloadBps
            g.sumUlBps += b.sumUploadBps
            if (b.maxDownloadBps > g.maxDlBps) g.maxDlBps = b.maxDownloadBps
            if (b.maxUploadBps > g.maxUlBps) g.maxUlBps = b.maxUploadBps
            g.ok += b.successfulConnections
            g.fail += b.failedConnections
            g.connMs += b.connectedDurationMs
        }

        return grouped.values
            .sortedBy { it.startEpochMs }
            .map { g ->
                AggregatedUsagePoint(
                    key = g.key,
                    label = g.label,
                    periodStartEpochMs = g.startEpochMs,
                    bytesSent = g.sent,
                    bytesReceived = g.recv,
                    wifiBytes = g.wifi,
                    mobileBytes = g.mobile,
                    ethernetBytes = g.ethernet,
                    avgDownloadBps = if (g.speedSamples > 0L) g.sumDlBps / g.speedSamples else 0L,
                    avgUploadBps = if (g.speedSamples > 0L) g.sumUlBps / g.speedSamples else 0L,
                    maxDownloadBps = g.maxDlBps,
                    maxUploadBps = g.maxUlBps,
                    successfulConnections = g.ok,
                    failedConnections = g.fail,
                    connectedDurationMs = g.connMs
                )
            }
    }

    fun networkShares(buckets: List<HourlyUsageBucket>): List<HistoricalNetworkShare> {
        val byType = NetworkType.entries.associateWith { type ->
            buckets.filter { it.networkType == type }
        }
        val grandTotal = buckets.sumOf { it.totalBytes }
        return NetworkType.entries.map { type ->
            val list = byType[type].orEmpty()
            val sent = list.sumOf { it.bytesSent }
            val recv = list.sumOf { it.bytesReceived }
            val total = sent + recv
            HistoricalNetworkShare(
                networkType = type,
                bytesSent = sent,
                bytesReceived = recv,
                connectedDurationMs = list.sumOf { it.connectedDurationMs },
                successfulConnections = list.sumOf { it.successfulConnections },
                failedConnections = list.sumOf { it.failedConnections },
                sharePercent = if (grandTotal > 0L) (total.toFloat() / grandTotal.toFloat()) * 100f else null
            )
        }
    }

    fun todayUsageBytes(
        buckets: List<HourlyUsageBucket>,
        nowEpochMs: Long,
        zoneId: ZoneId = ZoneId.systemDefault()
    ): Long {
        val today = Instant.ofEpochMilli(nowEpochMs).atZone(zoneId).toLocalDate()
        val start = today.atStartOfDay(zoneId).toInstant().toEpochMilli()
        val end = today.plusDays(1).atStartOfDay(zoneId).toInstant().toEpochMilli()
        return buckets
            .filter { it.epochHourStartMs >= start && it.epochHourStartMs < end }
            .sumOf { it.totalBytes }
    }

    fun currentMonthUsageBytes(
        buckets: List<HourlyUsageBucket>,
        nowEpochMs: Long,
        zoneId: ZoneId = ZoneId.systemDefault()
    ): Long {
        val today = Instant.ofEpochMilli(nowEpochMs).atZone(zoneId).toLocalDate()
        val ym = YearMonth.from(today)
        val start = ym.atDay(1).atStartOfDay(zoneId).toInstant().toEpochMilli()
        val end = ym.plusMonths(1).atDay(1).atStartOfDay(zoneId).toInstant().toEpochMilli()
        return buckets
            .filter { it.epochHourStartMs >= start && it.epochHourStartMs < end }
            .sumOf { it.totalBytes }
    }

    fun ensureAllReliabilityTypes(
        recorded: List<ReliabilityNetworkStats>
    ): List<ReliabilityNetworkStats> {
        val map = recorded.associateBy { it.networkType }
        return NetworkType.entries.map { type ->
            map[type] ?: ReliabilityNetworkStats(networkType = type)
        }
    }
}

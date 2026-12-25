package com.nextgenfix.netmergepro.analytics

import com.nextgenfix.netmergepro.model.HourlyUsageBucket
import com.nextgenfix.netmergepro.model.SessionAnalyticsRecord
import com.nextgenfix.netmergepro.model.UsageAnalyticsSnapshot
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Pure-JVM RFC 4180 CSV exporter for genuinely measured NetMergePro VPN-forwarded statistics.
 * Timestamps are rendered in the user's configured/local timezone.
 */
object CsvAnalyticsExporter {

    private val localDateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss z", Locale.US)

    const val HOURLY_HEADER =
        "DateTime,RecordType,NetworkType,UploadBytes,DownloadBytes,SessionDurationSec,SuccessfulConnections,FailedConnections,DnsTimeouts,FailoverEvents"

    fun exportSnapshotCsv(
        snapshot: UsageAnalyticsSnapshot,
        zoneId: ZoneId = ZoneId.systemDefault(),
        filteredBuckets: List<HourlyUsageBucket>? = null
    ): String {
        val buckets = (filteredBuckets ?: snapshot.hourlyBuckets)
            .sortedWith(compareBy<HourlyUsageBucket> { it.epochHourStartMs }.thenBy { it.networkType.ordinal })
        val sessions = snapshot.sessions.sortedByDescending { it.startedAtEpochMs }

        val sb = StringBuilder()
        sb.append(HOURLY_HEADER).append('\n')

        buckets.forEach { b ->
            val dateStr = formatTimestamp(b.epochHourStartMs, zoneId)
            val durationSec = b.connectedDurationMs / 1_000L
            sb.append(
                row(
                    dateStr,
                    "HourlyBucket",
                    b.networkType.name,
                    b.bytesSent.toString(),
                    b.bytesReceived.toString(),
                    durationSec.toString(),
                    b.successfulConnections.toString(),
                    b.failedConnections.toString(),
                    b.dnsTimeouts.toString(),
                    b.failoverEvents.toString()
                )
            ).append('\n')
        }

        sessions.forEach { s ->
            val dateStr = formatTimestamp(s.startedAtEpochMs, zoneId)
            val durationSec = s.durationMs / 1_000L
            sb.append(
                row(
                    dateStr,
                    "Session(${s.endReason})",
                    "ALL_VPN_FORWARDED",
                    s.bytesSent.toString(),
                    s.bytesReceived.toString(),
                    durationSec.toString(),
                    s.successfulConnections.toString(),
                    s.failedConnections.toString(),
                    s.dnsTimeouts.toString(),
                    s.failoverCount.toString()
                )
            ).append('\n')
        }

        return sb.toString()
    }

    fun exportSessionsCsv(
        sessions: List<SessionAnalyticsRecord>,
        zoneId: ZoneId = ZoneId.systemDefault()
    ): String {
        val sb = StringBuilder()
        sb.append("StartedAt,EndedAt,DurationSec,UploadBytes,DownloadBytes,WifiBytes,CellularBytes,EthernetBytes,SuccessfulConnections,FailedConnections,DnsTimeouts,FailoverEvents,Interruptions,EndReason\n")
        sessions.sortedByDescending { it.startedAtEpochMs }.forEach { s ->
            sb.append(
                row(
                    formatTimestamp(s.startedAtEpochMs, zoneId),
                    s.endedAtEpochMs?.let { formatTimestamp(it, zoneId) }.orEmpty(),
                    (s.durationMs / 1_000L).toString(),
                    s.bytesSent.toString(),
                    s.bytesReceived.toString(),
                    s.wifiBytes.toString(),
                    s.mobileBytes.toString(),
                    s.ethernetBytes.toString(),
                    s.successfulConnections.toString(),
                    s.failedConnections.toString(),
                    s.dnsTimeouts.toString(),
                    s.failoverCount.toString(),
                    s.interruptions.toString(),
                    s.endReason
                )
            ).append('\n')
        }
        return sb.toString()
    }

    internal fun formatTimestamp(epochMs: Long, zoneId: ZoneId): String =
        Instant.ofEpochMilli(epochMs).atZone(zoneId).format(localDateTimeFormatter)

    private fun row(vararg fields: String): String =
        fields.joinToString(",") { escapeCsv(it) }

    internal fun escapeCsv(value: String): String {
        val needsQuotes = value.contains(',') || value.contains('"') || value.contains('\n') || value.contains('\r')
        if (!needsQuotes) return value
        return "\"" + value.replace("\"", "\"\"") + "\""
    }
}

package com.nextgenfix.netmergepro.ui.statistics

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Cable
import androidx.compose.material.icons.rounded.CellTower
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nextgenfix.netmergepro.R
import com.nextgenfix.netmergepro.model.AnalyticsGranularity
import com.nextgenfix.netmergepro.model.AnalyticsRange
import com.nextgenfix.netmergepro.model.AppAttributionState
import com.nextgenfix.netmergepro.model.DiagnosticStatus
import com.nextgenfix.netmergepro.model.NetworkHealthState
import com.nextgenfix.netmergepro.model.NetworkType
import com.nextgenfix.netmergepro.model.PerNetworkTrafficStats
import com.nextgenfix.netmergepro.model.ReliabilityNetworkStats
import com.nextgenfix.netmergepro.model.SessionAnalyticsRecord
import com.nextgenfix.netmergepro.model.UsageAlertConfig
import com.nextgenfix.netmergepro.model.UsageAlertEvent
import com.nextgenfix.netmergepro.model.VpnStatus
import com.nextgenfix.netmergepro.ui.components.DataConsumptionBarChartCard
import com.nextgenfix.netmergepro.ui.components.HistoricalSpeedChartCard
import com.nextgenfix.netmergepro.ui.components.MetricFormatter
import com.nextgenfix.netmergepro.ui.components.NetworkDistributionDonutCard
import com.nextgenfix.netmergepro.ui.components.TrafficHistoryChartCard
import com.nextgenfix.netmergepro.ui.components.labelRes
import com.nextgenfix.netmergepro.ui.components.titleRes
import com.nextgenfix.netmergepro.ui.theme.MetricTextStyles
import com.nextgenfix.netmergepro.ui.theme.NetMergeTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val localEventFormatter = DateTimeFormatter.ofPattern("MMM d, HH:mm", Locale.US)

@Composable
internal fun LiveAnalyticsSection(
    uiState: StatisticsUiState,
    onRunDiagnostics: () -> Unit
) {
    val metrics = uiState.vpnEngineMetrics
    val isLive = metrics.isRunning || metrics.totalBytesReceivedOrSent() > 0L
    val sessionDurationSec = if (uiState.vpnConnectedSinceEpochMs != null && uiState.vpnStatus == VpnStatus.CONNECTED) {
        ((System.currentTimeMillis() - uiState.vpnConnectedSinceEpochMs) / 1000L).coerceAtLeast(0L)
    } else {
        uiState.trafficSummary.sessionDurationSeconds
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // Primary VPN-forwarded live speed cards
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            StatTile(
                label = stringResource(id = R.string.traffic_download_label),
                value = if (isLive) MetricFormatter.formatSpeedBps(metrics.totalDownloadBps) else "0 bps",
                icon = Icons.Rounded.ArrowDownward,
                accentColor = NetMergeTheme.colors.downloadAccent,
                modifier = Modifier.weight(1f),
                testTag = "stats_live_dl_speed"
            )
            StatTile(
                label = stringResource(id = R.string.traffic_upload_label),
                value = if (isLive) MetricFormatter.formatSpeedBps(metrics.totalUploadBps) else "0 bps",
                icon = Icons.Rounded.ArrowUpward,
                accentColor = NetMergeTheme.colors.uploadAccent,
                modifier = Modifier.weight(1f),
                testTag = "stats_live_ul_speed"
            )
        }

        // Totals
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            StatTile(
                label = stringResource(id = R.string.traffic_total_down_label),
                value = MetricFormatter.formatBytes(metrics.bytesReceived, "0 B"),
                icon = Icons.Rounded.ArrowDownward,
                accentColor = NetMergeTheme.colors.downloadAccent,
                modifier = Modifier.weight(1f),
                testTag = "stats_live_dl_total"
            )
            StatTile(
                label = stringResource(id = R.string.traffic_total_up_label),
                value = MetricFormatter.formatBytes(metrics.bytesTransmitted, "0 B"),
                icon = Icons.Rounded.ArrowUpward,
                accentColor = NetMergeTheme.colors.uploadAccent,
                modifier = Modifier.weight(1f),
                testTag = "stats_live_ul_total"
            )
        }

        // Connection counts & duration
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            StatTile(
                label = stringResource(id = R.string.stats_active_connections_label),
                value = "${metrics.activeTcpConnections + metrics.activeUdpSessions}",
                icon = Icons.Rounded.SwapHoriz,
                accentColor = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.weight(1f),
                testTag = "stats_live_active_conns"
            )
            StatTile(
                label = stringResource(id = R.string.traffic_session_duration),
                value = MetricFormatter.formatDuration(sessionDurationSec),
                icon = Icons.Rounded.Schedule,
                accentColor = MaterialTheme.colorScheme.primary,
                modifier = Modifier.weight(1f),
                testTag = "stats_live_duration"
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            StatTile(
                label = stringResource(id = R.string.stats_conn_ok_label),
                value = "${metrics.totalSuccessfulConnections}",
                icon = Icons.Rounded.CheckCircle,
                accentColor = NetMergeTheme.colors.downloadAccent,
                modifier = Modifier.weight(1f),
                testTag = "stats_live_conn_ok"
            )
            StatTile(
                label = stringResource(id = R.string.stats_conn_fail_label),
                value = "${metrics.totalFailedConnections}",
                icon = Icons.Rounded.ErrorOutline,
                accentColor = MaterialTheme.colorScheme.error,
                modifier = Modifier.weight(1f),
                testTag = "stats_live_conn_fail"
            )
        }

        // Real-time 60s VPN-forwarded speed graph
        TrafficHistoryChartCard(samples = uiState.vpnThroughputHistory60s)

        // Session info card
        AnalyticsCard(title = stringResource(id = R.string.stats_session_info_title), testTag = "stats_session_card") {
            val upstreamLabel = metrics.selectedUpstream?.let {
                "${stringResource(id = it.networkType.labelRes)} (${it.interfaceName ?: it.networkId})"
            } ?: stringResource(id = R.string.vpn_upstream_none)
            InfoLine(stringResource(id = R.string.stats_current_upstream_label), upstreamLabel)
            InfoLine(stringResource(id = R.string.stats_session_status_label), stringResource(id = R.string.stats_session_status_value))
            InfoLine(stringResource(id = R.string.stats_session_mode_label), stringResource(id = uiState.schedulingMode.titleRes))
            InfoLine(stringResource(id = R.string.stats_session_interval_label), stringResource(id = uiState.monitoringInterval.labelRes))
            InfoLine(
                stringResource(id = R.string.stats_timezone_note, uiState.zoneIdLabel),
                uiState.vpnStatus.name
            )
        }

        // Compact engine counters card
        AnalyticsCard(title = stringResource(id = R.string.vpn_engine_metrics_title), testTag = "stats_engine_card") {
            InfoLine(stringResource(id = R.string.vpn_metric_tun_rx), "${metrics.tunPacketsReceived}")
            InfoLine(stringResource(id = R.string.vpn_metric_tun_tx), "${metrics.packetsWrittenToTun}")
            InfoLine(stringResource(id = R.string.vpn_metric_dns_sent), "${metrics.dnsQueriesSent} / ${metrics.dnsResponsesReceived}")
            InfoLine(stringResource(id = R.string.vpn_metric_dns_timeouts), "${metrics.dnsTimeouts}")
            InfoLine(stringResource(id = R.string.vpn_metric_protect_fail), "${metrics.protectFailures}")
            InfoLine(stringResource(id = R.string.vpn_metric_bind_fail), "${metrics.bindFailures}")
            metrics.lastError?.let { err ->
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = err,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
        }

        // Upstream diagnostic check runner
        AnalyticsCard(title = stringResource(id = R.string.vpn_diag_title), testTag = "stats_diag_card") {
            Text(
                text = stringResource(id = R.string.vpn_diag_subtitle),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(10.dp))
            Button(
                onClick = onRunDiagnostics,
                enabled = !uiState.diagnosticReport.isRunning,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("stats_run_diagnostics_button")
            ) {
                Text(
                    text = stringResource(
                        id = if (uiState.diagnosticReport.isRunning) R.string.vpn_diag_running else R.string.vpn_diag_run_button
                    )
                )
            }
            if (uiState.diagnosticReport.checks.isNotEmpty()) {
                Spacer(modifier = Modifier.height(10.dp))
                uiState.diagnosticReport.checks.forEach { check ->
                    val statusColor = when (check.status) {
                        DiagnosticStatus.PASS -> NetMergeTheme.colors.downloadAccent
                        DiagnosticStatus.WARN -> Color(0xFFF59E0B)
                        DiagnosticStatus.FAIL -> MaterialTheme.colorScheme.error
                        DiagnosticStatus.SKIPPED -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.Top
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = check.title,
                                style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = check.detail,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = check.status.name,
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                            color = statusColor
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun NetworksAnalyticsSection(uiState: StatisticsUiState) {
    val liveByType = uiState.vpnEngineMetrics.perNetworkStats.groupBy { it.networkType }
    val shareByType = uiState.networkShares.associateBy { it.networkType }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        NetworkDistributionDonutCard(shares = uiState.networkShares)

        NetworkType.entries.forEach { type ->
            val liveList = liveByType[type].orEmpty()
            val aggShare = shareByType[type]
            val liveDl = liveList.sumOf { it.downloadBps }
            val liveUl = liveList.sumOf { it.uploadBps }
            val liveSent = liveList.sumOf { it.bytesSent }
            val liveRecv = liveList.sumOf { it.bytesReceived }
            val liveOk = liveList.sumOf { it.successfulConnections }
            val liveFail = liveList.sumOf { it.failedConnections }
            val liveActive = liveList.sumOf { it.activeConnections }
            val liveConnMs = liveList.sumOf { it.connectedDurationMs }

            val totalSent = maxOf(liveSent, aggShare?.bytesSent ?: 0L)
            val totalRecv = maxOf(liveRecv, aggShare?.bytesReceived ?: 0L)
            val totalOk = maxOf(liveOk, aggShare?.successfulConnections ?: 0L)
            val totalFail = maxOf(liveFail, aggShare?.failedConnections ?: 0L)
            val totalConnSec = maxOf(liveConnMs, aggShare?.connectedDurationMs ?: 0L) / 1000L
            val pctText = aggShare?.sharePercent?.let {
                "${String.format(Locale.US, "%.1f", it)}%"
            } ?: liveList.firstOrNull()?.utilizationPercentage?.let {
                "${String.format(Locale.US, "%.1f", it)}%"
            } ?: stringResource(id = R.string.stats_share_unavailable)

            AnalyticsCard(
                title = stringResource(id = type.labelRes),
                trailing = pctText,
                testTag = "stats_net_card_${type.storageKey}"
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = networkIcon(type),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = if (liveActive > 0) "$liveActive active" else "Idle",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text(
                        text = "↓ ${MetricFormatter.formatSpeedBps(liveDl)} · ↑ ${MetricFormatter.formatSpeedBps(liveUl)}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                HorizontalDivider(color = NetMergeTheme.colors.cardBorder)
                Spacer(modifier = Modifier.height(8.dp))
                InfoLine(stringResource(id = R.string.traffic_total_down_label), MetricFormatter.formatBytes(totalRecv, "0 B"))
                InfoLine(stringResource(id = R.string.traffic_total_up_label), MetricFormatter.formatBytes(totalSent, "0 B"))
                InfoLine(stringResource(id = R.string.stats_active_connections_label), "$liveActive (${totalOk} ok / ${totalFail} fail)")
                InfoLine(stringResource(id = R.string.stats_connected_time_label), MetricFormatter.formatDuration(totalConnSec))
            }
        }

        // Failover log summary
        AnalyticsCard(title = stringResource(id = R.string.failover_events_title), testTag = "stats_failovers_card") {
            val events = uiState.vpnEngineMetrics.failoverEvents
            if (events.isEmpty()) {
                Text(
                    text = stringResource(id = R.string.failover_events_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                events.take(12).forEach { ev ->
                    val ts = Instant.ofEpochMilli(ev.timestampEpochMs)
                        .atZone(ZoneId.systemDefault())
                        .format(localEventFormatter)
                    InfoLine(
                        label = "$ts · ${ev.networkType.name}",
                        value = "${ev.fromState.name} → ${ev.toState.name}"
                    )
                }
            }
        }
    }
}

@Composable
internal fun HistoryAnalyticsSection(
    uiState: StatisticsUiState,
    onSelectRange: (AnalyticsRange) -> Unit,
    onSelectGranularity: (AnalyticsGranularity) -> Unit,
    onCustomRangeChanged: (LocalDate, LocalDate) -> Unit,
    onClearHistory: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // Range selector row
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            listOf(
                AnalyticsRange.HOUR_24 to R.string.stats_range_24h,
                AnalyticsRange.DAYS_7 to R.string.stats_range_7d,
                AnalyticsRange.DAYS_30 to R.string.stats_range_30d,
                AnalyticsRange.MONTH to R.string.stats_range_month,
                AnalyticsRange.CUSTOM to R.string.stats_range_custom
            ).forEach { (range, labelRes) ->
                FilterChip(
                    selected = uiState.selectedRange == range,
                    onClick = { onSelectRange(range) },
                    label = { Text(stringResource(id = labelRes)) },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("stats_range_${range.name.lowercase()}")
                )
            }
        }

        if (uiState.selectedRange == AnalyticsRange.CUSTOM) {
            AnalyticsCard(title = stringResource(id = R.string.stats_range_custom), testTag = "stats_custom_range_card") {
                DateStepperRow(
                    label = stringResource(id = R.string.stats_custom_range_start, uiState.customStartDate.toString()),
                    onPrev = { onCustomRangeChanged(uiState.customStartDate.minusDays(1), uiState.customEndDate) },
                    onNext = { onCustomRangeChanged(uiState.customStartDate.plusDays(1), uiState.customEndDate) }
                )
                DateStepperRow(
                    label = stringResource(id = R.string.stats_custom_range_end, uiState.customEndDate.toString()),
                    onPrev = { onCustomRangeChanged(uiState.customStartDate, uiState.customEndDate.minusDays(1)) },
                    onNext = { onCustomRangeChanged(uiState.customStartDate, uiState.customEndDate.plusDays(1)) }
                )
            }
        }

        // Granularity selector row
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            listOf(
                AnalyticsGranularity.HOURLY to R.string.stats_gran_hourly,
                AnalyticsGranularity.DAILY to R.string.stats_gran_daily,
                AnalyticsGranularity.WEEKLY to R.string.stats_gran_weekly,
                AnalyticsGranularity.MONTHLY to R.string.stats_gran_monthly
            ).forEach { (gran, labelRes) ->
                FilterChip(
                    selected = uiState.granularity == gran,
                    onClick = { onSelectGranularity(gran) },
                    label = { Text(stringResource(id = labelRes)) },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("stats_gran_${gran.name.lowercase()}")
                )
            }
        }

        // Summary KPIs
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            StatTile(
                label = stringResource(id = R.string.stats_total_in_range),
                value = MetricFormatter.formatBytes(uiState.rangeTotalBytes, "0 B"),
                icon = Icons.Rounded.SwapHoriz,
                accentColor = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.weight(1f),
                testTag = "stats_range_total"
            )
            StatTile(
                label = stringResource(id = R.string.stats_peak_dl),
                value = MetricFormatter.formatSpeedBps(uiState.rangePeakDownloadBps),
                icon = Icons.Rounded.Speed,
                accentColor = NetMergeTheme.colors.downloadAccent,
                modifier = Modifier.weight(1f),
                testTag = "stats_range_peak_dl"
            )
        }

        DataConsumptionBarChartCard(points = uiState.aggregatedPoints)
        HistoricalSpeedChartCard(points = uiState.aggregatedPoints)

        // Session history card
        AnalyticsCard(title = stringResource(id = R.string.stats_sessions_title), testTag = "stats_sessions_card") {
            Text(
                text = stringResource(id = R.string.stats_timezone_note, uiState.zoneIdLabel),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(8.dp))
            val sessions = uiState.analyticsSnapshot.sessions
            if (sessions.isEmpty()) {
                Text(
                    text = stringResource(id = R.string.stats_sessions_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                sessions.take(20).forEach { s ->
                    SessionHistoryRow(s)
                    HorizontalDivider(
                        color = NetMergeTheme.colors.cardBorder.copy(alpha = 0.6f),
                        modifier = Modifier.padding(vertical = 6.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.height(6.dp))
            OutlinedButton(
                onClick = onClearHistory,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("stats_clear_history_button")
            ) {
                Icon(imageVector = Icons.Rounded.DeleteOutline, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text(text = stringResource(id = R.string.stats_clear_history))
            }
        }
    }
}

@Composable
internal fun AppsAnalyticsSection(
    uiState: StatisticsUiState,
    loadIcon: (String) -> Drawable?
) {
    val metrics = uiState.vpnEngineMetrics
    val totalAppBytes = metrics.perAppStats.sumOf { it.totalBytes } + metrics.unattributedBytes

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        AnalyticsCard(title = stringResource(id = R.string.apps_stats_title), testTag = "stats_apps_card") {
            val showUnavailable = metrics.perAppStats.isEmpty() &&
                metrics.appAttributionState != AppAttributionState.AVAILABLE
            if (showUnavailable || metrics.appAttributionNote != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.small)
                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f))
                        .padding(10.dp),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Info,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = metrics.appAttributionNote
                            ?: stringResource(id = R.string.apps_stats_unavailable_default),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.height(10.dp))
            }

            if (metrics.perAppStats.isEmpty()) {
                Text(
                    text = stringResource(id = R.string.apps_stats_unavailable_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
            } else {
                metrics.perAppStats.sortedByDescending { it.totalBytes }.forEach { entry ->
                    val pct = if (totalAppBytes > 0L) {
                        (entry.totalBytes.toFloat() / totalAppBytes.toFloat()) * 100f
                    } else 0f
                    AppUsageRow(
                        label = entry.appName ?: entry.packageName,
                        packageName = entry.packageName,
                        bytesSent = entry.bytesSent,
                        bytesReceived = entry.bytesReceived,
                        sharePercent = pct,
                        loadIcon = loadIcon
                    )
                    HorizontalDivider(
                        color = NetMergeTheme.colors.cardBorder.copy(alpha = 0.6f),
                        modifier = Modifier.padding(vertical = 8.dp)
                    )
                }
            }

            if (metrics.unattributedBytes > 0L) {
                InfoLine(
                    label = stringResource(id = R.string.apps_stats_unattributed, "").trim().removeSuffix(":"),
                    value = MetricFormatter.formatBytes(metrics.unattributedBytes, "0 B")
                )
            }
        }
    }
}

@Composable
internal fun ReliabilityAnalyticsSection(uiState: StatisticsUiState) {
    val snap = uiState.analyticsSnapshot
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        AnalyticsCard(title = stringResource(id = R.string.stats_reliability_title), testTag = "stats_reliability_overview_card") {
            Text(
                text = stringResource(id = R.string.stats_reliability_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(8.dp))
            InfoLine(
                label = stringResource(id = R.string.stats_reliability_interruptions),
                value = "${snap.sessionInterruptions}"
            )
        }

        uiState.reliabilityByType.forEach { rel ->
            val uptimeStr = rel.uptimePercent?.let {
                "${String.format(Locale.US, "%.1f", it)}%"
            } ?: stringResource(id = R.string.stats_reliability_na)
            AnalyticsCard(
                title = stringResource(id = rel.networkType.labelRes),
                trailing = uptimeStr,
                testTag = "stats_rel_card_${rel.networkType.storageKey}"
            ) {
                InfoLine(stringResource(id = R.string.stats_reliability_uptime), uptimeStr)
                InfoLine(
                    stringResource(id = R.string.stats_reliability_measured),
                    MetricFormatter.formatDuration(rel.measuredDurationMs / 1000L)
                )
                InfoLine(stringResource(id = R.string.stats_reliability_losses), "${rel.lossEvents}")
                InfoLine(stringResource(id = R.string.stats_reliability_recoveries), "${rel.recoveryEvents}")
                InfoLine(stringResource(id = R.string.stats_reliability_conn_fail), "${rel.connectFailures}")
                InfoLine(stringResource(id = R.string.stats_reliability_dns_timeout), "${rel.dnsTimeouts}")
                InfoLine(stringResource(id = R.string.stats_reliability_failovers), "${rel.failoverEvents}")
            }
        }
    }
}

@Composable
internal fun AlertsAnalyticsSection(
    uiState: StatisticsUiState,
    onSaveConfig: (UsageAlertConfig) -> Unit,
    onClearAlertHistory: () -> Unit,
    onValidationError: (String) -> Unit
) {
    val cfg = uiState.usageAlertConfig
    var dailyText by remember(cfg.dailyLimitBytes) {
        mutableStateOf(cfg.dailyLimitBytes?.let { formatGbInput(it) }.orEmpty())
    }
    var monthlyText by remember(cfg.monthlyLimitBytes) {
        mutableStateOf(cfg.monthlyLimitBytes?.let { formatGbInput(it) }.orEmpty())
    }
    var notifyEnabled by remember(cfg.notificationsEnabled) { mutableStateOf(cfg.notificationsEnabled) }
    var autoStopEnabled by remember(cfg.autoDisconnectOnLimit) { mutableStateOf(cfg.autoDisconnectOnLimit) }
    var thresholds by remember(cfg.warningThresholdPercents) { mutableStateOf(cfg.warningThresholdPercents.toSet()) }
    val invalidMsg = stringResource(id = R.string.stats_alerts_invalid_limit)

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // Usage progress summary
        AnalyticsCard(title = stringResource(id = R.string.stats_alerts_title), testTag = "stats_alerts_progress_card") {
            UsageProgressRow(
                label = stringResource(id = R.string.stats_alerts_daily_used),
                usedBytes = uiState.todayUsageBytes,
                limitBytes = cfg.dailyLimitBytes
            )
            Spacer(modifier = Modifier.height(10.dp))
            UsageProgressRow(
                label = stringResource(id = R.string.stats_alerts_monthly_used),
                usedBytes = uiState.monthUsageBytes,
                limitBytes = cfg.monthlyLimitBytes
            )
        }

        // Config form
        AnalyticsCard(title = stringResource(id = R.string.stats_alerts_save), testTag = "stats_alerts_config_card") {
            OutlinedTextField(
                value = dailyText,
                onValueChange = { dailyText = it },
                label = { Text(stringResource(id = R.string.stats_alerts_daily_limit_label)) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("stats_daily_limit_input")
            )
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedTextField(
                value = monthlyText,
                onValueChange = { monthlyText = it },
                label = { Text(stringResource(id = R.string.stats_alerts_monthly_limit_label)) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("stats_monthly_limit_input")
            )
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = stringResource(id = R.string.stats_alerts_thresholds_label),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(50, 75, 90, 100).forEach { pct ->
                    val selected = pct in thresholds
                    FilterChip(
                        selected = selected,
                        onClick = {
                            thresholds = if (selected && thresholds.size > 1) {
                                thresholds - pct
                            } else {
                                thresholds + pct
                            }
                        },
                        label = { Text("$pct%") },
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("stats_threshold_chip_$pct")
                    )
                }
            }
            Spacer(modifier = Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(stringResource(id = R.string.stats_alerts_notify_label), style = MaterialTheme.typography.bodyMedium)
                    Text(
                        stringResource(id = R.string.stats_alerts_notify_desc),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = notifyEnabled,
                    onCheckedChange = { notifyEnabled = it },
                    modifier = Modifier.testTag("stats_alerts_notify_switch")
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(stringResource(id = R.string.stats_alerts_autostop_label), style = MaterialTheme.typography.bodyMedium)
                    Text(
                        stringResource(id = R.string.stats_alerts_autostop_desc),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = autoStopEnabled,
                    onCheckedChange = { autoStopEnabled = it },
                    modifier = Modifier.testTag("stats_alerts_autostop_switch")
                )
            }
            Spacer(modifier = Modifier.height(12.dp))
            Button(
                onClick = {
                    val dailyBytes = parseGbInput(dailyText)
                    val monthlyBytes = parseGbInput(monthlyText)
                    if ((dailyText.isNotBlank() && dailyBytes == null) ||
                        (monthlyText.isNotBlank() && monthlyBytes == null)
                    ) {
                        onValidationError(invalidMsg)
                    } else {
                        onSaveConfig(
                            UsageAlertConfig(
                                dailyLimitBytes = dailyBytes,
                                monthlyLimitBytes = monthlyBytes,
                                warningThresholdPercents = thresholds.sorted(),
                                notificationsEnabled = notifyEnabled,
                                autoDisconnectOnLimit = autoStopEnabled
                            )
                        )
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("stats_alerts_save_button")
            ) {
                Icon(imageVector = Icons.Rounded.NotificationsActive, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text(stringResource(id = R.string.stats_alerts_save))
            }
        }

        // Alert history card
        AnalyticsCard(title = stringResource(id = R.string.stats_alerts_history_title), testTag = "stats_alerts_history_card") {
            val alerts = uiState.analyticsSnapshot.alertHistory
            if (alerts.isEmpty()) {
                Text(
                    text = stringResource(id = R.string.stats_alerts_history_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                alerts.take(25).forEach { ev ->
                    AlertHistoryRow(ev)
                    HorizontalDivider(
                        color = NetMergeTheme.colors.cardBorder.copy(alpha = 0.6f),
                        modifier = Modifier.padding(vertical = 6.dp)
                    )
                }
                Spacer(modifier = Modifier.height(4.dp))
                TextButton(
                    onClick = onClearAlertHistory,
                    modifier = Modifier
                        .align(Alignment.End)
                        .heightIn(min = 48.dp)
                        .testTag("stats_alerts_clear_button")
                ) {
                    Text(stringResource(id = R.string.stats_alerts_clear))
                }
            }
        }
    }
}

@Composable
private fun UsageProgressRow(
    label: String,
    usedBytes: Long,
    limitBytes: Long?
) {
    val pct = if (limitBytes != null && limitBytes > 0L) {
        (usedBytes.toFloat() / limitBytes.toFloat()).coerceIn(0f, 1f)
    } else 0f
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
            Text(
                text = if (limitBytes != null) {
                    "${MetricFormatter.formatBytes(usedBytes, "0 B")} / ${MetricFormatter.formatBytes(limitBytes, "0 B")}"
                } else {
                    "${MetricFormatter.formatBytes(usedBytes, "0 B")} · ${stringResource(id = R.string.stats_alerts_unlimited)}"
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (limitBytes != null) {
            LinearProgressIndicator(
                progress = { pct },
                color = when {
                    pct >= 0.9f -> MaterialTheme.colorScheme.error
                    pct >= 0.75f -> Color(0xFFF59E0B)
                    else -> NetMergeTheme.colors.downloadAccent
                },
                trackColor = NetMergeTheme.colors.chartGrid.copy(alpha = 0.4f),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(8.dp)
                    .clip(CircleShape)
            )
        }
    }
}

@Composable
private fun AlertHistoryRow(event: UsageAlertEvent) {
    val ts = Instant.ofEpochMilli(event.timestampEpochMs)
        .atZone(ZoneId.systemDefault())
        .format(localEventFormatter)
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Icon(
            imageVector = Icons.Rounded.Warning,
            contentDescription = null,
            tint = if (event.thresholdPercent >= 100) MaterialTheme.colorScheme.error else Color(0xFFF59E0B),
            modifier = Modifier.size(18.dp)
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "${event.scopeLabel} · ${event.thresholdPercent}% (${MetricFormatter.formatBytes(event.usedBytes, "0 B")} / ${MetricFormatter.formatBytes(event.limitBytes, "0 B")})",
                style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = "$ts · ${event.actionTaken}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun SessionHistoryRow(s: SessionAnalyticsRecord) {
    val ts = Instant.ofEpochMilli(s.startedAtEpochMs)
        .atZone(ZoneId.systemDefault())
        .format(localEventFormatter)
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "$ts · ${s.endReason}",
                style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = MetricFormatter.formatBytes(s.totalBytes, "0 B"),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.secondary
            )
        }
        Text(
            text = "${MetricFormatter.formatDuration(s.durationMs / 1000L)} · ↓ ${MetricFormatter.formatBytes(s.bytesReceived, "0 B")} · ↑ ${MetricFormatter.formatBytes(s.bytesSent, "0 B")} · ${s.successfulConnections} ok / ${s.failedConnections} fail",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun AppUsageRow(
    label: String,
    packageName: String,
    bytesSent: Long,
    bytesReceived: Long,
    sharePercent: Float,
    loadIcon: (String) -> Drawable?
) {
    val bitmap by produceState<Bitmap?>(initialValue = null, packageName) {
        value = withContext(Dispatchers.IO) {
            loadIcon(packageName)?.toSmallBitmap(96)
        }
    }
    val total = bytesSent + bytesReceived
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (bitmap != null) {
                Image(
                    bitmap = bitmap!!.asImageBitmap(),
                    contentDescription = stringResource(id = R.string.cd_app_icon),
                    modifier = Modifier
                        .size(36.dp)
                        .clip(MaterialTheme.shapes.small)
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(MaterialTheme.shapes.small)
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Apps,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "↓ ${MetricFormatter.formatBytes(bytesReceived, "0 B")} · ↑ ${MetricFormatter.formatBytes(bytesSent, "0 B")}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(
                    text = MetricFormatter.formatBytes(total, "0 B"),
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = "${String.format(Locale.US, "%.1f", sharePercent)}%",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.secondary
                )
            }
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(4.dp)
                .clip(CircleShape)
                .background(NetMergeTheme.colors.chartGrid.copy(alpha = 0.3f))
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth((sharePercent / 100f).coerceIn(0f, 1f))
                    .height(4.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.secondary)
            )
        }
    }
}

@Composable
private fun DateStepperRow(
    label: String,
    onPrev: () -> Unit,
    onNext: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(text = label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(onClick = onPrev, modifier = Modifier.heightIn(min = 48.dp)) { Text("−1d") }
            TextButton(onClick = onNext, modifier = Modifier.heightIn(min = 48.dp)) { Text("+1d") }
        }
    }
}

@Composable
internal fun AnalyticsCard(
    title: String,
    trailing: String? = null,
    testTag: String,
    content: @Composable () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag(testTag),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, NetMergeTheme.colors.cardBorder),
        tonalElevation = 1.dp
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                if (trailing != null) {
                    Text(
                        text = trailing,
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.secondary
                    )
                }
            }
            Spacer(modifier = Modifier.height(10.dp))
            content()
        }
    }
}

@Composable
private fun StatTile(
    label: String,
    value: String,
    icon: ImageVector,
    accentColor: Color,
    modifier: Modifier = Modifier,
    testTag: String
) {
    Surface(
        modifier = modifier.testTag(testTag),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, NetMergeTheme.colors.cardBorder),
        tonalElevation = 1.dp
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = accentColor,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Text(
                text = value,
                style = MetricTextStyles.LargeRate.copy(fontSize = MaterialTheme.typography.titleLarge.fontSize),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun InfoLine(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

private fun networkIcon(type: NetworkType): ImageVector = when (type) {
    NetworkType.WIFI -> Icons.Rounded.Wifi
    NetworkType.MOBILE -> Icons.Rounded.CellTower
    NetworkType.ETHERNET -> Icons.Rounded.Cable
}

private fun com.nextgenfix.netmergepro.model.VpnEngineMetrics.totalBytesReceivedOrSent(): Long =
    bytesReceived + bytesTransmitted

private fun formatGbInput(bytes: Long): String {
    val gb = bytes.toDouble() / UsageAlertConfig.BYTES_PER_GB.toDouble()
    return if (gb % 1.0 == 0.0) gb.toLong().toString() else String.format(Locale.US, "%.2f", gb)
}

private fun parseGbInput(raw: String): Long? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    val gb = trimmed.toDoubleOrNull() ?: return null
    if (gb <= 0.0 || gb > 10_000.0) return null
    return (gb * UsageAlertConfig.BYTES_PER_GB.toDouble()).toLong().coerceAtLeast(1L)
}

private fun Drawable.toSmallBitmap(sizePx: Int): Bitmap {
    val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bmp)
    setBounds(0, 0, sizePx, sizePx)
    draw(canvas)
    return bmp
}

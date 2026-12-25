package com.nextgenfix.netmergepro.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nextgenfix.netmergepro.R
import com.nextgenfix.netmergepro.model.TrafficSummary
import com.nextgenfix.netmergepro.ui.theme.MetricTextStyles
import com.nextgenfix.netmergepro.ui.theme.NetMergeTheme

@Composable
fun TrafficHeroCard(
    summary: TrafficSummary,
    modifier: Modifier = Modifier,
    isLoadBalancingActive: Boolean = false
) {
    val colors = NetMergeTheme.colors
    val unavailableRate = stringResource(id = R.string.traffic_unit_unavailable)
    val unavailableData = stringResource(id = R.string.traffic_data_unavailable)

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("traffic_hero_card"),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, colors.cardBorder),
        tonalElevation = 1.dp
    ) {
        Column(modifier = Modifier.padding(18.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(id = R.string.traffic_card_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                ConnectionStatusBadge(
                    state = summary.overallState,
                    overrideText = stringResource(
                        id = if (isLoadBalancingActive) R.string.status_engine_active
                        else R.string.status_engine_standby
                    )
                )
            }

            Spacer(modifier = Modifier.height(18.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                SpeedMetricBlock(
                    label = stringResource(id = R.string.traffic_download_label),
                    value = MetricFormatter.formatSpeedMbps(summary.downloadBps, unavailableRate),
                    icon = Icons.Rounded.ArrowDownward,
                    accent = colors.downloadAccent,
                    modifier = Modifier.weight(1f)
                )
                SpeedMetricBlock(
                    label = stringResource(id = R.string.traffic_upload_label),
                    value = MetricFormatter.formatSpeedMbps(summary.uploadBps, unavailableRate),
                    icon = Icons.Rounded.ArrowUpward,
                    accent = colors.uploadAccent,
                    modifier = Modifier.weight(1f)
                )
            }

            Spacer(modifier = Modifier.height(16.dp))
            HorizontalDivider(color = colors.cardBorder, thickness = 1.dp)
            Spacer(modifier = Modifier.height(14.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                CompactTrafficStat(
                    label = stringResource(id = R.string.traffic_total_down_label),
                    value = MetricFormatter.formatBytes(summary.totalDownloadedBytes, unavailableData),
                    modifier = Modifier.weight(1f)
                )
                CompactTrafficStat(
                    label = stringResource(id = R.string.traffic_total_up_label),
                    value = MetricFormatter.formatBytes(summary.totalUploadedBytes, unavailableData),
                    modifier = Modifier.weight(1f)
                )
            }

            Spacer(modifier = Modifier.height(12.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                CompactTrafficStat(
                    label = stringResource(id = R.string.traffic_session_duration),
                    value = MetricFormatter.formatDuration(summary.sessionDurationSeconds),
                    modifier = Modifier.weight(1f)
                )
                CompactTrafficStat(
                    label = stringResource(id = R.string.traffic_active_networks),
                    value = stringResource(
                        id = R.string.traffic_active_default,
                        summary.activeNetworkCount,
                        summary.totalInterfaceCount
                    ),
                    modifier = Modifier.weight(1f)
                )
            }

            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = stringResource(id = R.string.traffic_awaiting_telemetry),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun SpeedMetricBlock(
    label: String,
    value: String,
    icon: ImageVector,
    accent: Color,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
        border = BorderStroke(1.dp, NetMergeTheme.colors.cardBorder)
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(22.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(accent.copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = accent,
                        modifier = Modifier.size(14.dp)
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = value,
                style = MetricTextStyles.LargeRate,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun CompactTrafficStat(
    label: String,
    value: String,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = value,
            style = MetricTextStyles.MediumValue,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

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
import androidx.compose.material.icons.rounded.CellTower
import androidx.compose.material.icons.rounded.SettingsEthernet
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nextgenfix.netmergepro.R
import com.nextgenfix.netmergepro.model.ConnectionState
import com.nextgenfix.netmergepro.model.NetworkInterfaceStatus
import com.nextgenfix.netmergepro.model.NetworkType
import com.nextgenfix.netmergepro.ui.theme.MetricTextStyles
import com.nextgenfix.netmergepro.ui.theme.NetMergeTheme

@Composable
fun NetworkInterfaceCard(
    status: NetworkInterfaceStatus,
    onParticipationChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = NetMergeTheme.colors
    val unavailableRate = stringResource(id = R.string.traffic_unit_unavailable)
    val switchDescription = stringResource(id = status.type.switchContentDescriptionRes)

    val borderColor = if (status.isParticipating) {
        colors.cardBorder
    } else {
        colors.cardBorder.copy(alpha = 0.55f)
    }

    val iconTint = if (status.isParticipating) {
        MaterialTheme.colorScheme.secondary
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("network_card_${status.type.storageKey}"),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, borderColor),
        tonalElevation = 1.dp
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(
                            if (status.isParticipating) {
                                MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f)
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant
                            }
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = status.type.iconVector(),
                        contentDescription = null,
                        tint = iconTint,
                        modifier = Modifier.size(22.dp)
                    )
                }

                Spacer(modifier = Modifier.width(12.dp))

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = stringResource(id = status.type.labelRes),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (status.isDefaultNetwork) {
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = MaterialTheme.colorScheme.primaryContainer
                            ) {
                                Text(
                                    text = stringResource(id = R.string.status_default_route),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }
                    }

                    ConnectionStatusBadge(state = status.connectionState)

                    Text(
                        text = resolvePrimaryLabel(status),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = resolveSecondaryLabel(status),
                        style = MetricTextStyles.AxisLabel,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Spacer(modifier = Modifier.width(8.dp))

                Switch(
                    checked = status.isParticipating,
                    onCheckedChange = onParticipationChanged,
                    modifier = Modifier
                        .semantics { contentDescription = switchDescription }
                        .testTag("network_switch_${status.type.storageKey}"),
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = MaterialTheme.colorScheme.onSecondary,
                        checkedTrackColor = MaterialTheme.colorScheme.secondary,
                        uncheckedThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        uncheckedTrackColor = MaterialTheme.colorScheme.surfaceVariant,
                        uncheckedBorderColor = colors.cardBorder
                    )
                )
            }

            Spacer(modifier = Modifier.height(12.dp))
            HorizontalDivider(color = colors.cardBorder.copy(alpha = 0.8f), thickness = 1.dp)
            Spacer(modifier = Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    InlineRateChip(
                        icon = Icons.Rounded.ArrowDownward,
                        value = MetricFormatter.formatSpeedMbps(status.downloadBps, unavailableRate),
                        tint = colors.downloadAccent
                    )
                    InlineRateChip(
                        icon = Icons.Rounded.ArrowUpward,
                        value = MetricFormatter.formatSpeedMbps(status.uploadBps, unavailableRate),
                        tint = colors.uploadAccent
                    )
                }
                Text(
                    text = if (status.isParticipating) {
                        stringResource(id = R.string.status_participating)
                    } else {
                        stringResource(id = R.string.status_excluded)
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = if (status.isParticipating) {
                        colors.connected
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }

            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = listOf(
                        stringResource(id = R.string.network_priority_label, status.priority),
                        stringResource(id = R.string.network_weight_label, status.weight),
                        stringResource(id = R.string.network_connections_label, status.activeConnections)
                    ).joinToString(" · "),
                    style = MetricTextStyles.AxisLabel,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                status.healthState?.let { health ->
                    val healthColor = when (health) {
                        com.nextgenfix.netmergepro.model.NetworkHealthState.HEALTHY -> colors.connected
                        com.nextgenfix.netmergepro.model.NetworkHealthState.DEGRADED -> colors.standby
                        com.nextgenfix.netmergepro.model.NetworkHealthState.UNHEALTHY -> colors.disconnected
                    }
                    Text(
                        text = stringResource(id = health.labelRes),
                        style = MaterialTheme.typography.labelSmall,
                        color = healthColor
                    )
                }
            }
            if (status.totalBytesSent > 0L || status.totalBytesReceived > 0L ||
                status.successfulConnections > 0L || status.failedConnections > 0L
            ) {
                Spacer(modifier = Modifier.height(2.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "RX ${MetricFormatter.formatBytes(status.totalBytesReceived, "0 B")} · TX ${MetricFormatter.formatBytes(status.totalBytesSent, "0 B")}",
                        style = MetricTextStyles.AxisLabel,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = stringResource(
                            id = R.string.network_conn_totals,
                            status.successfulConnections,
                            status.failedConnections
                        ),
                        style = MetricTextStyles.AxisLabel,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun InlineRateChip(
    icon: ImageVector,
    value: String,
    tint: androidx.compose.ui.graphics.Color
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(14.dp)
        )
        Text(
            text = value,
            style = MetricTextStyles.CompactValue,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

@Composable
private fun resolvePrimaryLabel(status: NetworkInterfaceStatus): String {
    if (status.primaryLabel != null) return status.primaryLabel

    val isDetected = status.connectionState == ConnectionState.CONNECTED ||
        status.connectionState == ConnectionState.CONNECTED_NO_INTERNET ||
        status.connectionState == ConnectionState.AVAILABLE

    if (!isDetected) {
        return stringResource(id = status.type.placeholderPrimaryRes)
    }

    return when (status.type) {
        NetworkType.WIFI -> when {
            status.ssid != null -> status.ssid
            status.ssidRestricted -> stringResource(id = R.string.network_wifi_ssid_restricted)
            status.interfaceName != null -> stringResource(id = R.string.network_meta_iface, status.interfaceName)
            else -> stringResource(id = R.string.network_wifi)
        }
        NetworkType.MOBILE -> when {
            status.carrierName != null -> stringResource(id = R.string.network_meta_carrier, status.carrierName)
            else -> stringResource(id = R.string.network_mobile_placeholder)
        }
        NetworkType.ETHERNET -> when {
            status.interfaceName != null -> stringResource(id = R.string.network_meta_iface, status.interfaceName)
            else -> stringResource(id = R.string.network_ethernet)
        }
    }
}

@Composable
private fun resolveSecondaryLabel(status: NetworkInterfaceStatus): String {
    if (status.secondaryLabel != null) return status.secondaryLabel

    val isDetected = status.connectionState == ConnectionState.CONNECTED ||
        status.connectionState == ConnectionState.CONNECTED_NO_INTERNET ||
        status.connectionState == ConnectionState.AVAILABLE

    if (!isDetected) {
        return stringResource(id = status.type.placeholderSecondaryRes)
    }

    val parts = buildList {
        when (status.type) {
            NetworkType.WIFI -> {
                status.linkSpeedMbps?.let {
                    add(stringResource(id = R.string.network_meta_link_speed, it))
                }
                status.interfaceName?.let {
                    add(stringResource(id = R.string.network_meta_iface, it))
                }
            }
            NetworkType.MOBILE -> {
                status.networkTechnology?.let {
                    add(stringResource(id = R.string.network_meta_tech, it))
                } ?: add(stringResource(id = R.string.network_mobile_rat_placeholder))
                status.interfaceName?.let {
                    add(stringResource(id = R.string.network_meta_iface, it))
                }
            }
            NetworkType.ETHERNET -> {
                status.downstreamBandwidthKbps?.let { kbps ->
                    add(stringResource(id = R.string.network_meta_link_speed, kbps / 1000))
                }
            }
        }
        add(
            if (status.isInternetValidated) {
                stringResource(id = R.string.status_validated)
            } else {
                stringResource(id = R.string.status_not_validated)
            }
        )
    }

    return parts.joinToString(separator = " · ")
}

fun NetworkType.iconVector(): ImageVector = when (this) {
    NetworkType.WIFI -> Icons.Rounded.Wifi
    NetworkType.MOBILE -> Icons.Rounded.CellTower
    NetworkType.ETHERNET -> Icons.Rounded.SettingsEthernet
}

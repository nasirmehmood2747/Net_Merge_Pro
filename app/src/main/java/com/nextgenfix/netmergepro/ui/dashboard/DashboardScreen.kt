package com.nextgenfix.netmergepro.ui.dashboard

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.VpnKey
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.core.os.ConfigurationCompat
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.nextgenfix.netmergepro.R
import com.nextgenfix.netmergepro.model.LoadBalancingMode
import com.nextgenfix.netmergepro.model.NetworkType
import com.nextgenfix.netmergepro.model.SchedulingMode
import com.nextgenfix.netmergepro.model.ThemeMode
import com.nextgenfix.netmergepro.model.VpnEngineMetrics
import com.nextgenfix.netmergepro.model.VpnState
import com.nextgenfix.netmergepro.model.VpnStatus
import com.nextgenfix.netmergepro.ui.components.BrandLogoMark
import com.nextgenfix.netmergepro.ui.components.ConnectionStatusBadge
import com.nextgenfix.netmergepro.ui.components.SchedulingModeSelector
import com.nextgenfix.netmergepro.ui.components.titleRes
import com.nextgenfix.netmergepro.ui.components.labelRes
import com.nextgenfix.netmergepro.ui.components.NetworkInterfaceCard
import com.nextgenfix.netmergepro.ui.components.PhaseOneBanner
import com.nextgenfix.netmergepro.ui.components.PhaseOneNoticeDialog
import com.nextgenfix.netmergepro.ui.components.TrafficHeroCard
import com.nextgenfix.netmergepro.ui.theme.MetricTextStyles
import com.nextgenfix.netmergepro.ui.theme.NetMergeProTheme
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.Rule
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.minimumInteractiveComponentSize
import com.nextgenfix.netmergepro.model.ConnectionState
import com.nextgenfix.netmergepro.model.FailoverEvent
import com.nextgenfix.netmergepro.model.GoEngineStatus
import com.nextgenfix.netmergepro.model.NetworkHealthState
import com.nextgenfix.netmergepro.ui.theme.NetMergeTheme
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

@Composable
fun DashboardScreen(
    uiState: DashboardUiState,
    onStartMerging: () -> Unit,
    onStopMerging: () -> Unit,
    onDismissPhaseOneDialog: () -> Unit,
    onNetworkParticipationChanged: (NetworkType, Boolean) -> Unit,
    onLoadBalancingModeSelected: (LoadBalancingMode) -> Unit,
    onPriorityNetworkSelected: (NetworkType) -> Unit,
    onNavigateToSettings: () -> Unit,
    modifier: Modifier = Modifier,
    onUpstreamTypeSelected: (NetworkType?) -> Unit = {},
    onSchedulingModeSelected: (SchedulingMode) -> Unit = {},
    onNavigateToNetworks: () -> Unit = {},
    onNavigateToRules: () -> Unit = {},
    onNavigateToActiveConnections: () -> Unit = {},
    onNavigateToHistory: () -> Unit = {}
) {
    if (uiState.showPhaseOneDialog) {
        PhaseOneNoticeDialog(onDismiss = onDismissPhaseOneDialog)
    }

    val verticalSpacing = if (uiState.compactDashboard) 10.dp else 14.dp
    val activeConns = uiState.vpnEngineMetrics.activeTcpConnections +
        uiState.vpnEngineMetrics.activeUdpSessions
    val connectedIfaces = uiState.interfaces.filter {
        it.connectionState == ConnectionState.CONNECTED ||
            it.connectionState == ConnectionState.AVAILABLE
    }
    val degradedCount = connectedIfaces.count {
        it.healthState == NetworkHealthState.DEGRADED ||
            it.healthState == NetworkHealthState.UNHEALTHY
    }
    val healthyCount = (connectedIfaces.size - degradedCount).coerceAtLeast(0)

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 720.dp)
                .testTag("dashboard_list"),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = verticalSpacing),
            verticalArrangement = Arrangement.spacedBy(verticalSpacing)
        ) {
            item {
                DashboardHeader(
                    uiState = uiState,
                    onSettingsClick = onNavigateToSettings
                )
            }

            item {
                TrafficHeroCard(
                    summary = uiState.trafficSummary,
                    isLoadBalancingActive = uiState.vpnState.status == VpnStatus.CONNECTED
                )
            }

            item {
                QuickAccessRow(
                    onNavigateToNetworks = onNavigateToNetworks,
                    onNavigateToRules = onNavigateToRules,
                    onNavigateToActiveConnections = onNavigateToActiveConnections,
                    onNavigateToHistory = onNavigateToHistory
                )
            }

            item {
                VpnControlSection(
                    vpnState = uiState.vpnState,
                    engineMetrics = uiState.vpnEngineMetrics,
                    preferredUpstreamType = uiState.preferredUpstreamType,
                    onUpstreamTypeSelected = onUpstreamTypeSelected,
                    onStartClick = onStartMerging,
                    onStopClick = onStopMerging
                )
            }

            if (uiState.goEngineStatus.shouldDisplayCard) {
                item {
                    GoEngineStatusCard(status = uiState.goEngineStatus)
                }
            }

            item {
                HealthAndConnectionsStrip(
                    activeConnections = activeConns,
                    healthyCount = healthyCount,
                    degradedCount = degradedCount,
                    schedulingMode = uiState.schedulingMode
                )
            }

            if (!uiState.compactDashboard) {
                item {
                    PhaseOneBanner()
                }
            }

            item {
                SectionHeaderRow(
                    title = stringResource(id = R.string.section_network_interfaces),
                    trailing = stringResource(
                        id = R.string.traffic_active_default,
                        uiState.trafficSummary.activeNetworkCount,
                        uiState.trafficSummary.totalInterfaceCount
                    )
                )
            }

            items(
                items = uiState.interfaces,
                key = { it.type.storageKey }
            ) { networkStatus ->
                NetworkInterfaceCard(
                    status = networkStatus,
                    onParticipationChanged = { enabled ->
                        onNetworkParticipationChanged(networkStatus.type, enabled)
                    }
                )
            }

            item {
                Spacer(modifier = Modifier.height(4.dp))
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = stringResource(id = R.string.section_load_balancing),
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    Text(
                        text = stringResource(id = R.string.section_load_balancing_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            item {
                SchedulingModeSelector(
                    selectedMode = uiState.schedulingMode,
                    onModeSelected = onSchedulingModeSelected
                )
            }

            item {
                RecentFailoverEventsCard(
                    events = uiState.vpnEngineMetrics.failoverEvents
                )
            }

            item {
                Spacer(modifier = Modifier.height(12.dp))
            }
        }
    }
}

@Composable
private fun DashboardHeader(
    uiState: DashboardUiState,
    onSettingsClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        BrandLogoMark(size = 42.dp)
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = stringResource(id = R.string.app_name),
                    style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onBackground
                )
            }
            Spacer(modifier = Modifier.height(2.dp))
            ConnectionStatusBadge(
                state = uiState.trafficSummary.overallState
            )
        }
        IconButton(
            onClick = onSettingsClick,
            modifier = Modifier.testTag("dashboard_settings_button")
        ) {
            Icon(
                imageVector = Icons.Outlined.Settings,
                contentDescription = stringResource(id = R.string.cd_open_settings),
                tint = MaterialTheme.colorScheme.onSurface
            )
        }
    }
}

@Composable
private fun VpnControlSection(
    vpnState: VpnState,
    engineMetrics: VpnEngineMetrics,
    preferredUpstreamType: NetworkType?,
    onUpstreamTypeSelected: (NetworkType?) -> Unit,
    onStartClick: () -> Unit,
    onStopClick: () -> Unit
) {
    val colors = NetMergeTheme.colors
    val startEnabled = vpnState.status == VpnStatus.DISCONNECTED || vpnState.status == VpnStatus.ERROR
    val stopEnabled = vpnState.status == VpnStatus.STARTING || vpnState.status == VpnStatus.CONNECTED
    val showSpinner = vpnState.status == VpnStatus.STARTING ||
        vpnState.status == VpnStatus.STOPPING ||
        vpnState.status == VpnStatus.REQUESTING_PERMISSION

    val startButtonLabel = when (vpnState.status) {
        VpnStatus.REQUESTING_PERMISSION -> stringResource(id = R.string.vpn_btn_requesting)
        VpnStatus.STARTING -> stringResource(id = R.string.vpn_btn_starting)
        VpnStatus.CONNECTED -> stringResource(id = R.string.vpn_btn_connected)
        VpnStatus.STOPPING -> stringResource(id = R.string.vpn_btn_stopping)
        VpnStatus.DISCONNECTED,
        VpnStatus.ERROR -> stringResource(id = R.string.action_start_merging)
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("vpn_control_card"),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            1.dp,
            if (vpnState.status == VpnStatus.CONNECTED) colors.connected.copy(alpha = 0.55f)
            else if (vpnState.status == VpnStatus.ERROR) colors.disconnected.copy(alpha = 0.55f)
            else colors.cardBorder
        )
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.VpnKey,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.size(18.dp)
                    )
                    VpnStatusPill(status = vpnState.status)
                }
            }

            if (vpnState.status == VpnStatus.CONNECTED &&
                vpnState.sessionName != null &&
                vpnState.interfaceAddress != null
            ) {
                Text(
                    text = stringResource(
                        id = R.string.vpn_session_label,
                        vpnState.interfaceAddress,
                        vpnState.sessionName
                    ),
                    style = MetricTextStyles.AxisLabel,
                    color = colors.connected
                )
            }

            val boundUpstream = engineMetrics.selectedUpstream
            if (boundUpstream != null) {
                val typeLabel = stringResource(id = boundUpstream.networkType.labelRes)
                val ifaceLabel = boundUpstream.interfaceName ?: boundUpstream.networkId
                Text(
                    text = stringResource(id = R.string.vpn_upstream_bound, typeLabel, ifaceLabel),
                    style = MetricTextStyles.AxisLabel,
                    color = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.testTag("vpn_bound_upstream_text")
                )
                if (boundUpstream.usingFallbackDns) {
                    Text(
                        text = stringResource(id = R.string.vpn_fallback_dns_hint),
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.standby,
                        modifier = Modifier.testTag("vpn_fallback_dns_hint")
                    )
                }
            } else if (vpnState.status == VpnStatus.CONNECTED) {
                Text(
                    text = stringResource(id = R.string.vpn_upstream_none),
                    style = MetricTextStyles.AxisLabel,
                    color = colors.standby
                )
            }

            if (engineMetrics.isRunning ||
                engineMetrics.tunPacketsReceived > 0L ||
                engineMetrics.packetsReceived > 0L ||
                !engineMetrics.lastError.isNullOrBlank()
            ) {
                Column(
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                    modifier = Modifier.testTag("vpn_live_metrics_strip")
                ) {
                    Text(
                        text = stringResource(
                            id = R.string.vpn_metrics_rx_fwd_drop,
                            engineMetrics.tunPacketsReceived,
                            engineMetrics.packetsForwarded,
                            engineMetrics.packetsDropped
                        ),
                        style = MetricTextStyles.AxisLabel,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = stringResource(
                            id = R.string.vpn_metrics_tun_dns,
                            engineMetrics.packetsWrittenToTun,
                            engineMetrics.dnsQueriesSent,
                            engineMetrics.dnsResponsesReceived
                        ),
                        style = MetricTextStyles.AxisLabel,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = stringResource(
                            id = R.string.vpn_metrics_sessions,
                            engineMetrics.activeTcpConnections,
                            engineMetrics.activeUdpSessions,
                            engineMetrics.dnsRequestCount
                        ),
                        style = MetricTextStyles.AxisLabel,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = stringResource(
                            id = R.string.vpn_metrics_lb_summary,
                            stringResource(id = engineMetrics.schedulingMode.titleRes),
                            engineMetrics.activeUpstreamCount,
                            engineMetrics.totalSuccessfulConnections,
                            engineMetrics.totalFailedConnections
                        ),
                        style = MetricTextStyles.AxisLabel,
                        color = MaterialTheme.colorScheme.secondary
                    )
                    if (!engineMetrics.lastError.isNullOrBlank() && vpnState.errorMessage.isNullOrBlank()) {
                        Text(
                            text = engineMetrics.lastError,
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.disconnected,
                            modifier = Modifier.testTag("vpn_engine_last_error")
                        )
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = stringResource(id = R.string.vpn_upstream_label),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    val options: List<NetworkType?> = listOf(null) + NetworkType.entries
                    options.forEach { option ->
                        val selected = preferredUpstreamType == option
                        val label = if (option == null) {
                            stringResource(id = R.string.vpn_upstream_auto)
                        } else {
                            stringResource(id = option.labelRes)
                        }
                        FilterChip(
                            selected = selected,
                            onClick = { onUpstreamTypeSelected(option) },
                            label = {
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.labelSmall,
                                    maxLines = 1
                                )
                            },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                                selectedLabelColor = MaterialTheme.colorScheme.secondary
                            ),
                            modifier = Modifier.testTag(
                                "upstream_chip_${option?.storageKey ?: "auto"}"
                            )
                        )
                    }
                }
                if (vpnState.status == VpnStatus.CONNECTED) {
                    Text(
                        text = stringResource(id = R.string.vpn_upstream_switch_hint),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (!vpnState.errorMessage.isNullOrBlank()) {
                Text(
                    text = vpnState.errorMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.disconnected,
                    modifier = Modifier.testTag("vpn_error_message")
                )
            }

            if (vpnState.notificationPermissionDenied) {
                Text(
                    text = stringResource(id = R.string.vpn_notification_denied_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.standby
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Button(
                    onClick = onStartClick,
                    enabled = startEnabled,
                    shape = MaterialTheme.shapes.small,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (vpnState.status == VpnStatus.CONNECTED) {
                            colors.connected
                        } else {
                            MaterialTheme.colorScheme.primary
                        },
                        contentColor = MaterialTheme.colorScheme.onPrimary
                    ),
                    modifier = Modifier
                        .weight(1.45f)
                        .height(52.dp)
                        .testTag("start_merging_button")
                ) {
                    if (showSpinner && vpnState.status != VpnStatus.STOPPING) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.PlayArrow,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = startButtonLabel,
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 1
                    )
                }

                OutlinedButton(
                    onClick = onStopClick,
                    shape = MaterialTheme.shapes.small,
                    enabled = stopEnabled,
                    border = BorderStroke(
                        1.dp,
                        if (stopEnabled) colors.disconnected else colors.cardBorder
                    ),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = if (stopEnabled) {
                            colors.disconnected
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .height(52.dp)
                        .testTag("stop_merging_button")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Stop,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = stringResource(id = R.string.action_stop_merging),
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 1
                    )
                }
            }

            Text(
                text = stringResource(id = R.string.merge_control_subtitle),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun VpnStatusPill(status: VpnStatus) {
    val colors = NetMergeTheme.colors
    val dotColor: Color
    val containerColor: Color
    val textColor: Color
    val labelRes: Int

    when (status) {
        VpnStatus.CONNECTED -> {
            dotColor = colors.connected
            containerColor = colors.connectedContainer
            textColor = colors.connected
            labelRes = R.string.vpn_status_connected
        }
        VpnStatus.REQUESTING_PERMISSION -> {
            dotColor = colors.standby
            containerColor = colors.standbyContainer
            textColor = colors.standby
            labelRes = R.string.vpn_status_requesting_permission
        }
        VpnStatus.STARTING -> {
            dotColor = colors.standby
            containerColor = colors.standbyContainer
            textColor = colors.standby
            labelRes = R.string.vpn_status_starting
        }
        VpnStatus.STOPPING -> {
            dotColor = colors.standby
            containerColor = colors.standbyContainer
            textColor = colors.standby
            labelRes = R.string.vpn_status_stopping
        }
        VpnStatus.ERROR -> {
            dotColor = colors.disconnected
            containerColor = colors.disconnectedContainer
            textColor = colors.disconnected
            labelRes = R.string.vpn_status_error
        }
        VpnStatus.DISCONNECTED -> {
            dotColor = colors.unavailable
            containerColor = colors.unavailableContainer
            textColor = MaterialTheme.colorScheme.onSurfaceVariant
            labelRes = R.string.vpn_status_disconnected
        }
    }

    Surface(
        shape = RoundedCornerShape(8.dp),
        color = containerColor,
        modifier = Modifier.testTag("vpn_status_badge")
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(dotColor)
            )
            Text(
                text = stringResource(id = labelRes),
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                color = textColor,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun SectionHeaderRow(
    title: String,
    trailing: String
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onBackground
        )
        Text(
            text = trailing,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun QuickAccessRow(
    onNavigateToNetworks: () -> Unit,
    onNavigateToRules: () -> Unit,
    onNavigateToActiveConnections: () -> Unit,
    onNavigateToHistory: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = stringResource(id = R.string.dashboard_quick_access_title),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            AssistChip(
                onClick = onNavigateToNetworks,
                label = {
                    Text(
                        text = stringResource(id = R.string.dashboard_quick_networks),
                        maxLines = 1
                    )
                },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Rounded.Hub,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                },
                colors = AssistChipDefaults.assistChipColors(
                    leadingIconContentColor = MaterialTheme.colorScheme.secondary
                ),
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .heightIn(min = 48.dp)
                    .testTag("dashboard_quick_networks_chip")
            )
            AssistChip(
                onClick = onNavigateToRules,
                label = {
                    Text(
                        text = stringResource(id = R.string.dashboard_quick_rules),
                        maxLines = 1
                    )
                },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Rounded.Rule,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                },
                colors = AssistChipDefaults.assistChipColors(
                    leadingIconContentColor = MaterialTheme.colorScheme.secondary
                ),
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .heightIn(min = 48.dp)
                    .testTag("dashboard_quick_rules_chip")
            )
            AssistChip(
                onClick = onNavigateToActiveConnections,
                label = {
                    Text(
                        text = stringResource(id = R.string.dashboard_quick_active),
                        maxLines = 1
                    )
                },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Rounded.SwapHoriz,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                },
                colors = AssistChipDefaults.assistChipColors(
                    leadingIconContentColor = MaterialTheme.colorScheme.secondary
                ),
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .heightIn(min = 48.dp)
                    .testTag("dashboard_quick_active_chip")
            )
            AssistChip(
                onClick = onNavigateToHistory,
                label = {
                    Text(
                        text = stringResource(id = R.string.dashboard_quick_history),
                        maxLines = 1
                    )
                },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Rounded.History,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                },
                colors = AssistChipDefaults.assistChipColors(
                    leadingIconContentColor = MaterialTheme.colorScheme.secondary
                ),
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .heightIn(min = 48.dp)
                    .testTag("dashboard_quick_history_chip")
            )
        }
    }
}

@Composable
private fun HealthAndConnectionsStrip(
    activeConnections: Int,
    healthyCount: Int,
    degradedCount: Int,
    schedulingMode: SchedulingMode
) {
    val colors = NetMergeTheme.colors
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, colors.cardBorder),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("dashboard_health_strip")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = stringResource(
                        id = R.string.dashboard_active_conns_chip,
                        activeConnections
                    ),
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = stringResource(
                        id = R.string.dashboard_health_summary,
                        healthyCount,
                        degradedCount
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (degradedCount > 0) colors.standby else colors.connected
                )
            }
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.secondaryContainer
            ) {
                Text(
                    text = stringResource(id = schedulingMode.titleRes),
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
private fun RecentFailoverEventsCard(
    events: List<FailoverEvent>
) {
    val colors = NetMergeTheme.colors
    // NetworkHealthMonitor.failoverEvents() is already ordered newest-first.
    val latestEvents = events.take(3)
    val configuration = LocalConfiguration.current
    val locale = ConfigurationCompat.getLocales(configuration).get(0) ?: Locale.ROOT
    val timeFormatter = remember(locale) {
        DateTimeFormatter.ofPattern("HH:mm:ss", locale)
    }

    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, colors.cardBorder),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("dashboard_failover_events_card")
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.WarningAmber,
                    contentDescription = null,
                    tint = if (latestEvents.isEmpty()) MaterialTheme.colorScheme.onSurfaceVariant else colors.standby,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = stringResource(id = R.string.dashboard_recent_failovers),
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface
                )
            }

            if (latestEvents.isEmpty()) {
                Text(
                    text = stringResource(id = R.string.dashboard_no_failovers),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                latestEvents.forEachIndexed { index, event ->
                    val timeText = Instant.ofEpochMilli(event.timestampEpochMs)
                        .atZone(ZoneId.systemDefault())
                        .format(timeFormatter)
                    val networkLabel = stringResource(id = event.networkType.labelRes)
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "$networkLabel · ${event.fromState.name} → ${event.toState.name}",
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = if (event.toState == NetworkHealthState.HEALTHY) {
                                    colors.connected
                                } else {
                                    colors.standby
                                }
                            )
                            Text(
                                text = timeText,
                                style = MetricTextStyles.AxisLabel,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Text(
                            text = event.reason,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (index < latestEvents.lastIndex) {
                        HorizontalDivider(color = colors.cardBorder, thickness = 1.dp)
                    }
                }
            }
        }
    }
}

@Composable
private fun GoEngineStatusCard(status: GoEngineStatus) {
    val colors = NetMergeTheme.colors
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("go_engine_status_card"),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, colors.cardBorder)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(id = R.string.go_engine_status_title),
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface
                )
                if (status.fallbackToKotlin) {
                    Text(
                        text = stringResource(id = R.string.go_engine_fallback_badge),
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.standby
                    )
                }
            }
            Text(
                text = stringResource(id = R.string.go_engine_backend_label, status.activeBackendLabel),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            HorizontalDivider(color = colors.cardBorder, thickness = 1.dp)
            GoEngineStageRow(
                label = stringResource(id = R.string.go_engine_stage_native),
                active = status.nativeLibraryLoaded,
                activeText = stringResource(id = R.string.go_engine_value_yes),
                inactiveText = stringResource(id = R.string.go_engine_value_no)
            )
            GoEngineStageRow(
                label = stringResource(id = R.string.go_engine_stage_init),
                active = status.goEngineInitialized,
                activeText = stringResource(id = R.string.go_engine_value_yes),
                inactiveText = stringResource(id = R.string.go_engine_value_no)
            )
            GoEngineStageRow(
                label = stringResource(id = R.string.go_engine_stage_stack),
                active = status.packetStackInitialized,
                activeText = stringResource(id = R.string.go_engine_value_yes),
                inactiveText = stringResource(id = R.string.go_engine_value_no)
            )
            GoEngineStageRow(
                label = stringResource(id = R.string.go_engine_stage_fwd),
                active = status.packetForwardingActive,
                activeText = stringResource(id = R.string.go_engine_value_yes),
                inactiveText = stringResource(id = R.string.go_engine_value_inactive)
            )
            status.engineVersion?.takeIf { it.isNotBlank() }?.let { version ->
                Text(
                    text = stringResource(id = R.string.go_engine_version_label, version),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            status.lastError?.takeIf { it.isNotBlank() }?.let { err ->
                Text(
                    text = err,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
        }
    }
}

@Composable
private fun GoEngineStageRow(
    label: String,
    active: Boolean,
    activeText: String,
    inactiveText: String
) {
    val colors = NetMergeTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface
        )
        Text(
            text = if (active) activeText else inactiveText,
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
            color = if (active) colors.connected else MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun DashboardScreenDarkPreview() {
    NetMergeProTheme(themeMode = ThemeMode.DARK) {
        Surface(color = MaterialTheme.colorScheme.background) {
            DashboardScreen(
                uiState = DashboardUiState(),
                onStartMerging = {},
                onStopMerging = {},
                onDismissPhaseOneDialog = {},
                onNetworkParticipationChanged = { _, _ -> },
                onLoadBalancingModeSelected = {},
                onPriorityNetworkSelected = {},
                onNavigateToSettings = {}
            )
        }
    }
}

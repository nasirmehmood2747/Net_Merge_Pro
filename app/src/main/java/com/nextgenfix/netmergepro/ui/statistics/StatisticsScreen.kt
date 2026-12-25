package com.nextgenfix.netmergepro.ui.statistics

import android.graphics.drawable.Drawable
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nextgenfix.netmergepro.R
import com.nextgenfix.netmergepro.model.AnalyticsGranularity
import com.nextgenfix.netmergepro.model.AnalyticsRange
import com.nextgenfix.netmergepro.model.AnalyticsTab
import com.nextgenfix.netmergepro.model.UsageAlertConfig
import com.nextgenfix.netmergepro.ui.theme.NetMergeTheme
import java.time.LocalDate

@Composable
fun StatisticsScreen(
    uiState: StatisticsUiState,
    onSelectTab: (AnalyticsTab) -> Unit = {},
    onSelectRange: (AnalyticsRange) -> Unit = {},
    onSelectGranularity: (AnalyticsGranularity) -> Unit = {},
    onCustomRangeChanged: (LocalDate, LocalDate) -> Unit = { _, _ -> },
    onSaveUsageAlertConfig: (UsageAlertConfig) -> Unit = {},
    onClearHistory: () -> Unit = {},
    onClearAlertHistory: () -> Unit = {},
    onExportCsv: () -> Unit = {},
    onValidationError: (String) -> Unit = {},
    onClearBanner: () -> Unit = {},
    onRunDiagnostics: () -> Unit = {},
    loadAppIcon: (String) -> Drawable? = { null },
    modifier: Modifier = Modifier
) {
    val tabs = rememberTabs()

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentAlignment = Alignment.TopCenter
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 760.dp)
        ) {
            // Header + CSV Export action
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(id = R.string.stats_title),
                        style = MaterialTheme.typography.headlineMedium,
                        color = MaterialTheme.colorScheme.onBackground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = stringResource(id = R.string.stats_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                OutlinedButton(
                    onClick = onExportCsv,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("stats_export_csv_button")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Download,
                        contentDescription = stringResource(id = R.string.cd_export_csv),
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(text = stringResource(id = R.string.stats_export_csv))
                }
            }

            // Sub-tab navigation bar (6 sections)
            ScrollableTabRow(
                selectedTabIndex = tabs.indexOfFirst { it.first == uiState.selectedTab }.coerceAtLeast(0),
                containerColor = MaterialTheme.colorScheme.background,
                edgePadding = 12.dp,
                divider = {}
            ) {
                tabs.forEach { (tab, labelRes) ->
                    val selected = uiState.selectedTab == tab
                    Tab(
                        selected = selected,
                        onClick = { onSelectTab(tab) },
                        text = {
                            Text(
                                text = stringResource(id = labelRes),
                                maxLines = 1,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                            )
                        },
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("stats_tab_${tab.name.lowercase()}")
                    )
                }
            }

            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("statistics_list"),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // Transient feedback banner
                uiState.statusBanner?.let { msg ->
                    item(key = "status_banner") {
                        Surface(
                            shape = MaterialTheme.shapes.medium,
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary.copy(alpha = 0.4f)),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("stats_status_banner")
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = msg,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.weight(1f)
                                )
                                IconButton(
                                    onClick = onClearBanner,
                                    modifier = Modifier.testTag("stats_banner_dismiss")
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Close,
                                        contentDescription = stringResource(id = R.string.action_dismiss),
                                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                // Clear scope disclosure: VPN-forwarded traffic only
                item(key = "scope_banner") {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                        border = BorderStroke(1.dp, NetMergeTheme.colors.cardBorder),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("stats_scope_banner")
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.Top,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Info,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.secondary,
                                modifier = Modifier
                                    .size(18.dp)
                                    .padding(top = 1.dp)
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(id = R.string.stats_scope_banner_title),
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = stringResource(id = R.string.stats_scope_banner_body),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }

                item(key = "tab_${uiState.selectedTab.name}") {
                    when (uiState.selectedTab) {
                        AnalyticsTab.LIVE -> LiveAnalyticsSection(
                            uiState = uiState,
                            onRunDiagnostics = onRunDiagnostics
                        )
                        AnalyticsTab.NETWORKS -> NetworksAnalyticsSection(uiState = uiState)
                        AnalyticsTab.HISTORY -> HistoryAnalyticsSection(
                            uiState = uiState,
                            onSelectRange = onSelectRange,
                            onSelectGranularity = onSelectGranularity,
                            onCustomRangeChanged = onCustomRangeChanged,
                            onClearHistory = onClearHistory
                        )
                        AnalyticsTab.APPS -> AppsAnalyticsSection(
                            uiState = uiState,
                            loadIcon = loadAppIcon
                        )
                        AnalyticsTab.RELIABILITY -> ReliabilityAnalyticsSection(uiState = uiState)
                        AnalyticsTab.ALERTS -> AlertsAnalyticsSection(
                            uiState = uiState,
                            onSaveConfig = onSaveUsageAlertConfig,
                            onClearAlertHistory = onClearAlertHistory,
                            onValidationError = onValidationError
                        )
                    }
                }

                item(key = "bottom_spacer") {
                    Spacer(modifier = Modifier.height(16.dp))
                }
            }
        }
    }
}

private fun rememberTabs(): List<Pair<AnalyticsTab, Int>> = listOf(
    AnalyticsTab.LIVE to R.string.stats_tab_live,
    AnalyticsTab.NETWORKS to R.string.stats_tab_networks,
    AnalyticsTab.HISTORY to R.string.stats_tab_history,
    AnalyticsTab.APPS to R.string.stats_tab_apps,
    AnalyticsTab.RELIABILITY to R.string.stats_tab_reliability,
    AnalyticsTab.ALERTS to R.string.stats_tab_alerts
)

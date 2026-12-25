package com.nextgenfix.netmergepro.ui.settings

import android.os.Build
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.BatterySaver
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.Business
import androidx.compose.material.icons.rounded.CellTower
import androidx.compose.material.icons.rounded.ColorLens
import androidx.compose.material.icons.rounded.Dashboard
import androidx.compose.material.icons.rounded.DataUsage
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.PlayCircleOutline
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.SettingsEthernet
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.Tag
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Widgets
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.nextgenfix.netmergepro.R
import com.nextgenfix.netmergepro.model.DataWarningThreshold
import com.nextgenfix.netmergepro.model.FailoverSensitivity
import com.nextgenfix.netmergepro.model.LogLevel
import com.nextgenfix.netmergepro.model.MonitoringInterval
import com.nextgenfix.netmergepro.model.NetMergePreferences
import com.nextgenfix.netmergepro.model.NetworkType
import com.nextgenfix.netmergepro.model.RetentionDays
import com.nextgenfix.netmergepro.model.SchedulingMode
import com.nextgenfix.netmergepro.model.ThemeMode
import com.nextgenfix.netmergepro.ui.components.SelectionOptionDialog
import com.nextgenfix.netmergepro.ui.components.SettingsCardContainer
import com.nextgenfix.netmergepro.ui.components.SettingsInfoRow
import com.nextgenfix.netmergepro.ui.components.SettingsSectionHeader
import com.nextgenfix.netmergepro.ui.components.SettingsSelectionRow
import com.nextgenfix.netmergepro.ui.components.SettingsSwitchRow
import com.nextgenfix.netmergepro.ui.components.labelRes
import com.nextgenfix.netmergepro.ui.components.titleRes
import com.nextgenfix.netmergepro.ui.theme.NetMergeProTheme
import com.nextgenfix.netmergepro.ui.theme.NetMergeTheme

@Composable
fun SettingsScreen(
    preferences: NetMergePreferences,
    onThemeModeSelected: (ThemeMode) -> Unit,
    onNetworkEnabledChanged: (NetworkType, Boolean) -> Unit,
    onMonitoringIntervalSelected: (MonitoringInterval) -> Unit,
    onDataWarningThresholdSelected: (DataWarningThreshold) -> Unit,
    onBatterySaverChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    onNetworkWeightChanged: (NetworkType, Int) -> Unit = { _, _ -> },
    onNetworkPriorityChanged: (NetworkType, Int) -> Unit = { _, _ -> },
    onDynamicColorChanged: (Boolean) -> Unit = {},
    onCompactDashboardChanged: (Boolean) -> Unit = {},
    onReplayOnboarding: () -> Unit = {},
    onSchedulingModeSelected: (SchedulingMode) -> Unit = {},
    onFailoverSensitivitySelected: (FailoverSensitivity) -> Unit = {},
    onAutoReconnectChanged: (Boolean) -> Unit = {},
    onNotificationsEnabledChanged: (Boolean) -> Unit = {},
    onShowTrafficInNotificationChanged: (Boolean) -> Unit = {},
    onCustomDnsSaved: (String) -> Boolean = { true },
    onStatsRetentionSelected: (RetentionDays) -> Unit = {},
    onLogLevelSelected: (LogLevel) -> Unit = {},
    onOpenDataAlerts: () -> Unit = {},
    onOpenPrivacyAndSupport: () -> Unit = {}
) {
    val colors = NetMergeTheme.colors

    var showThemeDialog by rememberSaveable { mutableStateOf(false) }
    var showSchedulingDialog by rememberSaveable { mutableStateOf(false) }
    var showFailoverDialog by rememberSaveable { mutableStateOf(false) }
    var showIntervalDialog by rememberSaveable { mutableStateOf(false) }
    var showDataWarningDialog by rememberSaveable { mutableStateOf(false) }
    var showRetentionDialog by rememberSaveable { mutableStateOf(false) }
    var showLogLevelDialog by rememberSaveable { mutableStateOf(false) }
    var showDnsDialog by rememberSaveable { mutableStateOf(false) }
    var showAboutDialog by rememberSaveable { mutableStateOf(false) }

    if (showThemeDialog) {
        SelectionOptionDialog(
            title = stringResource(id = R.string.settings_theme_title),
            options = ThemeMode.entries,
            selectedOption = preferences.themeMode,
            labelProvider = { stringResource(id = it.labelRes) },
            onOptionSelected = onThemeModeSelected,
            onDismiss = { showThemeDialog = false }
        )
    }

    if (showSchedulingDialog) {
        SelectionOptionDialog(
            title = stringResource(id = R.string.settings_scheduling_mode_title),
            options = SchedulingMode.entries,
            selectedOption = preferences.schedulingMode,
            labelProvider = { stringResource(id = it.titleRes) },
            onOptionSelected = onSchedulingModeSelected,
            onDismiss = { showSchedulingDialog = false }
        )
    }

    if (showFailoverDialog) {
        SelectionOptionDialog(
            title = stringResource(id = R.string.settings_failover_title),
            options = FailoverSensitivity.entries,
            selectedOption = preferences.failoverSensitivity,
            labelProvider = { stringResource(id = it.labelRes) },
            onOptionSelected = onFailoverSensitivitySelected,
            onDismiss = { showFailoverDialog = false }
        )
    }

    if (showIntervalDialog) {
        SelectionOptionDialog(
            title = stringResource(id = R.string.settings_interval_title),
            options = MonitoringInterval.entries,
            selectedOption = preferences.monitoringInterval,
            labelProvider = { stringResource(id = it.labelRes) },
            onOptionSelected = onMonitoringIntervalSelected,
            onDismiss = { showIntervalDialog = false }
        )
    }

    if (showDataWarningDialog) {
        SelectionOptionDialog(
            title = stringResource(id = R.string.settings_data_warning_title),
            options = DataWarningThreshold.entries,
            selectedOption = preferences.dataWarningThreshold,
            labelProvider = { stringResource(id = it.labelRes) },
            onOptionSelected = onDataWarningThresholdSelected,
            onDismiss = { showDataWarningDialog = false }
        )
    }

    if (showRetentionDialog) {
        SelectionOptionDialog(
            title = stringResource(id = R.string.settings_retention_title),
            options = RetentionDays.entries,
            selectedOption = preferences.statsRetentionDays,
            labelProvider = { stringResource(id = it.labelRes) },
            onOptionSelected = onStatsRetentionSelected,
            onDismiss = { showRetentionDialog = false }
        )
    }

    if (showLogLevelDialog) {
        SelectionOptionDialog(
            title = stringResource(id = R.string.settings_log_level_title),
            options = LogLevel.entries,
            selectedOption = preferences.logLevel,
            labelProvider = { stringResource(id = it.labelRes) },
            onOptionSelected = onLogLevelSelected,
            onDismiss = { showLogLevelDialog = false }
        )
    }

    if (showDnsDialog) {
        var dnsInput by remember(preferences.customDnsPrimary) { mutableStateOf(preferences.customDnsPrimary) }
        var dnsError by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { showDnsDialog = false },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text(stringResource(id = R.string.settings_custom_dns_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(id = R.string.settings_custom_dns_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = dnsInput,
                        onValueChange = {
                            dnsInput = it
                            dnsError = false
                        },
                        placeholder = { Text(stringResource(id = R.string.settings_custom_dns_hint)) },
                        isError = dnsError,
                        supportingText = if (dnsError) {
                            { Text(stringResource(id = R.string.settings_custom_dns_invalid)) }
                        } else null,
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("settings_dns_input")
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (onCustomDnsSaved(dnsInput)) {
                            showDnsDialog = false
                        } else {
                            dnsError = true
                        }
                    },
                    modifier = Modifier.testTag("settings_dns_save_button")
                ) {
                    Text(stringResource(id = R.string.traffic_save))
                }
            },
            dismissButton = {
                TextButton(onClick = { showDnsDialog = false }) {
                    Text(stringResource(id = R.string.traffic_rule_cancel))
                }
            }
        )
    }

    if (showAboutDialog) {
        AlertDialog(
            onDismissRequest = { showAboutDialog = false },
            containerColor = MaterialTheme.colorScheme.surface,
            title = {
                Text(
                    text = stringResource(id = R.string.settings_about_dialog_title),
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
            },
            text = {
                Text(
                    text = stringResource(id = R.string.settings_about_dialog_body),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            },
            confirmButton = {
                TextButton(onClick = { showAboutDialog = false }) {
                    Text(text = stringResource(id = R.string.action_close))
                }
            }
        )
    }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 720.dp)
                .testTag("settings_list"),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = stringResource(id = R.string.settings_title),
                        style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    Text(
                        text = stringResource(id = R.string.settings_subtitle),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // 1. General
            item {
                SettingsSectionHeader(title = stringResource(id = R.string.settings_section_general))
                SettingsCardContainer {
                    SettingsSelectionRow(
                        icon = Icons.Rounded.Palette,
                        title = stringResource(id = R.string.settings_theme_title),
                        selectedValueLabel = stringResource(id = preferences.themeMode.labelRes),
                        onClick = { showThemeDialog = true },
                        testTag = "settings_theme_row"
                    )
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        HorizontalDivider(color = colors.cardBorder.copy(alpha = 0.7f))
                        SettingsSwitchRow(
                            icon = Icons.Rounded.ColorLens,
                            title = stringResource(id = R.string.settings_dynamic_color_title),
                            subtitle = stringResource(id = R.string.settings_dynamic_color_desc),
                            checked = preferences.dynamicColorEnabled,
                            onCheckedChange = onDynamicColorChanged,
                            testTag = "settings_dynamic_color_switch"
                        )
                    }
                    HorizontalDivider(color = colors.cardBorder.copy(alpha = 0.7f))
                    SettingsInfoRow(
                        icon = Icons.Rounded.Language,
                        title = stringResource(id = R.string.settings_language_title),
                        value = stringResource(id = R.string.settings_language_value)
                    )
                    HorizontalDivider(color = colors.cardBorder.copy(alpha = 0.7f))
                    SettingsSwitchRow(
                        icon = Icons.Rounded.Dashboard,
                        title = stringResource(id = R.string.settings_compact_dashboard_title),
                        subtitle = stringResource(id = R.string.settings_compact_dashboard_desc),
                        checked = preferences.compactDashboard,
                        onCheckedChange = onCompactDashboardChanged,
                        testTag = "settings_compact_dashboard_switch"
                    )
                    HorizontalDivider(color = colors.cardBorder.copy(alpha = 0.7f))
                    SettingsSelectionRow(
                        icon = Icons.Rounded.PlayCircleOutline,
                        title = stringResource(id = R.string.settings_replay_onboarding_title),
                        subtitle = stringResource(id = R.string.settings_replay_onboarding_desc),
                        selectedValueLabel = "Open",
                        onClick = onReplayOnboarding,
                        testTag = "settings_replay_onboarding_row"
                    )
                }
            }

            // 2. Network Preferences
            item {
                SettingsSectionHeader(title = stringResource(id = R.string.settings_section_networks))
                SettingsCardContainer {
                    SettingsSwitchRow(
                        icon = Icons.Rounded.Wifi,
                        title = stringResource(id = R.string.settings_wifi_title),
                        subtitle = stringResource(id = R.string.settings_wifi_desc),
                        checked = preferences.wifiEnabled,
                        onCheckedChange = { onNetworkEnabledChanged(NetworkType.WIFI, it) },
                        testTag = "settings_wifi_switch"
                    )
                    HorizontalDivider(color = colors.cardBorder.copy(alpha = 0.7f))
                    SettingsSwitchRow(
                        icon = Icons.Rounded.CellTower,
                        title = stringResource(id = R.string.settings_mobile_title),
                        subtitle = stringResource(id = R.string.settings_mobile_desc),
                        checked = preferences.mobileEnabled,
                        onCheckedChange = { onNetworkEnabledChanged(NetworkType.MOBILE, it) },
                        testTag = "settings_mobile_switch"
                    )
                    HorizontalDivider(color = colors.cardBorder.copy(alpha = 0.7f))
                    SettingsSwitchRow(
                        icon = Icons.Rounded.SettingsEthernet,
                        title = stringResource(id = R.string.settings_ethernet_title),
                        subtitle = stringResource(id = R.string.settings_ethernet_desc),
                        checked = preferences.ethernetEnabled,
                        onCheckedChange = { onNetworkEnabledChanged(NetworkType.ETHERNET, it) },
                        testTag = "settings_ethernet_switch"
                    )
                    HorizontalDivider(color = colors.cardBorder.copy(alpha = 0.7f))
                    SettingsSelectionRow(
                        icon = Icons.Rounded.SwapHoriz,
                        title = stringResource(id = R.string.settings_scheduling_mode_title),
                        subtitle = stringResource(id = R.string.settings_scheduling_mode_desc),
                        selectedValueLabel = stringResource(id = preferences.schedulingMode.titleRes),
                        onClick = { showSchedulingDialog = true },
                        testTag = "settings_scheduling_row"
                    )
                    HorizontalDivider(color = colors.cardBorder.copy(alpha = 0.7f))
                    SettingsSelectionRow(
                        icon = Icons.Rounded.Tune,
                        title = stringResource(id = R.string.settings_failover_title),
                        subtitle = stringResource(id = R.string.settings_failover_desc),
                        selectedValueLabel = stringResource(id = preferences.failoverSensitivity.labelRes),
                        onClick = { showFailoverDialog = true },
                        testTag = "settings_failover_row"
                    )
                }
            }

            // Weights & Priority
            item {
                SettingsSectionHeader(title = stringResource(id = R.string.settings_section_weights))
                SettingsCardContainer {
                    NetworkType.entries.forEachIndexed { index, type ->
                        val weight = preferences.weightFor(type)
                        val priority = preferences.priorityFor(type)
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = stringResource(id = type.labelRes),
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    Text(
                                        text = stringResource(id = R.string.settings_weight_row_desc, weight, priority),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    IconButton(
                                        onClick = { onNetworkPriorityChanged(type, (priority - 1).coerceAtLeast(0)) },
                                        enabled = priority > 0,
                                        modifier = Modifier.testTag("settings_priority_dec_${type.storageKey}")
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Remove,
                                            contentDescription = "Raise ${type.name} priority"
                                        )
                                    }
                                    Text(
                                        text = "P$priority",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.secondary
                                    )
                                    IconButton(
                                        onClick = { onNetworkPriorityChanged(type, (priority + 1).coerceAtMost(10)) },
                                        enabled = priority < 10,
                                        modifier = Modifier.testTag("settings_priority_inc_${type.storageKey}")
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Add,
                                            contentDescription = "Lower ${type.name} priority"
                                        )
                                    }
                                }
                            }
                            Slider(
                                value = weight.toFloat(),
                                onValueChange = { onNetworkWeightChanged(type, it.toInt().coerceIn(NetMergePreferences.MIN_WEIGHT, NetMergePreferences.MAX_WEIGHT)) },
                                valueRange = NetMergePreferences.MIN_WEIGHT.toFloat()..NetMergePreferences.MAX_WEIGHT.toFloat(),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("settings_weight_slider_${type.storageKey}")
                            )
                        }
                        if (index < NetworkType.entries.lastIndex) {
                            HorizontalDivider(color = colors.cardBorder.copy(alpha = 0.7f))
                        }
                    }
                }
            }

            // 3. VPN & Notifications
            item {
                SettingsSectionHeader(title = stringResource(id = R.string.settings_section_vpn))
                SettingsCardContainer {
                    SettingsSwitchRow(
                        icon = Icons.Rounded.Sync,
                        title = stringResource(id = R.string.settings_auto_reconnect_title),
                        subtitle = stringResource(id = R.string.settings_auto_reconnect_desc),
                        checked = preferences.autoReconnectEnabled,
                        onCheckedChange = onAutoReconnectChanged,
                        testTag = "settings_auto_reconnect_switch"
                    )
                    HorizontalDivider(color = colors.cardBorder.copy(alpha = 0.7f))
                    SettingsSwitchRow(
                        icon = Icons.Rounded.Notifications,
                        title = stringResource(id = R.string.settings_notifications_title),
                        subtitle = stringResource(id = R.string.settings_notifications_desc),
                        checked = preferences.notificationsEnabled,
                        onCheckedChange = onNotificationsEnabledChanged,
                        testTag = "settings_notifications_switch"
                    )
                    HorizontalDivider(color = colors.cardBorder.copy(alpha = 0.7f))
                    SettingsSwitchRow(
                        icon = Icons.Rounded.Speed,
                        title = stringResource(id = R.string.settings_notif_traffic_title),
                        subtitle = stringResource(id = R.string.settings_notif_traffic_desc),
                        checked = preferences.showTrafficInNotification,
                        onCheckedChange = onShowTrafficInNotificationChanged,
                        testTag = "settings_notif_traffic_switch"
                    )
                    HorizontalDivider(color = colors.cardBorder.copy(alpha = 0.7f))
                    SettingsSelectionRow(
                        icon = Icons.Rounded.Dns,
                        title = stringResource(id = R.string.settings_custom_dns_title),
                        subtitle = stringResource(id = R.string.settings_custom_dns_desc),
                        selectedValueLabel = preferences.customDnsPrimary.ifBlank { "Default" },
                        onClick = { showDnsDialog = true },
                        testTag = "settings_dns_row"
                    )
                    HorizontalDivider(color = colors.cardBorder.copy(alpha = 0.7f))
                    SettingsInfoRow(
                        icon = Icons.Rounded.Widgets,
                        title = stringResource(id = R.string.settings_qs_tile_title),
                        value = "Manual add"
                    )
                    Text(
                        text = stringResource(id = R.string.settings_qs_tile_desc),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp)
                    )
                }
            }

            // 4. Performance & Diagnostics
            item {
                SettingsSectionHeader(title = stringResource(id = R.string.settings_section_performance))
                SettingsCardContainer {
                    SettingsSelectionRow(
                        icon = Icons.Rounded.Speed,
                        title = stringResource(id = R.string.settings_interval_title),
                        subtitle = stringResource(id = R.string.settings_interval_desc),
                        selectedValueLabel = stringResource(id = preferences.monitoringInterval.labelRes),
                        onClick = { showIntervalDialog = true },
                        testTag = "settings_interval_row"
                    )
                    HorizontalDivider(color = colors.cardBorder.copy(alpha = 0.7f))
                    SettingsSwitchRow(
                        icon = Icons.Rounded.BatterySaver,
                        title = stringResource(id = R.string.settings_battery_title),
                        subtitle = stringResource(id = R.string.settings_battery_desc),
                        checked = preferences.batterySaverEnabled,
                        onCheckedChange = onBatterySaverChanged,
                        testTag = "settings_battery_switch"
                    )
                    HorizontalDivider(color = colors.cardBorder.copy(alpha = 0.7f))
                    SettingsSelectionRow(
                        icon = Icons.Rounded.History,
                        title = stringResource(id = R.string.settings_retention_title),
                        subtitle = stringResource(id = R.string.settings_retention_desc),
                        selectedValueLabel = stringResource(id = preferences.statsRetentionDays.labelRes),
                        onClick = { showRetentionDialog = true },
                        testTag = "settings_retention_row"
                    )
                    HorizontalDivider(color = colors.cardBorder.copy(alpha = 0.7f))
                    SettingsSelectionRow(
                        icon = Icons.Rounded.BugReport,
                        title = stringResource(id = R.string.settings_log_level_title),
                        subtitle = stringResource(id = R.string.settings_log_level_desc),
                        selectedValueLabel = stringResource(id = preferences.logLevel.labelRes),
                        onClick = { showLogLevelDialog = true },
                        testTag = "settings_log_level_row"
                    )
                }
            }

            // 5. Data Usage & Alerts
            item {
                SettingsSectionHeader(title = stringResource(id = R.string.settings_section_data_usage))
                SettingsCardContainer {
                    SettingsSelectionRow(
                        icon = Icons.Rounded.DataUsage,
                        title = stringResource(id = R.string.settings_data_warning_title),
                        subtitle = stringResource(id = R.string.settings_data_warning_desc),
                        selectedValueLabel = stringResource(id = preferences.dataWarningThreshold.labelRes),
                        onClick = { showDataWarningDialog = true },
                        testTag = "settings_data_warning_row"
                    )
                    HorizontalDivider(color = colors.cardBorder.copy(alpha = 0.7f))
                    SettingsSelectionRow(
                        icon = Icons.Rounded.Notifications,
                        title = stringResource(id = R.string.settings_manage_limits_title),
                        subtitle = stringResource(id = R.string.settings_manage_limits_desc),
                        selectedValueLabel = "Alerts",
                        onClick = onOpenDataAlerts,
                        testTag = "settings_manage_limits_row"
                    )
                }
            }

            // 6. Privacy, Support & About
            item {
                SettingsSectionHeader(title = stringResource(id = R.string.settings_section_about))
                SettingsCardContainer {
                    SettingsSelectionRow(
                        icon = Icons.Rounded.Security,
                        title = stringResource(id = R.string.settings_privacy_row_title),
                        subtitle = stringResource(id = R.string.settings_privacy_row_desc),
                        selectedValueLabel = "Open",
                        onClick = onOpenPrivacyAndSupport,
                        testTag = "settings_privacy_support_row"
                    )
                    HorizontalDivider(color = colors.cardBorder.copy(alpha = 0.7f))
                    SettingsSelectionRow(
                        icon = Icons.Rounded.Info,
                        title = stringResource(id = R.string.settings_about_title),
                        subtitle = stringResource(id = R.string.settings_about_desc),
                        selectedValueLabel = stringResource(id = R.string.app_name),
                        onClick = { showAboutDialog = true },
                        testTag = "settings_about_row"
                    )
                    HorizontalDivider(color = colors.cardBorder.copy(alpha = 0.7f))
                    SettingsInfoRow(
                        icon = Icons.Rounded.Tag,
                        title = stringResource(id = R.string.settings_version_title),
                        value = stringResource(id = R.string.app_version_label)
                    )
                    HorizontalDivider(color = colors.cardBorder.copy(alpha = 0.7f))
                    SettingsInfoRow(
                        icon = Icons.Rounded.Tune,
                        title = stringResource(id = R.string.settings_stage_title),
                        value = stringResource(id = R.string.app_build_stage)
                    )
                    HorizontalDivider(color = colors.cardBorder.copy(alpha = 0.7f))
                    SettingsInfoRow(
                        icon = Icons.Rounded.PhoneAndroid,
                        title = stringResource(id = R.string.settings_min_sdk_title),
                        value = stringResource(id = R.string.settings_min_sdk_value)
                    )
                    HorizontalDivider(color = colors.cardBorder.copy(alpha = 0.7f))
                    SettingsInfoRow(
                        icon = Icons.Rounded.Business,
                        title = stringResource(id = R.string.settings_developer_title),
                        value = stringResource(id = R.string.brand_developer)
                    )
                }
            }

            item {
                Spacer(modifier = Modifier.height(12.dp))
            }
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun SettingsScreenPreview() {
    NetMergeProTheme(themeMode = ThemeMode.DARK) {
        Surface(color = MaterialTheme.colorScheme.background) {
            SettingsScreen(
                preferences = NetMergePreferences(),
                onThemeModeSelected = {},
                onNetworkEnabledChanged = { _, _ -> },
                onMonitoringIntervalSelected = {},
                onDataWarningThresholdSelected = {},
                onBatterySaverChanged = {}
            )
        }
    }
}

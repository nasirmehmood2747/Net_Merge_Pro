package com.nextgenfix.netmergepro.ui.traffic

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nextgenfix.netmergepro.R
import com.nextgenfix.netmergepro.model.ActiveConnectionInfo
import com.nextgenfix.netmergepro.model.BandwidthLimitSpec
import com.nextgenfix.netmergepro.model.BandwidthLimitUnit
import com.nextgenfix.netmergepro.model.ConnectionHistoryEntry
import com.nextgenfix.netmergepro.model.ConnectionResult
import com.nextgenfix.netmergepro.model.NetworkType
import com.nextgenfix.netmergepro.model.TrafficCategory
import com.nextgenfix.netmergepro.model.TrafficPriority
import com.nextgenfix.netmergepro.model.TrafficProtocolFilter
import com.nextgenfix.netmergepro.model.TrafficRule
import com.nextgenfix.netmergepro.ui.components.MetricFormatter
import com.nextgenfix.netmergepro.ui.components.labelRes
import com.nextgenfix.netmergepro.ui.theme.NetMergeTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun TrafficControlScreen(
    uiState: TrafficControlUiState,
    onSelectTab: (TrafficControlTab) -> Unit,
    onOpenCreateRule: () -> Unit,
    onOpenEditRule: (TrafficRule) -> Unit,
    onDismissRuleEditor: () -> Unit,
    onSaveRule: (TrafficRule) -> Unit,
    onDeleteRule: (String) -> Unit,
    onToggleRuleEnabled: (String, Boolean) -> Unit,
    onMoveRuleUp: (String) -> Unit,
    onMoveRuleDown: (String) -> Unit,
    onSetCategoryPriority: (TrafficCategory, TrafficPriority) -> Unit,
    onSetCategoryBandwidthLimit: (TrafficCategory, BandwidthLimitSpec) -> Unit,
    onSetGlobalBandwidthLimit: (BandwidthLimitSpec) -> Unit,
    onRemoveAppOverride: (String) -> Unit,
    onActiveProtocolChanged: (TrafficProtocolFilter) -> Unit,
    onActiveNetworkChanged: (NetworkType?) -> Unit,
    onActiveQueryChanged: (String) -> Unit,
    onCloseActiveConnection: (String) -> Unit,
    onHistoryProtocolChanged: (TrafficProtocolFilter) -> Unit,
    onHistoryNetworkChanged: (NetworkType?) -> Unit,
    onHistoryResultChanged: (ConnectionResult?) -> Unit,
    onHistoryQueryChanged: (String) -> Unit,
    onClearHistory: () -> Unit,
    onClearBanner: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (uiState.showRuleEditor) {
        RuleEditorDialog(
            initialRule = uiState.editingRule,
            onSave = onSaveRule,
            onDelete = if (uiState.editingRule != null) onDeleteRule else null,
            onDismiss = onDismissRuleEditor
        )
    }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 840.dp),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = stringResource(id = R.string.traffic_title),
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = stringResource(id = R.string.traffic_subtitle),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            item {
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    TrafficControlTab.entries.forEachIndexed { index, tab ->
                        val labelRes = when (tab) {
                            TrafficControlTab.RULES -> R.string.traffic_tab_rules
                            TrafficControlTab.PRIORITIES -> R.string.traffic_tab_priorities
                            TrafficControlTab.ACTIVE -> R.string.traffic_tab_active
                            TrafficControlTab.HISTORY -> R.string.traffic_tab_history
                        }
                        SegmentedButton(
                            selected = uiState.selectedTab == tab,
                            onClick = { onSelectTab(tab) },
                            shape = SegmentedButtonDefaults.itemShape(
                                index = index,
                                count = TrafficControlTab.entries.size
                            ),
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("traffic_tab_${tab.name.lowercase(Locale.US)}")
                        ) {
                            Text(
                                text = stringResource(id = labelRes),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.labelLarge
                            )
                        }
                    }
                }
            }

            uiState.statusBanner?.let { banner ->
                item {
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = banner,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.weight(1f)
                            )
                            IconButton(
                                onClick = onClearBanner,
                                modifier = Modifier.testTag("traffic_banner_close")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = stringResource(id = R.string.action_close),
                                    tint = MaterialTheme.colorScheme.onSecondaryContainer
                                )
                            }
                        }
                    }
                }
            }

            when (uiState.selectedTab) {
                TrafficControlTab.RULES -> {
                    item {
                        InfoNoteCard(text = stringResource(id = R.string.traffic_precedence_note))
                    }
                    item {
                        InfoNoteCard(text = stringResource(id = R.string.traffic_https_note))
                    }
                    item {
                        Button(
                            onClick = onOpenCreateRule,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .testTag("traffic_add_rule_button")
                        ) {
                            Icon(imageVector = Icons.Rounded.Add, contentDescription = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(id = R.string.traffic_rule_add))
                        }
                    }
                    if (uiState.rulesConfig.rules.isEmpty()) {
                        item {
                            EmptyStateCard(
                                title = stringResource(id = R.string.traffic_rules_empty_title),
                                body = stringResource(id = R.string.traffic_rules_empty_body)
                            )
                        }
                    } else {
                        itemsIndexed(
                            items = uiState.rulesConfig.rules,
                            key = { _, rule -> rule.id }
                        ) { index, rule ->
                            RuleCard(
                                rule = rule,
                                orderNumber = index + 1,
                                canMoveUp = index > 0,
                                canMoveDown = index < uiState.rulesConfig.rules.lastIndex,
                                onToggleEnabled = { onToggleRuleEnabled(rule.id, it) },
                                onMoveUp = { onMoveRuleUp(rule.id) },
                                onMoveDown = { onMoveRuleDown(rule.id) },
                                onEdit = { onOpenEditRule(rule) }
                            )
                        }
                    }
                }

                TrafficControlTab.PRIORITIES -> {
                    item {
                        BandwidthLimitEditorCard(
                            title = stringResource(id = R.string.traffic_global_limit_title),
                            subtitle = stringResource(id = R.string.traffic_global_limit_desc),
                            initialLimit = uiState.rulesConfig.globalBandwidthLimit,
                            testTagPrefix = "global_limit",
                            onApply = onSetGlobalBandwidthLimit
                        )
                    }
                    item {
                        Text(
                            text = stringResource(id = R.string.traffic_categories_title),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                    }
                    items(TrafficCategory.entries, key = { it.name }) { category ->
                        CategoryPolicyCard(
                            category = category,
                            priority = uiState.rulesConfig.categoryPriorities[category] ?: TrafficPriority.NORMAL,
                            bandwidthLimit = uiState.rulesConfig.categoryBandwidthLimits[category]
                                ?: BandwidthLimitSpec.UNLIMITED,
                            onPrioritySelected = { onSetCategoryPriority(category, it) },
                            onLimitApplied = { onSetCategoryBandwidthLimit(category, it) }
                        )
                    }
                    item {
                        Text(
                            text = stringResource(id = R.string.traffic_app_overrides_title),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                    }
                    val overridePackages = (
                        uiState.rulesConfig.appPriorities.keys +
                            uiState.rulesConfig.appBandwidthLimits.keys
                        ).sorted()
                    if (overridePackages.isEmpty()) {
                        item {
                            EmptyStateCard(
                                title = stringResource(id = R.string.traffic_app_overrides_title),
                                body = stringResource(id = R.string.traffic_app_overrides_empty)
                            )
                        }
                    } else {
                        items(overridePackages, key = { "ovr:$it" }) { pkg ->
                            val prio = uiState.rulesConfig.appPriorities[pkg]
                            val lim = uiState.rulesConfig.appBandwidthLimits[pkg] ?: BandwidthLimitSpec.UNLIMITED
                            AppOverrideSummaryCard(
                                packageName = pkg,
                                priority = prio,
                                limit = lim,
                                onRemove = { onRemoveAppOverride(pkg) }
                            )
                        }
                    }
                }

                TrafficControlTab.ACTIVE -> {
                    item {
                        ActiveFilterBar(
                            filters = uiState.filters,
                            totalCount = uiState.filteredActiveConnections.size,
                            onProtocolChanged = onActiveProtocolChanged,
                            onNetworkChanged = onActiveNetworkChanged,
                            onQueryChanged = onActiveQueryChanged
                        )
                    }
                    if (uiState.filteredActiveConnections.isEmpty()) {
                        item {
                            EmptyStateCard(
                                title = stringResource(id = R.string.traffic_active_empty_title),
                                body = stringResource(id = R.string.traffic_active_empty_body)
                            )
                        }
                    } else {
                        items(
                            items = uiState.filteredActiveConnections,
                            key = { it.sessionId }
                        ) { conn ->
                            ActiveConnectionCard(
                                info = conn,
                                onClose = { onCloseActiveConnection(conn.sessionId) }
                            )
                        }
                    }
                }

                TrafficControlTab.HISTORY -> {
                    item {
                        HistoryFilterBar(
                            filters = uiState.filters,
                            entryCount = uiState.historyEntries.size,
                            onProtocolChanged = onHistoryProtocolChanged,
                            onNetworkChanged = onHistoryNetworkChanged,
                            onResultChanged = onHistoryResultChanged,
                            onQueryChanged = onHistoryQueryChanged,
                            onClearHistory = onClearHistory
                        )
                    }
                    if (uiState.filteredHistoryEntries.isEmpty()) {
                        item {
                            EmptyStateCard(
                                title = stringResource(id = R.string.traffic_history_empty_title),
                                body = stringResource(id = R.string.traffic_history_empty_body)
                            )
                        }
                    } else {
                        items(
                            items = uiState.filteredHistoryEntries,
                            key = { "${it.id}-${it.endedAtEpochMs}" }
                        ) { entry ->
                            HistoryEntryCard(entry = entry)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun InfoNoteCard(text: String) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, NetMergeTheme.colors.cardBorder),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.Top
        ) {
            Icon(
                imageVector = Icons.Rounded.Info,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.size(18.dp)
            )
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun EmptyStateCard(title: String, body: String) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, NetMergeTheme.colors.cardBorder),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(text = title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(
                text = body,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun RuleCard(
    rule: TrafficRule,
    orderNumber: Int,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    onToggleEnabled: (Boolean) -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onEdit: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, NetMergeTheme.colors.cardBorder),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("rule_card_${rule.id}")
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text(
                            text = stringResource(id = R.string.traffic_rule_order_badge, orderNumber),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                    Text(
                        text = rule.name,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Switch(
                    checked = rule.enabled,
                    onCheckedChange = onToggleEnabled,
                    modifier = Modifier.testTag("rule_toggle_${rule.id}")
                )
            }

            val appText = rule.packageName ?: stringResource(id = R.string.traffic_rule_any_app)
            val destText = buildString {
                append(rule.destinationCidr ?: stringResource(id = R.string.traffic_rule_any_dest))
                rule.destinationPortRange?.let { append(":$it") }
            }
            Text(
                text = "${stringResource(id = rule.protocol.labelRes)} · $appText → $destText",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = "${stringResource(id = rule.networkPreference.labelRes)} · " +
                    "${stringResource(id = rule.priority.labelRes)} · " +
                    formatLimitSummary(rule.bandwidthLimit),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.secondary
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = onMoveUp,
                    enabled = canMoveUp,
                    modifier = Modifier.testTag("rule_up_${rule.id}")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ArrowUpward,
                        contentDescription = stringResource(id = R.string.cd_move_rule_up)
                    )
                }
                IconButton(
                    onClick = onMoveDown,
                    enabled = canMoveDown,
                    modifier = Modifier.testTag("rule_down_${rule.id}")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ArrowDownward,
                        contentDescription = stringResource(id = R.string.cd_move_rule_down)
                    )
                }
                IconButton(
                    onClick = onEdit,
                    modifier = Modifier.testTag("rule_edit_${rule.id}")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Edit,
                        contentDescription = stringResource(id = R.string.cd_edit_rule)
                    )
                }
            }
        }
    }
}

@Composable
private fun BandwidthLimitEditorCard(
    title: String,
    subtitle: String?,
    initialLimit: BandwidthLimitSpec,
    testTagPrefix: String,
    onApply: (BandwidthLimitSpec) -> Unit
) {
    var upText by remember(initialLimit) { mutableStateOf(initialLimit.uploadLimitValue?.toString().orEmpty()) }
    var downText by remember(initialLimit) { mutableStateOf(initialLimit.downloadLimitValue?.toString().orEmpty()) }
    var unit by remember(initialLimit) { mutableStateOf(initialLimit.unit) }

    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, NetMergeTheme.colors.cardBorder),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(text = title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = upText,
                    onValueChange = { upText = it },
                    label = { Text(stringResource(id = R.string.traffic_rule_upload_label)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier
                        .weight(1f)
                        .testTag("${testTagPrefix}_upload")
                )
                OutlinedTextField(
                    value = downText,
                    onValueChange = { downText = it },
                    label = { Text(stringResource(id = R.string.traffic_rule_download_label)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier
                        .weight(1f)
                        .testTag("${testTagPrefix}_download")
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    BandwidthLimitUnit.entries.forEach { option ->
                        FilterChip(
                            selected = unit == option,
                            onClick = { unit = option },
                            label = { Text(stringResource(id = option.labelRes)) },
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("${testTagPrefix}_unit_${option.storageKey}")
                        )
                    }
                }
                OutlinedButton(
                    onClick = {
                        onApply(
                            BandwidthLimitSpec(
                                uploadLimitValue = upText.trim().toIntOrNull()?.takeIf { it > 0 },
                                downloadLimitValue = downText.trim().toIntOrNull()?.takeIf { it > 0 },
                                unit = unit
                            )
                        )
                    },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("${testTagPrefix}_save")
                ) {
                    Text(stringResource(id = R.string.traffic_save))
                }
            }
        }
    }
}

@Composable
private fun CategoryPolicyCard(
    category: TrafficCategory,
    priority: TrafficPriority,
    bandwidthLimit: BandwidthLimitSpec,
    onPrioritySelected: (TrafficPriority) -> Unit,
    onLimitApplied: (BandwidthLimitSpec) -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, NetMergeTheme.colors.cardBorder),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = stringResource(id = category.labelRes),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                TrafficPriority.entries.forEach { prio ->
                    FilterChip(
                        selected = priority == prio,
                        onClick = { onPrioritySelected(prio) },
                        label = { Text(stringResource(id = prio.labelRes)) },
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("cat_${category.storageKey}_prio_${prio.storageKey}")
                    )
                }
            }
            if (category != TrafficCategory.DNS) {
                var capText by remember(bandwidthLimit) {
                    mutableStateOf(bandwidthLimit.downloadLimitValue?.toString().orEmpty())
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedTextField(
                        value = capText,
                        onValueChange = { capText = it },
                        label = { Text(stringResource(id = R.string.traffic_rule_download_label)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(
                        onClick = {
                            onLimitApplied(
                                BandwidthLimitSpec(
                                    uploadLimitValue = bandwidthLimit.uploadLimitValue,
                                    downloadLimitValue = capText.trim().toIntOrNull()?.takeIf { it > 0 },
                                    unit = bandwidthLimit.unit
                                )
                            )
                        },
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("cat_${category.storageKey}_cap_save")
                    ) {
                        Text(stringResource(id = R.string.traffic_save))
                    }
                }
            }
        }
    }
}

@Composable
private fun AppOverrideSummaryCard(
    packageName: String,
    priority: TrafficPriority?,
    limit: BandwidthLimitSpec,
    onRemove: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, NetMergeTheme.colors.cardBorder),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = packageName,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "${priority?.let { stringResource(id = it.labelRes) } ?: "-"} · ${formatLimitSummary(limit)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            IconButton(
                onClick = onRemove,
                modifier = Modifier.testTag("app_override_remove_$packageName")
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = stringResource(id = R.string.traffic_rule_delete)
                )
            }
        }
    }
}

@Composable
private fun ActiveFilterBar(
    filters: TrafficFilterState,
    totalCount: Int,
    onProtocolChanged: (TrafficProtocolFilter) -> Unit,
    onNetworkChanged: (NetworkType?) -> Unit,
    onQueryChanged: (String) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(id = R.string.traffic_active_count, totalCount),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
        }
        OutlinedTextField(
            value = filters.activeQuery,
            onValueChange = onQueryChanged,
            leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
            placeholder = { Text(stringResource(id = R.string.traffic_search_endpoint_hint)) },
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("active_search_input")
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            TrafficProtocolFilter.entries.forEach { proto ->
                FilterChip(
                    selected = filters.activeProtocol == proto,
                    onClick = { onProtocolChanged(proto) },
                    label = { Text(stringResource(id = proto.labelRes)) },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("active_proto_${proto.storageKey}")
                )
            }
            FilterChip(
                selected = filters.activeNetwork == null,
                onClick = { onNetworkChanged(null) },
                label = { Text(stringResource(id = R.string.traffic_filter_all)) },
                modifier = Modifier.heightIn(min = 48.dp)
            )
            NetworkType.entries.forEach { net ->
                FilterChip(
                    selected = filters.activeNetwork == net,
                    onClick = { onNetworkChanged(net) },
                    label = { Text(stringResource(id = net.labelRes)) },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("active_net_${net.storageKey}")
                )
            }
        }
    }
}

@Composable
private fun ActiveConnectionCard(
    info: ActiveConnectionInfo,
    onClose: () -> Unit
) {
    val durationSec = ((System.currentTimeMillis() - info.startedAtEpochMs) / 1000L).coerceAtLeast(0L)
    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, NetMergeTheme.colors.cardBorder),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("active_conn_${info.sessionId}")
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = info.appName ?: info.packageName ?: stringResource(id = R.string.traffic_active_app_unknown),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "${info.protocol} · ${info.localEndpoint} → ${info.remoteEndpoint}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (info.canClose) {
                    TextButton(
                        onClick = onClose,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("active_close_${info.sessionId}")
                    ) {
                        Text(
                            text = stringResource(id = R.string.traffic_active_close),
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
            Text(
                text = "${stringResource(id = info.networkType.labelRes)} · ${info.state} · " +
                    "${stringResource(id = info.priority.labelRes)} · ${MetricFormatter.formatDuration(durationSec)}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.secondary
            )
            val tx = MetricFormatter.formatBytes(info.bytesSent, "0 B")
            val rx = MetricFormatter.formatBytes(info.bytesReceived, "0 B")
            val ruleLabel = info.appliedRuleName?.let { " · $it" }.orEmpty()
            Text(
                text = "↑ $tx  ↓ $rx$ruleLabel",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun HistoryFilterBar(
    filters: TrafficFilterState,
    entryCount: Int,
    onProtocolChanged: (TrafficProtocolFilter) -> Unit,
    onNetworkChanged: (NetworkType?) -> Unit,
    onResultChanged: (ConnectionResult?) -> Unit,
    onQueryChanged: (String) -> Unit,
    onClearHistory: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(id = R.string.traffic_history_count, entryCount),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            TextButton(
                onClick = onClearHistory,
                enabled = entryCount > 0,
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("history_clear_button")
            ) {
                Icon(imageVector = Icons.Rounded.DeleteSweep, contentDescription = null)
                Spacer(modifier = Modifier.width(6.dp))
                Text(stringResource(id = R.string.traffic_history_clear))
            }
        }
        OutlinedTextField(
            value = filters.historyQuery,
            onValueChange = onQueryChanged,
            leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
            placeholder = { Text(stringResource(id = R.string.traffic_search_endpoint_hint)) },
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("history_search_input")
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            TrafficProtocolFilter.entries.forEach { proto ->
                FilterChip(
                    selected = filters.historyProtocol == proto,
                    onClick = { onProtocolChanged(proto) },
                    label = { Text(stringResource(id = proto.labelRes)) },
                    modifier = Modifier.heightIn(min = 48.dp)
                )
            }
            NetworkType.entries.forEach { net ->
                FilterChip(
                    selected = filters.historyNetwork == net,
                    onClick = { onNetworkChanged(if (filters.historyNetwork == net) null else net) },
                    label = { Text(stringResource(id = net.labelRes)) },
                    modifier = Modifier.heightIn(min = 48.dp)
                )
            }
            ConnectionResult.entries.forEach { res ->
                FilterChip(
                    selected = filters.historyResult == res,
                    onClick = { onResultChanged(if (filters.historyResult == res) null else res) },
                    label = { Text(stringResource(id = res.labelRes)) },
                    modifier = Modifier.heightIn(min = 48.dp)
                )
            }
        }
    }
}

@Composable
private fun HistoryEntryCard(entry: ConnectionHistoryEntry) {
    val timeText = remember(entry.endedAtEpochMs) {
        SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(entry.endedAtEpochMs))
    }
    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, NetMergeTheme.colors.cardBorder),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "${entry.protocol} · ${entry.destinationEndpoint}",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = stringResource(id = entry.result.labelRes),
                    style = MaterialTheme.typography.labelMedium,
                    color = if (entry.result == ConnectionResult.COMPLETED) {
                        MaterialTheme.colorScheme.secondary
                    } else {
                        MaterialTheme.colorScheme.error
                    }
                )
            }
            val netLabel = entry.networkType?.let { stringResource(id = it.labelRes) } ?: "-"
            val appLabel = entry.packageName ?: stringResource(id = R.string.traffic_active_app_unknown)
            val tx = MetricFormatter.formatBytes(entry.bytesSent, "0 B")
            val rx = MetricFormatter.formatBytes(entry.bytesReceived, "0 B")
            Text(
                text = "$timeText · $netLabel · $appLabel · ↑ $tx ↓ $rx",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            entry.failureReason?.takeIf { it.isNotBlank() }?.let { reason ->
                Text(
                    text = reason,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
        }
    }
}

@Composable
private fun formatLimitSummary(limit: BandwidthLimitSpec): String {
    val unlimited = stringResource(id = R.string.traffic_unlimited)
    val unitStr = stringResource(id = limit.unit.labelRes)
    val up = limit.uploadLimitValue?.let { "$it $unitStr" } ?: unlimited
    val down = limit.downloadLimitValue?.let { "$it $unitStr" } ?: unlimited
    return stringResource(id = R.string.traffic_limit_summary, up, down)
}

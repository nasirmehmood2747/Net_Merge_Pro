package com.nextgenfix.netmergepro.ui.traffic

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.nextgenfix.netmergepro.R
import com.nextgenfix.netmergepro.model.AppNetworkPreference
import com.nextgenfix.netmergepro.model.BandwidthLimitSpec
import com.nextgenfix.netmergepro.model.BandwidthLimitUnit
import com.nextgenfix.netmergepro.model.Ipv4Cidr
import com.nextgenfix.netmergepro.model.PortRangeSpec
import com.nextgenfix.netmergepro.model.TrafficPriority
import com.nextgenfix.netmergepro.model.TrafficProtocolFilter
import com.nextgenfix.netmergepro.model.TrafficRule
import com.nextgenfix.netmergepro.ui.components.labelRes

@Composable
fun RuleEditorDialog(
    initialRule: TrafficRule?,
    onSave: (TrafficRule) -> Unit,
    onDelete: ((String) -> Unit)?,
    onDismiss: () -> Unit
) {
    var name by remember(initialRule) { mutableStateOf(initialRule?.name.orEmpty()) }
    var packageName by remember(initialRule) { mutableStateOf(initialRule?.packageName.orEmpty()) }
    var protocol by remember(initialRule) { mutableStateOf(initialRule?.protocol ?: TrafficProtocolFilter.ANY) }
    var cidr by remember(initialRule) { mutableStateOf(initialRule?.destinationCidr.orEmpty()) }
    var portRange by remember(initialRule) { mutableStateOf(initialRule?.destinationPortRange.orEmpty()) }
    var networkPref by remember(initialRule) { mutableStateOf(initialRule?.networkPreference ?: AppNetworkPreference.AUTO) }
    var priority by remember(initialRule) { mutableStateOf(initialRule?.priority ?: TrafficPriority.NORMAL) }
    var uploadText by remember(initialRule) {
        mutableStateOf(initialRule?.bandwidthLimit?.uploadLimitValue?.toString().orEmpty())
    }
    var downloadText by remember(initialRule) {
        mutableStateOf(initialRule?.bandwidthLimit?.downloadLimitValue?.toString().orEmpty())
    }
    var unit by remember(initialRule) {
        mutableStateOf(initialRule?.bandwidthLimit?.unit ?: BandwidthLimitUnit.KBPS)
    }
    var enabled by remember(initialRule) { mutableStateOf(initialRule?.enabled ?: true) }
    var errorRes by remember(initialRule) { mutableStateOf<Int?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        title = {
            Text(
                text = stringResource(
                    id = if (initialRule == null) R.string.traffic_rule_create_title else R.string.traffic_rule_edit_title
                ),
                style = MaterialTheme.typography.titleLarge
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = {
                        name = it
                        errorRes = null
                    },
                    label = { Text(stringResource(id = R.string.traffic_rule_name_label)) },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("rule_name_input")
                )

                OutlinedTextField(
                    value = packageName,
                    onValueChange = { packageName = it },
                    label = { Text(stringResource(id = R.string.traffic_rule_pkg_label)) },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("rule_pkg_input")
                )

                Text(
                    text = stringResource(id = R.string.traffic_rule_protocol_label),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    TrafficProtocolFilter.entries.forEach { option ->
                        FilterChip(
                            selected = protocol == option,
                            onClick = { protocol = option },
                            label = { Text(stringResource(id = option.labelRes)) },
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("rule_proto_${option.storageKey}")
                        )
                    }
                }

                OutlinedTextField(
                    value = cidr,
                    onValueChange = {
                        cidr = it
                        errorRes = null
                    },
                    label = { Text(stringResource(id = R.string.traffic_rule_cidr_label)) },
                    placeholder = { Text(stringResource(id = R.string.traffic_rule_cidr_hint)) },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("rule_cidr_input")
                )

                OutlinedTextField(
                    value = portRange,
                    onValueChange = {
                        portRange = it
                        errorRes = null
                    },
                    label = { Text(stringResource(id = R.string.traffic_rule_port_label)) },
                    placeholder = { Text(stringResource(id = R.string.traffic_rule_port_hint)) },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("rule_port_input")
                )

                Text(
                    text = stringResource(id = R.string.traffic_rule_domain_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Text(
                    text = stringResource(id = R.string.traffic_rule_network_label),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    AppNetworkPreference.entries.forEach { pref ->
                        FilterChip(
                            selected = networkPref == pref,
                            onClick = { networkPref = pref },
                            label = { Text(stringResource(id = pref.labelRes)) },
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("rule_net_${pref.storageKey}")
                        )
                    }
                }

                Text(
                    text = stringResource(id = R.string.traffic_rule_priority_label),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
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
                            onClick = { priority = prio },
                            label = { Text(stringResource(id = prio.labelRes)) },
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("rule_prio_${prio.storageKey}")
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = uploadText,
                        onValueChange = {
                            uploadText = it
                            errorRes = null
                        },
                        label = { Text(stringResource(id = R.string.traffic_rule_upload_label)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("rule_upload_input")
                    )
                    OutlinedTextField(
                        value = downloadText,
                        onValueChange = {
                            downloadText = it
                            errorRes = null
                        },
                        label = { Text(stringResource(id = R.string.traffic_rule_download_label)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("rule_download_input")
                    )
                }

                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(id = R.string.traffic_rule_unit_label),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    BandwidthLimitUnit.entries.forEach { option ->
                        FilterChip(
                            selected = unit == option,
                            onClick = { unit = option },
                            label = { Text(stringResource(id = option.labelRes)) },
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("rule_unit_${option.storageKey}")
                        )
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(id = R.string.traffic_rule_enabled_label),
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Switch(
                        checked = enabled,
                        onCheckedChange = { enabled = it },
                        modifier = Modifier.testTag("rule_enabled_switch")
                    )
                }

                errorRes?.let { resId ->
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = stringResource(id = resId),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.testTag("rule_error_text")
                    )
                }

                if (initialRule != null && onDelete != null) {
                    TextButton(
                        onClick = { onDelete(initialRule.id) },
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("rule_delete_button")
                    ) {
                        Text(
                            text = stringResource(id = R.string.traffic_rule_delete),
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val trimmedName = name.trim()
                    if (trimmedName.isEmpty()) {
                        errorRes = R.string.traffic_rule_err_name
                        return@Button
                    }
                    val trimmedCidr = cidr.trim().ifEmpty { null }
                    if (trimmedCidr != null && Ipv4Cidr.parse(trimmedCidr) == null) {
                        errorRes = R.string.traffic_rule_err_cidr
                        return@Button
                    }
                    val trimmedPort = portRange.trim().ifEmpty { null }
                    if (trimmedPort != null && PortRangeSpec.parse(trimmedPort) == null) {
                        errorRes = R.string.traffic_rule_err_port
                        return@Button
                    }
                    val upVal = parseLimitOrNull(uploadText)
                    if (uploadText.isNotBlank() && upVal == null) {
                        errorRes = R.string.traffic_rule_err_limit
                        return@Button
                    }
                    val downVal = parseLimitOrNull(downloadText)
                    if (downloadText.isNotBlank() && downVal == null) {
                        errorRes = R.string.traffic_rule_err_limit
                        return@Button
                    }
                    onSave(
                        TrafficRule(
                            id = initialRule?.id.orEmpty(),
                            name = trimmedName,
                            order = initialRule?.order ?: 0,
                            enabled = enabled,
                            packageName = packageName.trim().ifEmpty { null },
                            protocol = protocol,
                            destinationCidr = trimmedCidr,
                            destinationPortRange = trimmedPort,
                            networkPreference = networkPref,
                            priority = priority,
                            bandwidthLimit = BandwidthLimitSpec(
                                uploadLimitValue = upVal,
                                downloadLimitValue = downVal,
                                unit = unit
                            )
                        )
                    )
                },
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("rule_save_button")
            ) {
                Text(stringResource(id = R.string.traffic_rule_save))
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("rule_cancel_button")
            ) {
                Text(stringResource(id = R.string.traffic_rule_cancel))
            }
        }
    )
}

private fun parseLimitOrNull(raw: String): Int? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    val value = trimmed.toIntOrNull() ?: return null
    return value.takeIf { it in 1..BandwidthLimitSpec.MAX_LIMIT_VALUE }
}

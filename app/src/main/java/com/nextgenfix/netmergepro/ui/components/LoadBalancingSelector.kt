package com.nextgenfix.netmergepro.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Balance
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Flag
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.nextgenfix.netmergepro.R
import com.nextgenfix.netmergepro.model.LoadBalancingMode
import com.nextgenfix.netmergepro.model.NetworkType
import com.nextgenfix.netmergepro.ui.theme.NetMergeTheme

@Composable
fun LoadBalancingSelector(
    selectedMode: LoadBalancingMode,
    priorityNetwork: NetworkType,
    onModeSelected: (LoadBalancingMode) -> Unit,
    onPriorityNetworkSelected: (NetworkType) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        LoadBalancingMode.entries.forEach { mode ->
            val isSelected = mode == selectedMode
            LoadBalancingModeRow(
                mode = mode,
                isSelected = isSelected,
                priorityNetwork = priorityNetwork,
                onClick = { onModeSelected(mode) },
                onPriorityNetworkSelected = onPriorityNetworkSelected
            )
        }
    }
}

@Composable
private fun LoadBalancingModeRow(
    mode: LoadBalancingMode,
    isSelected: Boolean,
    priorityNetwork: NetworkType,
    onClick: () -> Unit,
    onPriorityNetworkSelected: (NetworkType) -> Unit
) {
    val colors = NetMergeTheme.colors
    val targetBorder = if (isSelected) colors.cardBorderSelected else colors.cardBorder
    val targetContainer = if (isSelected) {
        MaterialTheme.colorScheme.primaryContainer.copy(alpha = if (colors.isDark) 0.45f else 0.6f)
    } else {
        MaterialTheme.colorScheme.surface
    }

    val borderColor by animateColorAsState(targetBorder, tween(180), label = "mode_border")
    val containerColor by animateColorAsState(targetContainer, tween(180), label = "mode_bg")

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .clip(MaterialTheme.shapes.medium)
            .clickable(onClick = onClick)
            .testTag("mode_option_${mode.storageKey}"),
        shape = MaterialTheme.shapes.medium,
        color = containerColor,
        border = BorderStroke(if (isSelected) 1.5.dp else 1.dp, borderColor)
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(
                            if (isSelected) {
                                MaterialTheme.colorScheme.secondary.copy(alpha = 0.2f)
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant
                            }
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = mode.iconVector(),
                        contentDescription = null,
                        tint = if (isSelected) {
                            MaterialTheme.colorScheme.secondary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.size(20.dp)
                    )
                }

                Spacer(modifier = Modifier.width(12.dp))

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = stringResource(id = mode.titleRes),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = stringResource(id = mode.descriptionRes),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Spacer(modifier = Modifier.width(10.dp))

                Box(
                    modifier = Modifier
                        .size(24.dp)
                        .clip(CircleShape)
                        .background(
                            if (isSelected) {
                                MaterialTheme.colorScheme.secondary
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant
                            }
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    if (isSelected) {
                        Icon(
                            imageVector = Icons.Rounded.Check,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSecondary,
                            modifier = Modifier.size(15.dp)
                        )
                    }
                }
            }

            AnimatedVisibility(
                visible = isSelected && mode == LoadBalancingMode.PRIORITY,
                enter = expandVertically(tween(200)) + fadeIn(tween(180)),
                exit = shrinkVertically(tween(160)) + fadeOut(tween(120))
            ) {
                Column(modifier = Modifier.padding(top = 12.dp)) {
                    Text(
                        text = stringResource(id = R.string.mode_priority_select_label),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        NetworkType.entries.forEach { networkType ->
                            val isPrimary = priorityNetwork == networkType
                            FilterChip(
                                selected = isPrimary,
                                onClick = { onPriorityNetworkSelected(networkType) },
                                label = {
                                    Text(
                                        text = stringResource(id = networkType.labelRes),
                                        style = MaterialTheme.typography.labelMedium,
                                        maxLines = 1
                                    )
                                },
                                leadingIcon = {
                                    Icon(
                                        imageVector = networkType.iconVector(),
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                                    selectedLabelColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                    selectedLeadingIconColor = MaterialTheme.colorScheme.secondary
                                ),
                                modifier = Modifier.testTag("priority_chip_${networkType.storageKey}")
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun LoadBalancingMode.iconVector(): ImageVector = when (this) {
    LoadBalancingMode.SMART -> Icons.Rounded.AutoAwesome
    LoadBalancingMode.EQUAL -> Icons.Rounded.Balance
    LoadBalancingMode.PRIORITY -> Icons.Rounded.Flag
    LoadBalancingMode.SPEED -> Icons.Rounded.Speed
    LoadBalancingMode.STABILITY -> Icons.Rounded.Shield
}

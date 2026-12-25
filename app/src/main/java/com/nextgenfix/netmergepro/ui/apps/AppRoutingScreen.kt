package com.nextgenfix.netmergepro.ui.apps

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Android
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nextgenfix.netmergepro.R
import com.nextgenfix.netmergepro.model.AppFilterMode
import com.nextgenfix.netmergepro.model.AppNetworkPreference
import com.nextgenfix.netmergepro.model.AppVpnRoutingMode
import com.nextgenfix.netmergepro.model.InstalledAppInfo
import com.nextgenfix.netmergepro.ui.components.labelRes
import com.nextgenfix.netmergepro.ui.theme.NetMergeTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun AppRoutingScreen(
    uiState: AppRoutingUiState,
    onSearchQueryChanged: (String) -> Unit,
    onFilterModeSelected: (AppFilterMode) -> Unit,
    onVpnRoutingModeSelected: (AppVpnRoutingMode) -> Unit,
    onToggleAppRouting: (InstalledAppInfo, Boolean) -> Unit,
    onNetworkPreferenceSelected: (InstalledAppInfo, AppNetworkPreference) -> Unit,
    onSaveAndApply: () -> Unit,
    onConfirmReconnect: () -> Unit,
    onConfirmSaveLater: () -> Unit,
    onDismissReconnectDialog: () -> Unit,
    onResetDefaults: () -> Unit,
    onCleanupUninstalled: () -> Unit,
    onReloadApps: () -> Unit,
    onClearBanner: () -> Unit,
    loadIcon: (String) -> Drawable?,
    modifier: Modifier = Modifier
) {
    val colors = NetMergeTheme.colors

    if (uiState.showReconnectDialog) {
        AlertDialog(
            onDismissRequest = onDismissReconnectDialog,
            containerColor = MaterialTheme.colorScheme.surface,
            title = {
                Text(
                    text = stringResource(id = R.string.apps_reconnect_title),
                    style = MaterialTheme.typography.titleLarge
                )
            },
            text = {
                Text(
                    text = stringResource(id = R.string.apps_reconnect_body),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            },
            confirmButton = {
                Button(
                    onClick = onConfirmReconnect,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("apps_reconnect_confirm_button")
                ) {
                    Text(stringResource(id = R.string.apps_reconnect_confirm))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = onConfirmSaveLater,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("apps_reconnect_later_button")
                ) {
                    Text(stringResource(id = R.string.apps_reconnect_later))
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
                .testTag("apps_routing_list"),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Text(
                            text = stringResource(id = R.string.apps_title),
                            style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onBackground
                        )
                        Text(
                            text = stringResource(id = R.string.apps_subtitle),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    IconButton(
                        onClick = onReloadApps,
                        modifier = Modifier.testTag("apps_reload_button")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = stringResource(id = R.string.apps_action_retry)
                        )
                    }
                }
            }

            // Platform limitations & mode explanation
            item {
                Surface(
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, colors.cardBorder),
                    tonalElevation = 1.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = stringResource(id = R.string.apps_mode_section),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        SingleChoiceSegmentedButtonRow(
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            AppVpnRoutingMode.entries.forEachIndexed { index, mode ->
                                val selected = uiState.draftConfig.vpnRoutingMode == mode
                                SegmentedButton(
                                    selected = selected,
                                    onClick = { onVpnRoutingModeSelected(mode) },
                                    shape = SegmentedButtonDefaults.itemShape(index, AppVpnRoutingMode.entries.size),
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("apps_mode_${mode.storageKey}")
                                ) {
                                    Text(
                                        text = stringResource(
                                            id = if (mode == AppVpnRoutingMode.EXCLUDE_MODE) {
                                                R.string.apps_mode_exclude
                                            } else {
                                                R.string.apps_mode_include
                                            }
                                        ),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                        Text(
                            text = stringResource(
                                id = if (uiState.draftConfig.vpnRoutingMode == AppVpnRoutingMode.EXCLUDE_MODE) {
                                    R.string.apps_mode_exclude_desc
                                } else {
                                    R.string.apps_mode_include_desc
                                }
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(
                            verticalAlignment = Alignment.Top,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Info,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.secondary,
                                modifier = Modifier
                                    .padding(top = 2.dp)
                                    .size(16.dp)
                            )
                            Text(
                                text = stringResource(id = R.string.apps_platform_limit_note),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            // Uninstalled rules cleanup banner
            if (uiState.uninstalledRulePackages.isNotEmpty()) {
                item {
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.55f),
                        border = BorderStroke(1.dp, colors.cardBorder),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("apps_uninstalled_banner")
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.DeleteSweep,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onTertiaryContainer
                            )
                            Text(
                                text = stringResource(
                                    id = R.string.apps_uninstalled_banner,
                                    uiState.uninstalledRulePackages.size
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(
                                onClick = onCleanupUninstalled,
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("apps_cleanup_uninstalled_button")
                            ) {
                                Text(stringResource(id = R.string.apps_action_cleanup))
                            }
                        }
                    }
                }
            }

            // Status / error banner
            val banner = uiState.errorMessage ?: uiState.statusBannerMessage
            if (banner != null) {
                val isError = uiState.errorMessage != null
                item {
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = if (isError) {
                            MaterialTheme.colorScheme.errorContainer
                        } else {
                            MaterialTheme.colorScheme.secondaryContainer
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = banner,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (isError) {
                                    MaterialTheme.colorScheme.onErrorContainer
                                } else {
                                    MaterialTheme.colorScheme.onSecondaryContainer
                                },
                                modifier = Modifier.weight(1f)
                            )
                            IconButton(
                                onClick = onClearBanner,
                                modifier = Modifier.testTag("apps_dismiss_banner_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = stringResource(id = R.string.action_close),
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }
            }

            // Search & Filter controls
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = uiState.searchQuery,
                        onValueChange = onSearchQueryChanged,
                        placeholder = { Text(stringResource(id = R.string.apps_search_placeholder)) },
                        leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                        trailingIcon = {
                            if (uiState.searchQuery.isNotEmpty()) {
                                IconButton(
                                    onClick = { onSearchQueryChanged("") },
                                    modifier = Modifier.testTag("apps_clear_search_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Close,
                                        contentDescription = stringResource(id = R.string.cd_clear_search)
                                    )
                                }
                            }
                        },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("apps_search_input")
                    )

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        AppFilterMode.entries.forEach { mode ->
                            FilterChip(
                                selected = uiState.filterMode == mode,
                                onClick = { onFilterModeSelected(mode) },
                                label = { Text(stringResource(id = mode.labelRes)) },
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("apps_filter_${mode.name.lowercase()}")
                            )
                        }
                    }
                }
            }

            // Summary & Save / Reset action bar
            item {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, colors.cardBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = stringResource(
                                    id = R.string.apps_selection_summary,
                                    uiState.draftConfig.activeSelectionCount(),
                                    uiState.draftConfig.customPreferenceCount()
                                ),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            if (uiState.hasUnsavedChanges) {
                                Text(
                                    text = stringResource(id = R.string.apps_unsaved_hint, uiState.unsavedChangeCount),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.secondary
                                )
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = onResetDefaults,
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("apps_reset_button")
                            ) {
                                Icon(Icons.Rounded.RestartAlt, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(stringResource(id = R.string.apps_action_reset), maxLines = 1)
                            }
                            Button(
                                onClick = onSaveAndApply,
                                enabled = uiState.hasUnsavedChanges || uiState.uninstalledRulePackages.isNotEmpty(),
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("apps_save_apply_button")
                            ) {
                                Icon(Icons.Rounded.Save, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(stringResource(id = R.string.apps_action_save), maxLines = 1)
                            }
                        }
                    }
                }
            }

            // Loading / Empty / Installed Apps List
            if (uiState.isLoading) {
                item {
                    Surface(
                        shape = MaterialTheme.shapes.large,
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, colors.cardBorder),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("apps_loading_state")
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(32.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            CircularProgressIndicator()
                            Text(
                                text = stringResource(id = R.string.apps_loading),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            } else if (uiState.filteredApps.isEmpty()) {
                item {
                    Surface(
                        shape = MaterialTheme.shapes.large,
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, colors.cardBorder),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("apps_empty_state")
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(28.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = stringResource(id = R.string.apps_empty_title),
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = stringResource(id = R.string.apps_empty_body),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            } else {
                items(
                    items = uiState.filteredApps,
                    key = { it.packageName }
                ) { app ->
                    val rule = uiState.draftConfig.ruleFor(app.packageName)
                    val toggleChecked = when (uiState.draftConfig.vpnRoutingMode) {
                        AppVpnRoutingMode.INCLUDE_MODE -> rule.includedInVpn
                        AppVpnRoutingMode.EXCLUDE_MODE -> rule.excludedFromVpn
                    }
                    val isRouted = uiState.draftConfig.isRoutedThroughVpn(app.packageName, uiState.selfPackageName)
                    AppRoutingRowCard(
                        app = app,
                        vpnMode = uiState.draftConfig.vpnRoutingMode,
                        toggleChecked = toggleChecked,
                        isRoutedThroughVpn = isRouted,
                        selectedPreference = rule.networkPreference,
                        onToggleChanged = { checked -> onToggleAppRouting(app, checked) },
                        onPreferenceSelected = { pref -> onNetworkPreferenceSelected(app, pref) },
                        loadIcon = loadIcon
                    )
                }
            }

            item {
                Spacer(modifier = Modifier.height(12.dp))
            }
        }
    }
}

@Composable
private fun AppRoutingRowCard(
    app: InstalledAppInfo,
    vpnMode: AppVpnRoutingMode,
    toggleChecked: Boolean,
    isRoutedThroughVpn: Boolean,
    selectedPreference: AppNetworkPreference,
    onToggleChanged: (Boolean) -> Unit,
    onPreferenceSelected: (AppNetworkPreference) -> Unit,
    loadIcon: (String) -> Drawable?
) {
    val colors = NetMergeTheme.colors
    val iconBitmap = produceState<ImageBitmap?>(initialValue = null, key1 = app.packageName) {
        value = withContext(Dispatchers.IO) {
            loadIcon(app.packageName)?.toSafeImageBitmap()
        }
    }

    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, colors.cardBorder),
        tonalElevation = 1.dp,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("app_card_${app.packageName}")
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                    contentAlignment = Alignment.Center
                ) {
                    val bmp = iconBitmap.value
                    if (bmp != null) {
                        Image(
                            bitmap = bmp,
                            contentDescription = stringResource(id = R.string.cd_app_icon),
                            modifier = Modifier.size(38.dp)
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.Android,
                            contentDescription = stringResource(id = R.string.cd_app_icon),
                            tint = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.size(26.dp)
                        )
                    }
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = app.appName,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = app.packageName,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        SmallAppBadge(
                            text = stringResource(
                                id = if (isRoutedThroughVpn) R.string.apps_status_routed else R.string.apps_status_bypassed
                            ),
                            highlighted = isRoutedThroughVpn
                        )
                        if (app.isSystemApp) {
                            SmallAppBadge(text = stringResource(id = R.string.apps_badge_system), highlighted = false)
                        }
                        if (!app.isLaunchable) {
                            SmallAppBadge(text = stringResource(id = R.string.apps_badge_non_launchable), highlighted = false)
                        }
                        if (app.isSelfApp) {
                            SmallAppBadge(text = stringResource(id = R.string.apps_badge_self), highlighted = false)
                        }
                    }
                }

                Switch(
                    checked = if (app.isSelfApp) false else toggleChecked,
                    onCheckedChange = onToggleChanged,
                    enabled = !app.isSelfApp,
                    modifier = Modifier.testTag("app_switch_${app.packageName}")
                )
            }

            if (!app.isSelfApp) {
                HorizontalDivider(color = colors.cardBorder.copy(alpha = 0.6f))
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "${stringResource(id = R.string.apps_pref_label)} (${
                            if (vpnMode == AppVpnRoutingMode.INCLUDE_MODE) {
                                if (toggleChecked) "Included" else "Not included"
                            } else {
                                if (toggleChecked) "Excluded" else "Included by default"
                            }
                        })",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        AppNetworkPreference.entries.forEach { pref ->
                            FilterChip(
                                selected = selectedPreference == pref,
                                onClick = { onPreferenceSelected(pref) },
                                label = { Text(stringResource(id = pref.labelRes)) },
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("app_pref_${app.packageName}_${pref.storageKey}")
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SmallAppBadge(
    text: String,
    highlighted: Boolean
) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = if (highlighted) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceVariant
        }
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = if (highlighted) {
                MaterialTheme.colorScheme.onSecondaryContainer
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            maxLines = 1
        )
    }
}

private fun Drawable.toSafeImageBitmap(sizePx: Int = 96): ImageBitmap? {
    return try {
        if (this is BitmapDrawable && bitmap != null && !bitmap.isRecycled) {
            bitmap.asImageBitmap()
        } else {
            val w = if (intrinsicWidth > 0) intrinsicWidth.coerceAtMost(sizePx) else sizePx
            val h = if (intrinsicHeight > 0) intrinsicHeight.coerceAtMost(sizePx) else sizePx
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            setBounds(0, 0, canvas.width, canvas.height)
            draw(canvas)
            bmp.asImageBitmap()
        }
    } catch (_: RuntimeException) {
        null
    }
}

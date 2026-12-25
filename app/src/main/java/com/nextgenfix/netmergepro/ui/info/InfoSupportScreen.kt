package com.nextgenfix.netmergepro.ui.info

import androidx.activity.compose.BackHandler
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.Business
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.Tag
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.nextgenfix.netmergepro.R
import com.nextgenfix.netmergepro.ui.components.SettingsCardContainer
import com.nextgenfix.netmergepro.ui.components.SettingsInfoRow
import com.nextgenfix.netmergepro.ui.theme.NetMergeTheme
import com.nextgenfix.netmergepro.vpn.engine.VpnLog

/**
 * Privacy, Traffic Handling, Diagnostic Log Export, Troubleshooting Guide, About & Licenses screen.
 */
@Composable
fun InfoSupportScreen(
    onBack: () -> Unit,
    onExportLogs: () -> Unit,
    statusMessage: String?,
    onClearStatusMessage: () -> Unit,
    modifier: Modifier = Modifier
) {
    BackHandler(onBack = onBack)

    val colors = NetMergeTheme.colors
    var logCount by remember { mutableIntStateOf(VpnLog.recentEntries().size) }
    var clearedNote by remember { mutableStateOf<String?>(null) }
    val clearedMsg = stringResource(id = R.string.info_logs_cleared)

    val activeMessage = statusMessage ?: clearedNote

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .testTag("info_support_screen"),
        contentAlignment = Alignment.TopCenter
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 720.dp)
        ) {
            // Top bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = onBack,
                    modifier = Modifier.testTag("info_back_button")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = stringResource(id = R.string.cd_navigate_back),
                        tint = MaterialTheme.colorScheme.onBackground
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(id = R.string.info_title),
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    Text(
                        text = stringResource(id = R.string.info_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                activeMessage?.let { msg ->
                    item {
                        Surface(
                            shape = MaterialTheme.shapes.medium,
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary.copy(alpha = 0.4f)),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("info_status_banner")
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = msg,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.weight(1f)
                                )
                                OutlinedButton(
                                    onClick = {
                                        clearedNote = null
                                        onClearStatusMessage()
                                    },
                                    modifier = Modifier.heightIn(min = 48.dp)
                                ) {
                                    Text(stringResource(id = R.string.action_dismiss))
                                }
                            }
                        }
                    }
                }

                item {
                    InfoDetailCard(
                        icon = Icons.Rounded.Lock,
                        title = stringResource(id = R.string.info_privacy_title),
                        body = stringResource(id = R.string.info_privacy_body),
                        testTag = "info_privacy_card"
                    )
                }

                item {
                    InfoDetailCard(
                        icon = Icons.Rounded.Storage,
                        title = stringResource(id = R.string.info_storage_title),
                        body = stringResource(id = R.string.info_storage_body),
                        testTag = "info_storage_card"
                    )
                }

                // Diagnostic log export
                item {
                    Surface(
                        shape = MaterialTheme.shapes.large,
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, colors.cardBorder),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("info_logs_card")
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.BugReport,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.secondary
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = stringResource(id = R.string.info_logs_title),
                                        style = MaterialTheme.typography.titleMedium,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    Text(
                                        text = stringResource(id = R.string.info_logs_count, logCount),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                            Text(
                                text = stringResource(id = R.string.info_logs_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Button(
                                    onClick = {
                                        logCount = VpnLog.recentEntries().size
                                        onExportLogs()
                                    },
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = 48.dp)
                                        .testTag("info_export_logs_button")
                                ) {
                                    Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(stringResource(id = R.string.info_logs_export_btn))
                                }
                                OutlinedButton(
                                    onClick = {
                                        VpnLog.clearBuffer()
                                        logCount = 0
                                        clearedNote = clearedMsg
                                    },
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("info_clear_logs_button")
                                ) {
                                    Icon(Icons.Rounded.DeleteOutline, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(stringResource(id = R.string.info_logs_clear_btn))
                                }
                            }
                        }
                    }
                }

                // Troubleshooting guide
                item {
                    Surface(
                        shape = MaterialTheme.shapes.large,
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, colors.cardBorder),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("info_troubleshooting_card")
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                text = stringResource(id = R.string.info_troubleshooting_title),
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            TroubleshootItem(
                                heading = "VPN connected but pages fail to load",
                                detail = "Run Analytics → Live → Test Upstream before starting VPN. Verify upstream has validated internet, DNS resolves, and export diagnostic logs to inspect protect()/bindSocket() failures."
                            )
                            HorizontalDivider(color = colors.cardBorder.copy(alpha = 0.6f))
                            TroubleshootItem(
                                heading = "Quick Settings tile not visible",
                                detail = "Android requires you to manually pull down the Quick Settings shade, tap Edit, and drag the NetMergePro VPN tile into your active tiles."
                            )
                            HorizontalDivider(color = colors.cardBorder.copy(alpha = 0.6f))
                            TroubleshootItem(
                                heading = "Wi-Fi SSID shows hidden",
                                detail = "Android hides SSID strings unless Location permission is granted; NetMergePro intentionally avoids requesting Location permission."
                            )
                            HorizontalDivider(color = colors.cardBorder.copy(alpha = 0.6f))
                            TroubleshootItem(
                                heading = "VPN stops in the background",
                                detail = "Some OEMs kill foreground services during aggressive battery saving. Review system battery settings for NetMergePro; uninterrupted background operation cannot be guaranteed on all devices."
                            )
                        }
                    }
                }

                // About metadata
                item {
                    SettingsCardContainer {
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
                            icon = Icons.Rounded.Business,
                            title = stringResource(id = R.string.settings_developer_title),
                            value = stringResource(id = R.string.brand_developer)
                        )
                        HorizontalDivider(color = colors.cardBorder.copy(alpha = 0.7f))
                        SettingsInfoRow(
                            icon = Icons.Rounded.PhoneAndroid,
                            title = stringResource(id = R.string.settings_package_title),
                            value = "com.nextgenfix.netmergepro"
                        )
                    }
                }

                // Open-source notices
                item {
                    InfoDetailCard(
                        icon = Icons.Rounded.Code,
                        title = stringResource(id = R.string.info_licenses_title),
                        body = stringResource(id = R.string.info_licenses_body),
                        testTag = "info_licenses_card"
                    )
                }

                item { Spacer(modifier = Modifier.height(16.dp)) }
            }
        }
    }
}

@Composable
private fun InfoDetailCard(
    icon: ImageVector,
    title: String,
    body: String,
    testTag: String
) {
    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, NetMergeTheme.colors.cardBorder),
        modifier = Modifier
            .fillMaxWidth()
            .testTag(testTag)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.size(20.dp)
                )
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
            Text(
                text = body,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun TroubleshootItem(heading: String, detail: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = heading,
            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
            color = MaterialTheme.colorScheme.onSurface
        )
        Text(
            text = detail,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

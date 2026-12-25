package com.nextgenfix.netmergepro.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.nextgenfix.netmergepro.R
import com.nextgenfix.netmergepro.model.ConnectionState
import com.nextgenfix.netmergepro.ui.theme.NetMergeTheme

@Composable
fun BrandLogoMark(
    size: Dp = 40.dp,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier.size(size),
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, NetMergeTheme.colors.cardBorder),
        color = MaterialTheme.colorScheme.surface
    ) {
        Image(
            painter = painterResource(id = R.drawable.netmergepro_launcher_icon_1797948078920),
            contentDescription = stringResource(id = R.string.cd_app_logo),
            contentScale = ContentScale.Crop,
            modifier = Modifier.clip(RoundedCornerShape(10.dp))
        )
    }
}

@Composable
fun ConnectionStatusBadge(
    state: ConnectionState,
    modifier: Modifier = Modifier,
    overrideText: String? = null
) {
    val colors = NetMergeTheme.colors
    val dotColor: Color
    val containerColor: Color
    val textColor: Color

    when (state) {
        ConnectionState.CONNECTED -> {
            dotColor = colors.connected
            containerColor = colors.connectedContainer
            textColor = colors.connected
        }
        ConnectionState.CONNECTED_NO_INTERNET,
        ConnectionState.PERMISSION_REQUIRED -> {
            dotColor = colors.standby
            containerColor = colors.standbyContainer
            textColor = colors.standby
        }
        ConnectionState.AVAILABLE -> {
            dotColor = MaterialTheme.colorScheme.secondary
            containerColor = MaterialTheme.colorScheme.secondaryContainer
            textColor = MaterialTheme.colorScheme.secondary
        }
        ConnectionState.DISCONNECTED,
        ConnectionState.ERROR -> {
            dotColor = colors.disconnected
            containerColor = colors.disconnectedContainer
            textColor = colors.disconnected
        }
        ConnectionState.UNKNOWN,
        ConnectionState.UNAVAILABLE -> {
            dotColor = colors.unavailable
            containerColor = colors.unavailableContainer
            textColor = MaterialTheme.colorScheme.onSurfaceVariant
        }
    }

    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(8.dp),
        color = containerColor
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
                text = overrideText ?: stringResource(id = state.labelRes),
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                color = textColor,
                maxLines = 1
            )
        }
    }
}

@Composable
fun PhaseOneBanner(
    modifier: Modifier = Modifier
) {
    val colors = NetMergeTheme.colors
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = colors.standbyContainer.copy(alpha = if (colors.isDark) 0.55f else 0.75f),
        border = BorderStroke(1.dp, colors.standby.copy(alpha = 0.35f))
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.Top
        ) {
            Icon(
                imageVector = Icons.Rounded.Info,
                contentDescription = null,
                tint = colors.standby,
                modifier = Modifier
                    .padding(top = 1.dp)
                    .size(18.dp)
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = stringResource(id = R.string.phase1_banner_title),
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = colors.standby
                )
                Text(
                    text = stringResource(id = R.string.phase1_banner_body),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }
    }
}

@Composable
fun PhaseOneNoticeDialog(
    onDismiss: () -> Unit
) {
    val colors = NetMergeTheme.colors
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        icon = {
            Icon(
                imageVector = Icons.Rounded.Info,
                contentDescription = null,
                tint = colors.standby
            )
        },
        title = {
            Text(
                text = stringResource(id = R.string.phase1_dialog_title),
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
        },
        text = {
            Text(
                text = stringResource(id = R.string.phase1_dialog_message),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        },
        confirmButton = {
            Button(
                onClick = onDismiss,
                modifier = Modifier.testTag("phase1_dialog_dismiss_button")
            ) {
                Text(text = stringResource(id = R.string.action_dismiss))
            }
        }
    )
}

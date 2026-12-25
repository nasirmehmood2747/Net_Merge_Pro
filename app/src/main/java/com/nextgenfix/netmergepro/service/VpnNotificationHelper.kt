package com.nextgenfix.netmergepro.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.nextgenfix.netmergepro.MainActivity
import com.nextgenfix.netmergepro.R
import com.nextgenfix.netmergepro.model.VpnStatus

/**
 * Builds and updates persistent foreground notifications for [NetworkVpnService].
 */
object VpnNotificationHelper {

    const val CHANNEL_ID = "netmergepro_vpn_status"
    const val NOTIFICATION_ID = 3001

    private const val REQUEST_CODE_OPEN_APP = 100
    private const val REQUEST_CODE_STOP_VPN = 101

    fun ensureChannel(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return
        val existing = manager.getNotificationChannel(CHANNEL_ID)
        if (existing != null) return

        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.vpn_notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = context.getString(R.string.vpn_notification_channel_desc)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    fun hasNotificationPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return false
        }
        return NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    fun formatConnectedText(
        defaultText: String,
        upstreamLabel: String?,
        rxBytes: Long?,
        txBytes: Long?,
        showTraffic: Boolean
    ): String {
        val parts = mutableListOf<String>()
        if (!upstreamLabel.isNullOrBlank()) {
            parts.add(upstreamLabel)
        }
        if (showTraffic && rxBytes != null && txBytes != null) {
            parts.add(
                "↓ ${com.nextgenfix.netmergepro.ui.components.MetricFormatter.formatBytes(rxBytes, "0 B")} · " +
                    "↑ ${com.nextgenfix.netmergepro.ui.components.MetricFormatter.formatBytes(txBytes, "0 B")}"
            )
        }
        return if (parts.isEmpty()) defaultText else parts.joinToString(" · ")
    }

    fun buildNotification(
        context: Context,
        status: VpnStatus,
        errorDetail: String? = null,
        upstreamLabel: String? = null,
        rxBytes: Long? = null,
        txBytes: Long? = null,
        showTraffic: Boolean = true
    ): Notification {
        ensureChannel(context)

        val contentText = when (status) {
            VpnStatus.STARTING,
            VpnStatus.REQUESTING_PERMISSION -> context.getString(R.string.vpn_notification_starting)
            VpnStatus.CONNECTED -> formatConnectedText(
                defaultText = context.getString(R.string.vpn_notification_connected),
                upstreamLabel = upstreamLabel,
                rxBytes = rxBytes,
                txBytes = txBytes,
                showTraffic = showTraffic
            )
            VpnStatus.STOPPING -> context.getString(R.string.vpn_notification_stopping)
            VpnStatus.DISCONNECTED -> context.getString(R.string.vpn_notification_stopped)
            VpnStatus.ERROR -> errorDetail ?: context.getString(R.string.vpn_notification_error)
        }

        val openAppIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            context,
            REQUEST_CODE_OPEN_APP,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_vpn_notification)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(contentText)
            .setContentIntent(contentPendingIntent)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOngoing(status == VpnStatus.STARTING || status == VpnStatus.CONNECTED || status == VpnStatus.STOPPING)

        if (status == VpnStatus.STARTING || status == VpnStatus.CONNECTED) {
            val stopIntent = Intent(context, NetworkVpnService::class.java).apply {
                action = NetworkVpnService.ACTION_STOP
            }
            val stopPendingIntent = PendingIntent.getService(
                context,
                REQUEST_CODE_STOP_VPN,
                stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(
                R.drawable.ic_vpn_notification,
                context.getString(R.string.vpn_notification_action_stop),
                stopPendingIntent
            )
        }

        return builder.build()
    }

    fun updateNotification(
        context: Context,
        status: VpnStatus,
        errorDetail: String? = null,
        upstreamLabel: String? = null,
        rxBytes: Long? = null,
        txBytes: Long? = null,
        showTraffic: Boolean = true,
        notificationsEnabled: Boolean = true
    ) {
        if (!notificationsEnabled || !hasNotificationPermission(context)) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return
        try {
            manager.notify(
                NOTIFICATION_ID,
                buildNotification(context, status, errorDetail, upstreamLabel, rxBytes, txBytes, showTraffic)
            )
        } catch (_: SecurityException) {
            // Permission may have been revoked between check and notify.
        }
    }

    const val ALERT_CHANNEL_ID = "netmergepro_usage_alerts"
    private const val ALERT_NOTIFICATION_BASE_ID = 3200

    fun ensureAlertChannel(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return
        if (manager.getNotificationChannel(ALERT_CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            ALERT_CHANNEL_ID,
            context.getString(R.string.usage_alert_channel_name),
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = context.getString(R.string.usage_alert_channel_desc)
        }
        manager.createNotificationChannel(channel)
    }

    fun notifyUsageAlert(
        context: Context,
        notificationKey: String,
        title: String,
        message: String
    ) {
        if (!hasNotificationPermission(context)) return
        ensureAlertChannel(context)
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return
        val openAppIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            context,
            REQUEST_CODE_OPEN_APP + 10,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, ALERT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_vpn_notification)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setContentIntent(contentPendingIntent)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        val id = ALERT_NOTIFICATION_BASE_ID + (notificationKey.hashCode() and 0xFF)
        try {
            manager.notify(id, notification)
        } catch (_: SecurityException) {
            // Permission may have been revoked between check and notify.
        }
    }
}

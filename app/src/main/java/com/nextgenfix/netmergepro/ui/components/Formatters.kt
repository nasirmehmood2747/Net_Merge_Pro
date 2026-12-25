package com.nextgenfix.netmergepro.ui.components

import androidx.annotation.StringRes
import com.nextgenfix.netmergepro.R
import com.nextgenfix.netmergepro.model.ConnectionState
import com.nextgenfix.netmergepro.model.DataWarningThreshold
import com.nextgenfix.netmergepro.model.LoadBalancingMode
import com.nextgenfix.netmergepro.model.MonitoringInterval
import com.nextgenfix.netmergepro.model.NetworkType
import com.nextgenfix.netmergepro.model.SchedulingMode
import com.nextgenfix.netmergepro.model.ThemeMode
import java.util.Locale

object MetricFormatter {
    fun formatSpeedMbps(bps: Long?, unavailableText: String): String {
        if (bps == null) return unavailableText
        val mbps = bps / 1_000_000.0
        return String.format(Locale.US, "%.1f Mbps", mbps)
    }

    fun formatSpeedBps(bps: Long): String = when {
        bps >= 1_000_000L -> String.format(Locale.US, "%.2f Mbps", bps / 1_000_000.0)
        bps >= 1_000L -> String.format(Locale.US, "%.0f kbps", bps / 1_000.0)
        else -> "$bps bps"
    }

    fun formatBytes(bytes: Long?, unavailableText: String): String {
        if (bytes == null) return unavailableText
        return when {
            bytes >= 1_073_741_824L -> String.format(Locale.US, "%.2f GB", bytes / 1_073_741_824.0)
            bytes >= 1_048_576L -> String.format(Locale.US, "%.1f MB", bytes / 1_048_576.0)
            bytes >= 1_024L -> String.format(Locale.US, "%.0f KB", bytes / 1_024.0)
            else -> "$bytes B"
        }
    }

    fun formatDuration(totalSeconds: Long): String {
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
    }
}

@get:StringRes
val ThemeMode.labelRes: Int
    get() = when (this) {
        ThemeMode.SYSTEM -> R.string.settings_theme_auto
        ThemeMode.DARK -> R.string.settings_theme_dark
        ThemeMode.LIGHT -> R.string.settings_theme_light
    }

@get:StringRes
val NetworkType.labelRes: Int
    get() = when (this) {
        NetworkType.WIFI -> R.string.network_wifi
        NetworkType.MOBILE -> R.string.network_mobile
        NetworkType.ETHERNET -> R.string.network_ethernet
    }

@get:StringRes
val NetworkType.placeholderPrimaryRes: Int
    get() = when (this) {
        NetworkType.WIFI -> R.string.network_wifi_placeholder
        NetworkType.MOBILE -> R.string.network_mobile_placeholder
        NetworkType.ETHERNET -> R.string.network_ethernet_placeholder
    }

@get:StringRes
val NetworkType.placeholderSecondaryRes: Int
    get() = when (this) {
        NetworkType.WIFI -> R.string.network_wifi_signal_placeholder
        NetworkType.MOBILE -> R.string.network_mobile_rat_placeholder
        NetworkType.ETHERNET -> R.string.network_ethernet_link_placeholder
    }

@get:StringRes
val NetworkType.switchContentDescriptionRes: Int
    get() = when (this) {
        NetworkType.WIFI -> R.string.cd_wifi_switch
        NetworkType.MOBILE -> R.string.cd_mobile_switch
        NetworkType.ETHERNET -> R.string.cd_ethernet_switch
    }

@get:StringRes
val ConnectionState.labelRes: Int
    get() = when (this) {
        ConnectionState.CONNECTED -> R.string.status_connected
        ConnectionState.CONNECTED_NO_INTERNET -> R.string.status_connected_no_internet
        ConnectionState.AVAILABLE -> R.string.status_available
        ConnectionState.DISCONNECTED -> R.string.status_disconnected
        ConnectionState.UNKNOWN -> R.string.status_unknown
        ConnectionState.PERMISSION_REQUIRED -> R.string.status_permission_required
        ConnectionState.UNAVAILABLE -> R.string.status_unavailable
        ConnectionState.ERROR -> R.string.status_error
    }

@get:StringRes
val LoadBalancingMode.titleRes: Int
    get() = when (this) {
        LoadBalancingMode.SMART -> R.string.mode_smart_title
        LoadBalancingMode.EQUAL -> R.string.mode_equal_title
        LoadBalancingMode.PRIORITY -> R.string.mode_priority_title
        LoadBalancingMode.SPEED -> R.string.mode_speed_title
        LoadBalancingMode.STABILITY -> R.string.mode_stability_title
    }

@get:StringRes
val LoadBalancingMode.descriptionRes: Int
    get() = when (this) {
        LoadBalancingMode.SMART -> R.string.mode_smart_desc
        LoadBalancingMode.EQUAL -> R.string.mode_equal_desc
        LoadBalancingMode.PRIORITY -> R.string.mode_priority_desc
        LoadBalancingMode.SPEED -> R.string.mode_speed_desc
        LoadBalancingMode.STABILITY -> R.string.mode_stability_desc
    }

@get:StringRes
val MonitoringInterval.labelRes: Int
    get() = when (this) {
        MonitoringInterval.MS_500 -> R.string.settings_interval_500ms
        MonitoringInterval.SEC_1 -> R.string.settings_interval_1s
        MonitoringInterval.SEC_2 -> R.string.settings_interval_2s
        MonitoringInterval.SEC_5 -> R.string.settings_interval_5s
    }

@get:StringRes
val SchedulingMode.titleRes: Int
    get() = when (this) {
        SchedulingMode.PRIORITY -> R.string.sched_priority_title
        SchedulingMode.WEIGHTED -> R.string.sched_weighted_title
        SchedulingMode.BALANCED -> R.string.sched_balanced_title
        SchedulingMode.WIFI_FIRST -> R.string.sched_wifi_first_title
        SchedulingMode.CELLULAR_FIRST -> R.string.sched_cellular_first_title
    }

@get:StringRes
val SchedulingMode.descriptionRes: Int
    get() = when (this) {
        SchedulingMode.PRIORITY -> R.string.sched_priority_desc
        SchedulingMode.WEIGHTED -> R.string.sched_weighted_desc
        SchedulingMode.BALANCED -> R.string.sched_balanced_desc
        SchedulingMode.WIFI_FIRST -> R.string.sched_wifi_first_desc
        SchedulingMode.CELLULAR_FIRST -> R.string.sched_cellular_first_desc
    }

@get:StringRes
val com.nextgenfix.netmergepro.model.NetworkHealthState.labelRes: Int
    get() = when (this) {
        com.nextgenfix.netmergepro.model.NetworkHealthState.HEALTHY -> R.string.health_healthy
        com.nextgenfix.netmergepro.model.NetworkHealthState.DEGRADED -> R.string.health_degraded
        com.nextgenfix.netmergepro.model.NetworkHealthState.UNHEALTHY -> R.string.health_unhealthy
    }

@get:StringRes
val DataWarningThreshold.labelRes: Int
    get() = when (this) {
        DataWarningThreshold.OFF -> R.string.settings_data_warning_off
        DataWarningThreshold.GB_1 -> R.string.settings_data_warning_1gb
        DataWarningThreshold.GB_5 -> R.string.settings_data_warning_5gb
        DataWarningThreshold.GB_10 -> R.string.settings_data_warning_10gb
        DataWarningThreshold.GB_25 -> R.string.settings_data_warning_25gb
        DataWarningThreshold.GB_50 -> R.string.settings_data_warning_50gb
    }

@get:StringRes
val com.nextgenfix.netmergepro.model.AppNetworkPreference.labelRes: Int
    get() = when (this) {
        com.nextgenfix.netmergepro.model.AppNetworkPreference.AUTO -> R.string.apps_pref_auto
        com.nextgenfix.netmergepro.model.AppNetworkPreference.WIFI_PREFERRED -> R.string.apps_pref_wifi
        com.nextgenfix.netmergepro.model.AppNetworkPreference.CELLULAR_PREFERRED -> R.string.apps_pref_cellular
        com.nextgenfix.netmergepro.model.AppNetworkPreference.ETHERNET_PREFERRED -> R.string.apps_pref_ethernet
    }

@get:StringRes
val com.nextgenfix.netmergepro.model.AppFilterMode.labelRes: Int
    get() = when (this) {
        com.nextgenfix.netmergepro.model.AppFilterMode.ALL -> R.string.apps_filter_all
        com.nextgenfix.netmergepro.model.AppFilterMode.USER -> R.string.apps_filter_user
        com.nextgenfix.netmergepro.model.AppFilterMode.SYSTEM -> R.string.apps_filter_system
    }

@get:StringRes
val com.nextgenfix.netmergepro.model.TrafficPriority.labelRes: Int
    get() = when (this) {
        com.nextgenfix.netmergepro.model.TrafficPriority.CRITICAL -> R.string.traffic_priority_critical
        com.nextgenfix.netmergepro.model.TrafficPriority.HIGH -> R.string.traffic_priority_high
        com.nextgenfix.netmergepro.model.TrafficPriority.NORMAL -> R.string.traffic_priority_normal
        com.nextgenfix.netmergepro.model.TrafficPriority.LOW -> R.string.traffic_priority_low
    }

@get:StringRes
val com.nextgenfix.netmergepro.model.TrafficProtocolFilter.labelRes: Int
    get() = when (this) {
        com.nextgenfix.netmergepro.model.TrafficProtocolFilter.ANY -> R.string.traffic_proto_any
        com.nextgenfix.netmergepro.model.TrafficProtocolFilter.TCP -> R.string.traffic_proto_tcp
        com.nextgenfix.netmergepro.model.TrafficProtocolFilter.UDP -> R.string.traffic_proto_udp
        com.nextgenfix.netmergepro.model.TrafficProtocolFilter.DNS -> R.string.traffic_proto_dns
    }

@get:StringRes
val com.nextgenfix.netmergepro.model.TrafficCategory.labelRes: Int
    get() = when (this) {
        com.nextgenfix.netmergepro.model.TrafficCategory.DNS -> R.string.traffic_cat_dns
        com.nextgenfix.netmergepro.model.TrafficCategory.TCP_WEB -> R.string.traffic_cat_tcp_web
        com.nextgenfix.netmergepro.model.TrafficCategory.TCP_OTHER -> R.string.traffic_cat_tcp_other
        com.nextgenfix.netmergepro.model.TrafficCategory.UDP_OTHER -> R.string.traffic_cat_udp_other
    }

@get:StringRes
val com.nextgenfix.netmergepro.model.BandwidthLimitUnit.labelRes: Int
    get() = when (this) {
        com.nextgenfix.netmergepro.model.BandwidthLimitUnit.KBPS -> R.string.traffic_unit_kbps
        com.nextgenfix.netmergepro.model.BandwidthLimitUnit.MBPS -> R.string.traffic_unit_mbps
    }

@get:StringRes
val com.nextgenfix.netmergepro.model.ConnectionResult.labelRes: Int
    get() = when (this) {
        com.nextgenfix.netmergepro.model.ConnectionResult.COMPLETED -> R.string.traffic_result_completed
        com.nextgenfix.netmergepro.model.ConnectionResult.CLOSED_BY_USER -> R.string.traffic_result_closed_by_user
        com.nextgenfix.netmergepro.model.ConnectionResult.NETWORK_LOST -> R.string.traffic_result_network_lost
        com.nextgenfix.netmergepro.model.ConnectionResult.PROTECT_FAILED -> R.string.traffic_result_protect_failed
        com.nextgenfix.netmergepro.model.ConnectionResult.BIND_FAILED -> R.string.traffic_result_bind_failed
        com.nextgenfix.netmergepro.model.ConnectionResult.CONNECT_FAILED -> R.string.traffic_result_connect_failed
        com.nextgenfix.netmergepro.model.ConnectionResult.IO_ERROR -> R.string.traffic_result_io_error
        com.nextgenfix.netmergepro.model.ConnectionResult.TIMEOUT -> R.string.traffic_result_timeout
    }

@get:StringRes
val com.nextgenfix.netmergepro.model.LogLevel.labelRes: Int
    get() = when (this) {
        com.nextgenfix.netmergepro.model.LogLevel.MINIMAL -> R.string.settings_log_minimal
        com.nextgenfix.netmergepro.model.LogLevel.STANDARD -> R.string.settings_log_standard
        com.nextgenfix.netmergepro.model.LogLevel.VERBOSE -> R.string.settings_log_verbose
    }

@get:StringRes
val com.nextgenfix.netmergepro.model.RetentionDays.labelRes: Int
    get() = when (this) {
        com.nextgenfix.netmergepro.model.RetentionDays.DAYS_7 -> R.string.settings_retention_7d
        com.nextgenfix.netmergepro.model.RetentionDays.DAYS_14 -> R.string.settings_retention_14d
        com.nextgenfix.netmergepro.model.RetentionDays.DAYS_30 -> R.string.settings_retention_30d
    }

@get:StringRes
val com.nextgenfix.netmergepro.model.FailoverSensitivity.labelRes: Int
    get() = when (this) {
        com.nextgenfix.netmergepro.model.FailoverSensitivity.FAST -> R.string.settings_failover_fast
        com.nextgenfix.netmergepro.model.FailoverSensitivity.BALANCED -> R.string.settings_failover_balanced
        com.nextgenfix.netmergepro.model.FailoverSensitivity.CONSERVATIVE -> R.string.settings_failover_conservative
    }

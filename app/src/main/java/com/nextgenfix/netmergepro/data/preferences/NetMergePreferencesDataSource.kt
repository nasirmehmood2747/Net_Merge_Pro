package com.nextgenfix.netmergepro.data.preferences

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.nextgenfix.netmergepro.model.AnalyticsCodec
import com.nextgenfix.netmergepro.model.AppRoutingCodec
import com.nextgenfix.netmergepro.model.AppRoutingConfig
import com.nextgenfix.netmergepro.model.AppVpnRoutingMode
import com.nextgenfix.netmergepro.model.ConnectionHistoryCodec
import com.nextgenfix.netmergepro.model.ConnectionHistoryEntry
import com.nextgenfix.netmergepro.model.DataWarningThreshold
import com.nextgenfix.netmergepro.model.FailoverSensitivity
import com.nextgenfix.netmergepro.model.LoadBalancingMode
import com.nextgenfix.netmergepro.model.LogLevel
import com.nextgenfix.netmergepro.model.MonitoringInterval
import com.nextgenfix.netmergepro.model.NetMergePreferences
import com.nextgenfix.netmergepro.model.NetworkType
import com.nextgenfix.netmergepro.model.RetentionDays
import com.nextgenfix.netmergepro.model.SchedulingMode
import com.nextgenfix.netmergepro.model.ThemeMode
import com.nextgenfix.netmergepro.model.TrafficRulesCodec
import com.nextgenfix.netmergepro.model.TrafficRulesConfig
import com.nextgenfix.netmergepro.model.UsageAlertConfig
import com.nextgenfix.netmergepro.model.UsageAlertConfigCodec
import com.nextgenfix.netmergepro.model.UsageAnalyticsSnapshot
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import java.io.IOException

private const val DATASTORE_NAME = "netmergepro_preferences"

val Context.netMergeDataStore: DataStore<Preferences> by preferencesDataStore(
    name = DATASTORE_NAME
)

/**
 * Jetpack DataStore Preferences data source for persisting NetMergePro user configuration.
 */
class NetMergePreferencesDataSource(
    private val dataStore: DataStore<Preferences>
) {
    private object Keys {
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val LOAD_BALANCING_MODE = stringPreferencesKey("load_balancing_mode")
        val SCHEDULING_MODE = stringPreferencesKey("scheduling_mode")
        val PRIORITY_NETWORK = stringPreferencesKey("priority_network")
        val WIFI_ENABLED = booleanPreferencesKey("wifi_enabled")
        val MOBILE_ENABLED = booleanPreferencesKey("mobile_enabled")
        val ETHERNET_ENABLED = booleanPreferencesKey("ethernet_enabled")
        val WIFI_WEIGHT = intPreferencesKey("wifi_weight")
        val MOBILE_WEIGHT = intPreferencesKey("mobile_weight")
        val ETHERNET_WEIGHT = intPreferencesKey("ethernet_weight")
        val WIFI_PRIORITY = intPreferencesKey("wifi_priority")
        val MOBILE_PRIORITY = intPreferencesKey("mobile_priority")
        val ETHERNET_PRIORITY = intPreferencesKey("ethernet_priority")
        val MONITORING_INTERVAL_MS = longPreferencesKey("monitoring_interval_ms")
        val BATTERY_SAVER_ENABLED = booleanPreferencesKey("battery_saver_enabled")
        val DATA_WARNING_GB = intPreferencesKey("data_warning_threshold_gb")
        val APP_VPN_ROUTING_MODE = stringPreferencesKey("app_vpn_routing_mode")
        val APP_ROUTING_RULES = stringPreferencesKey("app_routing_rules")
        val TRAFFIC_RULES_CONFIG = stringPreferencesKey("traffic_rules_config")
        val CONNECTION_HISTORY_LOG = stringPreferencesKey("connection_history_log")
        val USAGE_ALERT_CONFIG = stringPreferencesKey("usage_alert_config")
        val ANALYTICS_SNAPSHOT = stringPreferencesKey("analytics_snapshot")
        val DYNAMIC_COLOR_ENABLED = booleanPreferencesKey("dynamic_color_enabled")
        val ONBOARDING_COMPLETED = booleanPreferencesKey("onboarding_completed")
        val COMPACT_DASHBOARD = booleanPreferencesKey("compact_dashboard")
        val AUTO_RECONNECT_ENABLED = booleanPreferencesKey("auto_reconnect_enabled")
        val NOTIFICATIONS_ENABLED = booleanPreferencesKey("notifications_enabled")
        val SHOW_TRAFFIC_IN_NOTIFICATION = booleanPreferencesKey("show_traffic_in_notification")
        val CUSTOM_DNS_PRIMARY = stringPreferencesKey("custom_dns_primary")
        val FAILOVER_SENSITIVITY = stringPreferencesKey("failover_sensitivity")
        val STATS_RETENTION_DAYS = intPreferencesKey("stats_retention_days")
        val LOG_LEVEL = stringPreferencesKey("log_level")
    }

    val preferencesFlow: Flow<NetMergePreferences> = dataStore.data
        .catch { exception ->
            if (exception is IOException) {
                emit(emptyPreferences())
            } else {
                throw exception
            }
        }
        .map { prefs ->
            NetMergePreferences(
                themeMode = ThemeMode.fromKey(prefs[Keys.THEME_MODE]),
                loadBalancingMode = LoadBalancingMode.fromKey(prefs[Keys.LOAD_BALANCING_MODE]),
                schedulingMode = SchedulingMode.fromKey(prefs[Keys.SCHEDULING_MODE]),
                priorityNetwork = NetworkType.fromKey(prefs[Keys.PRIORITY_NETWORK]),
                wifiEnabled = prefs[Keys.WIFI_ENABLED] ?: true,
                mobileEnabled = prefs[Keys.MOBILE_ENABLED] ?: true,
                ethernetEnabled = prefs[Keys.ETHERNET_ENABLED] ?: true,
                wifiWeight = (prefs[Keys.WIFI_WEIGHT] ?: NetMergePreferences.DEFAULT_WIFI_WEIGHT)
                    .coerceIn(NetMergePreferences.MIN_WEIGHT, NetMergePreferences.MAX_WEIGHT),
                mobileWeight = (prefs[Keys.MOBILE_WEIGHT] ?: NetMergePreferences.DEFAULT_MOBILE_WEIGHT)
                    .coerceIn(NetMergePreferences.MIN_WEIGHT, NetMergePreferences.MAX_WEIGHT),
                ethernetWeight = (prefs[Keys.ETHERNET_WEIGHT] ?: NetMergePreferences.DEFAULT_ETHERNET_WEIGHT)
                    .coerceIn(NetMergePreferences.MIN_WEIGHT, NetMergePreferences.MAX_WEIGHT),
                wifiPriority = (prefs[Keys.WIFI_PRIORITY] ?: NetMergePreferences.DEFAULT_WIFI_PRIORITY)
                    .coerceIn(0, 10),
                mobilePriority = (prefs[Keys.MOBILE_PRIORITY] ?: NetMergePreferences.DEFAULT_MOBILE_PRIORITY)
                    .coerceIn(0, 10),
                ethernetPriority = (prefs[Keys.ETHERNET_PRIORITY] ?: NetMergePreferences.DEFAULT_ETHERNET_PRIORITY)
                    .coerceIn(0, 10),
                monitoringInterval = MonitoringInterval.fromMillis(prefs[Keys.MONITORING_INTERVAL_MS]),
                batterySaverEnabled = prefs[Keys.BATTERY_SAVER_ENABLED] ?: false,
                dataWarningThreshold = DataWarningThreshold.fromGb(prefs[Keys.DATA_WARNING_GB]),
                appRoutingConfig = AppRoutingConfig(
                    vpnRoutingMode = AppVpnRoutingMode.fromKey(prefs[Keys.APP_VPN_ROUTING_MODE]),
                    rules = AppRoutingCodec.decodeRules(prefs[Keys.APP_ROUTING_RULES])
                ).normalized(),
                trafficRulesConfig = TrafficRulesCodec.decode(prefs[Keys.TRAFFIC_RULES_CONFIG]),
                usageAlertConfig = UsageAlertConfigCodec.decode(prefs[Keys.USAGE_ALERT_CONFIG]),
                dynamicColorEnabled = prefs[Keys.DYNAMIC_COLOR_ENABLED] ?: false,
                onboardingCompleted = prefs[Keys.ONBOARDING_COMPLETED] ?: false,
                compactDashboard = prefs[Keys.COMPACT_DASHBOARD] ?: false,
                autoReconnectEnabled = prefs[Keys.AUTO_RECONNECT_ENABLED] ?: false,
                notificationsEnabled = prefs[Keys.NOTIFICATIONS_ENABLED] ?: true,
                showTrafficInNotification = prefs[Keys.SHOW_TRAFFIC_IN_NOTIFICATION] ?: true,
                customDnsPrimary = prefs[Keys.CUSTOM_DNS_PRIMARY].orEmpty(),
                failoverSensitivity = FailoverSensitivity.fromKey(prefs[Keys.FAILOVER_SENSITIVITY]),
                statsRetentionDays = RetentionDays.fromDays(prefs[Keys.STATS_RETENTION_DAYS]),
                logLevel = LogLevel.fromKey(prefs[Keys.LOG_LEVEL])
            )
        }

    val connectionHistoryFlow: Flow<List<ConnectionHistoryEntry>> = dataStore.data
        .catch { exception ->
            if (exception is IOException) {
                emit(emptyPreferences())
            } else {
                throw exception
            }
        }
        .map { prefs ->
            ConnectionHistoryCodec.decode(prefs[Keys.CONNECTION_HISTORY_LOG])
        }

    val analyticsSnapshotFlow: Flow<UsageAnalyticsSnapshot> = dataStore.data
        .catch { exception ->
            if (exception is IOException) {
                emit(emptyPreferences())
            } else {
                throw exception
            }
        }
        .map { prefs ->
            AnalyticsCodec.decode(prefs[Keys.ANALYTICS_SNAPSHOT])
        }

    suspend fun setThemeMode(mode: ThemeMode) {
        dataStore.edit { it[Keys.THEME_MODE] = mode.storageKey }
    }

    suspend fun setLoadBalancingMode(mode: LoadBalancingMode) {
        dataStore.edit { it[Keys.LOAD_BALANCING_MODE] = mode.storageKey }
    }

    suspend fun setPriorityNetwork(networkType: NetworkType) {
        dataStore.edit { it[Keys.PRIORITY_NETWORK] = networkType.storageKey }
    }

    suspend fun setNetworkEnabled(type: NetworkType, enabled: Boolean) {
        dataStore.edit { prefs ->
            when (type) {
                NetworkType.WIFI -> prefs[Keys.WIFI_ENABLED] = enabled
                NetworkType.MOBILE -> prefs[Keys.MOBILE_ENABLED] = enabled
                NetworkType.ETHERNET -> prefs[Keys.ETHERNET_ENABLED] = enabled
            }
        }
    }

    suspend fun setSchedulingMode(mode: SchedulingMode) {
        dataStore.edit { it[Keys.SCHEDULING_MODE] = mode.storageKey }
    }

    suspend fun setNetworkWeight(type: NetworkType, weight: Int) {
        val clamped = weight.coerceIn(NetMergePreferences.MIN_WEIGHT, NetMergePreferences.MAX_WEIGHT)
        dataStore.edit { prefs ->
            when (type) {
                NetworkType.WIFI -> prefs[Keys.WIFI_WEIGHT] = clamped
                NetworkType.MOBILE -> prefs[Keys.MOBILE_WEIGHT] = clamped
                NetworkType.ETHERNET -> prefs[Keys.ETHERNET_WEIGHT] = clamped
            }
        }
    }

    suspend fun setNetworkPriority(type: NetworkType, priority: Int) {
        val clamped = priority.coerceIn(0, 10)
        dataStore.edit { prefs ->
            when (type) {
                NetworkType.WIFI -> prefs[Keys.WIFI_PRIORITY] = clamped
                NetworkType.MOBILE -> prefs[Keys.MOBILE_PRIORITY] = clamped
                NetworkType.ETHERNET -> prefs[Keys.ETHERNET_PRIORITY] = clamped
            }
        }
    }

    suspend fun setMonitoringInterval(interval: MonitoringInterval) {
        dataStore.edit { it[Keys.MONITORING_INTERVAL_MS] = interval.intervalMs }
    }

    suspend fun setBatterySaverEnabled(enabled: Boolean) {
        dataStore.edit { it[Keys.BATTERY_SAVER_ENABLED] = enabled }
    }

    suspend fun setDataWarningThreshold(threshold: DataWarningThreshold) {
        dataStore.edit { it[Keys.DATA_WARNING_GB] = threshold.thresholdGb }
    }

    suspend fun saveAppRoutingConfig(config: AppRoutingConfig, selfPackageName: String? = null) {
        val normalized = config.normalized(selfPackageName)
        dataStore.edit { prefs ->
            prefs[Keys.APP_VPN_ROUTING_MODE] = normalized.vpnRoutingMode.storageKey
            prefs[Keys.APP_ROUTING_RULES] = AppRoutingCodec.encodeRules(normalized.rules)
        }
    }

    suspend fun resetAppRoutingConfig() {
        dataStore.edit { prefs ->
            prefs[Keys.APP_VPN_ROUTING_MODE] = AppVpnRoutingMode.EXCLUDE_MODE.storageKey
            prefs[Keys.APP_ROUTING_RULES] = ""
        }
    }

    suspend fun pruneUninstalledAppRules(installedPackages: Set<String>): List<String> {
        var removed: List<String> = emptyList()
        dataStore.edit { prefs ->
            val current = AppRoutingConfig(
                vpnRoutingMode = AppVpnRoutingMode.fromKey(prefs[Keys.APP_VPN_ROUTING_MODE]),
                rules = AppRoutingCodec.decodeRules(prefs[Keys.APP_ROUTING_RULES])
            )
            val (cleaned, pruned) = current.pruneUninstalled(installedPackages)
            removed = pruned
            prefs[Keys.APP_ROUTING_RULES] = AppRoutingCodec.encodeRules(cleaned.rules)
        }
        return removed
    }

    suspend fun saveTrafficRulesConfig(config: TrafficRulesConfig) {
        dataStore.edit { prefs ->
            prefs[Keys.TRAFFIC_RULES_CONFIG] = TrafficRulesCodec.encode(config)
        }
    }

    suspend fun saveConnectionHistory(entries: List<ConnectionHistoryEntry>) {
        dataStore.edit { prefs ->
            prefs[Keys.CONNECTION_HISTORY_LOG] = ConnectionHistoryCodec.encode(entries)
        }
    }

    suspend fun clearConnectionHistory() {
        dataStore.edit { prefs ->
            prefs[Keys.CONNECTION_HISTORY_LOG] = ""
        }
    }

    suspend fun saveUsageAlertConfig(config: UsageAlertConfig) {
        dataStore.edit { prefs ->
            prefs[Keys.USAGE_ALERT_CONFIG] = UsageAlertConfigCodec.encode(config)
        }
    }

    suspend fun saveAnalyticsSnapshot(snapshot: UsageAnalyticsSnapshot) {
        dataStore.edit { prefs ->
            prefs[Keys.ANALYTICS_SNAPSHOT] = AnalyticsCodec.encode(snapshot)
        }
    }

    suspend fun clearAnalyticsHistory() {
        dataStore.edit { prefs ->
            prefs[Keys.ANALYTICS_SNAPSHOT] = ""
        }
    }

    suspend fun clearAlertHistory() {
        dataStore.edit { prefs ->
            val current = AnalyticsCodec.decode(prefs[Keys.ANALYTICS_SNAPSHOT])
            prefs[Keys.ANALYTICS_SNAPSHOT] = AnalyticsCodec.encode(
                current.copy(alertHistory = emptyList(), firedAlertKeys = emptySet())
            )
        }
    }

    suspend fun setDynamicColorEnabled(enabled: Boolean) {
        dataStore.edit { it[Keys.DYNAMIC_COLOR_ENABLED] = enabled }
    }

    suspend fun setOnboardingCompleted(completed: Boolean) {
        dataStore.edit { it[Keys.ONBOARDING_COMPLETED] = completed }
    }

    suspend fun setCompactDashboard(enabled: Boolean) {
        dataStore.edit { it[Keys.COMPACT_DASHBOARD] = enabled }
    }

    suspend fun setAutoReconnectEnabled(enabled: Boolean) {
        dataStore.edit { it[Keys.AUTO_RECONNECT_ENABLED] = enabled }
    }

    suspend fun setNotificationsEnabled(enabled: Boolean) {
        dataStore.edit { it[Keys.NOTIFICATIONS_ENABLED] = enabled }
    }

    suspend fun setShowTrafficInNotification(enabled: Boolean) {
        dataStore.edit { it[Keys.SHOW_TRAFFIC_IN_NOTIFICATION] = enabled }
    }

    suspend fun setCustomDnsPrimary(dns: String) {
        dataStore.edit { it[Keys.CUSTOM_DNS_PRIMARY] = dns.trim() }
    }

    suspend fun setFailoverSensitivity(sensitivity: FailoverSensitivity) {
        dataStore.edit { it[Keys.FAILOVER_SENSITIVITY] = sensitivity.storageKey }
    }

    suspend fun setStatsRetentionDays(retention: RetentionDays) {
        dataStore.edit { it[Keys.STATS_RETENTION_DAYS] = retention.days }
    }

    suspend fun setLogLevel(level: LogLevel) {
        dataStore.edit { it[Keys.LOG_LEVEL] = level.storageKey }
    }
}

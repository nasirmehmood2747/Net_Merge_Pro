package com.nextgenfix.netmergepro.data.repository

import com.nextgenfix.netmergepro.data.preferences.NetMergePreferencesDataSource
import com.nextgenfix.netmergepro.model.AppRoutingConfig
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
import com.nextgenfix.netmergepro.model.TrafficRulesConfig
import com.nextgenfix.netmergepro.model.UsageAlertConfig
import com.nextgenfix.netmergepro.model.UsageAnalyticsSnapshot
import kotlinx.coroutines.flow.Flow

/**
 * Repository abstracting persisted user preferences.
 */
interface PreferencesRepository {
    val preferences: Flow<NetMergePreferences>
    val connectionHistory: Flow<List<ConnectionHistoryEntry>>
    val analyticsSnapshot: Flow<UsageAnalyticsSnapshot>

    suspend fun setThemeMode(mode: ThemeMode)
    suspend fun setLoadBalancingMode(mode: LoadBalancingMode)
    suspend fun setSchedulingMode(mode: SchedulingMode)
    suspend fun setPriorityNetwork(networkType: NetworkType)
    suspend fun setNetworkEnabled(type: NetworkType, enabled: Boolean)
    suspend fun setNetworkWeight(type: NetworkType, weight: Int)
    suspend fun setNetworkPriority(type: NetworkType, priority: Int)
    suspend fun setMonitoringInterval(interval: MonitoringInterval)
    suspend fun setBatterySaverEnabled(enabled: Boolean)
    suspend fun setDataWarningThreshold(threshold: DataWarningThreshold)
    suspend fun saveAppRoutingConfig(config: AppRoutingConfig, selfPackageName: String? = null)
    suspend fun resetAppRoutingConfig()
    suspend fun pruneUninstalledAppRules(installedPackages: Set<String>): List<String>
    suspend fun saveTrafficRulesConfig(config: TrafficRulesConfig)
    suspend fun saveConnectionHistory(entries: List<ConnectionHistoryEntry>)
    suspend fun clearConnectionHistory()
    suspend fun saveUsageAlertConfig(config: UsageAlertConfig)
    suspend fun saveAnalyticsSnapshot(snapshot: UsageAnalyticsSnapshot)
    suspend fun clearAnalyticsHistory()
    suspend fun clearAlertHistory()
    suspend fun setDynamicColorEnabled(enabled: Boolean)
    suspend fun setOnboardingCompleted(completed: Boolean)
    suspend fun setCompactDashboard(enabled: Boolean)
    suspend fun setAutoReconnectEnabled(enabled: Boolean)
    suspend fun setNotificationsEnabled(enabled: Boolean)
    suspend fun setShowTrafficInNotification(enabled: Boolean)
    suspend fun setCustomDnsPrimary(dns: String)
    suspend fun setFailoverSensitivity(sensitivity: FailoverSensitivity)
    suspend fun setStatsRetentionDays(retention: RetentionDays)
    suspend fun setLogLevel(level: LogLevel)
}

class DefaultPreferencesRepository(
    private val dataSource: NetMergePreferencesDataSource
) : PreferencesRepository {

    override val preferences: Flow<NetMergePreferences> = dataSource.preferencesFlow
    override val connectionHistory: Flow<List<ConnectionHistoryEntry>> = dataSource.connectionHistoryFlow
    override val analyticsSnapshot: Flow<UsageAnalyticsSnapshot> = dataSource.analyticsSnapshotFlow

    override suspend fun setThemeMode(mode: ThemeMode) = dataSource.setThemeMode(mode)

    override suspend fun setLoadBalancingMode(mode: LoadBalancingMode) =
        dataSource.setLoadBalancingMode(mode)

    override suspend fun setSchedulingMode(mode: SchedulingMode) =
        dataSource.setSchedulingMode(mode)

    override suspend fun setPriorityNetwork(networkType: NetworkType) =
        dataSource.setPriorityNetwork(networkType)

    override suspend fun setNetworkEnabled(type: NetworkType, enabled: Boolean) =
        dataSource.setNetworkEnabled(type, enabled)

    override suspend fun setNetworkWeight(type: NetworkType, weight: Int) =
        dataSource.setNetworkWeight(type, weight)

    override suspend fun setNetworkPriority(type: NetworkType, priority: Int) =
        dataSource.setNetworkPriority(type, priority)

    override suspend fun setMonitoringInterval(interval: MonitoringInterval) =
        dataSource.setMonitoringInterval(interval)

    override suspend fun setBatterySaverEnabled(enabled: Boolean) =
        dataSource.setBatterySaverEnabled(enabled)

    override suspend fun setDataWarningThreshold(threshold: DataWarningThreshold) =
        dataSource.setDataWarningThreshold(threshold)

    override suspend fun saveAppRoutingConfig(config: AppRoutingConfig, selfPackageName: String?) =
        dataSource.saveAppRoutingConfig(config, selfPackageName)

    override suspend fun resetAppRoutingConfig() =
        dataSource.resetAppRoutingConfig()

    override suspend fun pruneUninstalledAppRules(installedPackages: Set<String>): List<String> =
        dataSource.pruneUninstalledAppRules(installedPackages)

    override suspend fun saveTrafficRulesConfig(config: TrafficRulesConfig) =
        dataSource.saveTrafficRulesConfig(config)

    override suspend fun saveConnectionHistory(entries: List<ConnectionHistoryEntry>) =
        dataSource.saveConnectionHistory(entries)

    override suspend fun clearConnectionHistory() =
        dataSource.clearConnectionHistory()

    override suspend fun saveUsageAlertConfig(config: UsageAlertConfig) =
        dataSource.saveUsageAlertConfig(config)

    override suspend fun saveAnalyticsSnapshot(snapshot: UsageAnalyticsSnapshot) =
        dataSource.saveAnalyticsSnapshot(snapshot)

    override suspend fun clearAnalyticsHistory() =
        dataSource.clearAnalyticsHistory()

    override suspend fun clearAlertHistory() =
        dataSource.clearAlertHistory()

    override suspend fun setDynamicColorEnabled(enabled: Boolean) =
        dataSource.setDynamicColorEnabled(enabled)

    override suspend fun setOnboardingCompleted(completed: Boolean) =
        dataSource.setOnboardingCompleted(completed)

    override suspend fun setCompactDashboard(enabled: Boolean) =
        dataSource.setCompactDashboard(enabled)

    override suspend fun setAutoReconnectEnabled(enabled: Boolean) =
        dataSource.setAutoReconnectEnabled(enabled)

    override suspend fun setNotificationsEnabled(enabled: Boolean) =
        dataSource.setNotificationsEnabled(enabled)

    override suspend fun setShowTrafficInNotification(enabled: Boolean) =
        dataSource.setShowTrafficInNotification(enabled)

    override suspend fun setCustomDnsPrimary(dns: String) =
        dataSource.setCustomDnsPrimary(dns)

    override suspend fun setFailoverSensitivity(sensitivity: FailoverSensitivity) =
        dataSource.setFailoverSensitivity(sensitivity)

    override suspend fun setStatsRetentionDays(retention: RetentionDays) =
        dataSource.setStatsRetentionDays(retention)

    override suspend fun setLogLevel(level: LogLevel) =
        dataSource.setLogLevel(level)
}

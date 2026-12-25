package com.nextgenfix.netmergepro.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.nextgenfix.netmergepro.data.repository.PreferencesRepository
import com.nextgenfix.netmergepro.model.DataWarningThreshold
import com.nextgenfix.netmergepro.model.FailoverSensitivity
import com.nextgenfix.netmergepro.model.LogLevel
import com.nextgenfix.netmergepro.model.MonitoringInterval
import com.nextgenfix.netmergepro.model.NetMergePreferences
import com.nextgenfix.netmergepro.model.NetworkType
import com.nextgenfix.netmergepro.model.RetentionDays
import com.nextgenfix.netmergepro.model.SchedulingMode
import com.nextgenfix.netmergepro.model.ThemeMode
import com.nextgenfix.netmergepro.vpn.engine.Ipv4Address
import com.nextgenfix.netmergepro.vpn.engine.VpnLog
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class SettingsViewModel(
    private val preferencesRepository: PreferencesRepository
) : ViewModel() {

    val preferences: StateFlow<NetMergePreferences> = preferencesRepository.preferences.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = NetMergePreferences()
    )

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch { preferencesRepository.setThemeMode(mode) }
    }

    fun setDynamicColorEnabled(enabled: Boolean) {
        viewModelScope.launch { preferencesRepository.setDynamicColorEnabled(enabled) }
    }

    fun setCompactDashboard(enabled: Boolean) {
        viewModelScope.launch { preferencesRepository.setCompactDashboard(enabled) }
    }

    fun replayOnboarding() {
        viewModelScope.launch { preferencesRepository.setOnboardingCompleted(false) }
    }

    fun setNetworkEnabled(type: NetworkType, enabled: Boolean) {
        viewModelScope.launch { preferencesRepository.setNetworkEnabled(type, enabled) }
    }

    fun setSchedulingMode(mode: SchedulingMode) {
        viewModelScope.launch { preferencesRepository.setSchedulingMode(mode) }
    }

    fun setFailoverSensitivity(sensitivity: FailoverSensitivity) {
        viewModelScope.launch { preferencesRepository.setFailoverSensitivity(sensitivity) }
    }

    fun setNetworkWeight(type: NetworkType, weight: Int) {
        viewModelScope.launch { preferencesRepository.setNetworkWeight(type, weight) }
    }

    fun setNetworkPriority(type: NetworkType, priority: Int) {
        viewModelScope.launch { preferencesRepository.setNetworkPriority(type, priority) }
    }

    fun setAutoReconnectEnabled(enabled: Boolean) {
        viewModelScope.launch { preferencesRepository.setAutoReconnectEnabled(enabled) }
    }

    fun setNotificationsEnabled(enabled: Boolean) {
        viewModelScope.launch { preferencesRepository.setNotificationsEnabled(enabled) }
    }

    fun setShowTrafficInNotification(enabled: Boolean) {
        viewModelScope.launch { preferencesRepository.setShowTrafficInNotification(enabled) }
    }

    fun setCustomDnsPrimary(raw: String): Boolean {
        val trimmed = raw.trim()
        if (trimmed.isNotEmpty() && Ipv4Address.parse(trimmed) == null) {
            return false
        }
        viewModelScope.launch { preferencesRepository.setCustomDnsPrimary(trimmed) }
        return true
    }

    fun setMonitoringInterval(interval: MonitoringInterval) {
        viewModelScope.launch { preferencesRepository.setMonitoringInterval(interval) }
    }

    fun setDataWarningThreshold(threshold: DataWarningThreshold) {
        viewModelScope.launch { preferencesRepository.setDataWarningThreshold(threshold) }
    }

    fun setBatterySaverEnabled(enabled: Boolean) {
        viewModelScope.launch { preferencesRepository.setBatterySaverEnabled(enabled) }
    }

    fun setStatsRetentionDays(retention: RetentionDays) {
        viewModelScope.launch { preferencesRepository.setStatsRetentionDays(retention) }
    }

    fun setLogLevel(level: LogLevel) {
        VpnLog.logLevel = level
        viewModelScope.launch { preferencesRepository.setLogLevel(level) }
    }

    companion object {
        fun factory(
            preferencesRepository: PreferencesRepository
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return SettingsViewModel(preferencesRepository) as T
            }
        }
    }
}

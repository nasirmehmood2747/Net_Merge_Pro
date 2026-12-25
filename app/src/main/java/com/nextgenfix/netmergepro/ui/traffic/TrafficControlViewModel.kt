package com.nextgenfix.netmergepro.ui.traffic

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.nextgenfix.netmergepro.data.repository.PreferencesRepository
import com.nextgenfix.netmergepro.model.ActiveConnectionInfo
import com.nextgenfix.netmergepro.model.BandwidthLimitSpec
import com.nextgenfix.netmergepro.model.ConnectionHistoryEntry
import com.nextgenfix.netmergepro.model.ConnectionResult
import com.nextgenfix.netmergepro.model.NetworkType
import com.nextgenfix.netmergepro.model.TrafficCategory
import com.nextgenfix.netmergepro.model.TrafficPriority
import com.nextgenfix.netmergepro.model.TrafficProtocolFilter
import com.nextgenfix.netmergepro.model.TrafficRule
import com.nextgenfix.netmergepro.model.TrafficRulesConfig
import com.nextgenfix.netmergepro.service.VpnManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID

enum class TrafficControlTab {
    RULES,
    PRIORITIES,
    ACTIVE,
    HISTORY
}

data class TrafficFilterState(
    val activeProtocol: TrafficProtocolFilter = TrafficProtocolFilter.ANY,
    val activeNetwork: NetworkType? = null,
    val activeQuery: String = "",
    val historyProtocol: TrafficProtocolFilter = TrafficProtocolFilter.ANY,
    val historyNetwork: NetworkType? = null,
    val historyResult: ConnectionResult? = null,
    val historyQuery: String = ""
)

data class TrafficControlUiState(
    val selectedTab: TrafficControlTab = TrafficControlTab.RULES,
    val rulesConfig: TrafficRulesConfig = TrafficRulesConfig(),
    val activeConnections: List<ActiveConnectionInfo> = emptyList(),
    val filteredActiveConnections: List<ActiveConnectionInfo> = emptyList(),
    val historyEntries: List<ConnectionHistoryEntry> = emptyList(),
    val filteredHistoryEntries: List<ConnectionHistoryEntry> = emptyList(),
    val filters: TrafficFilterState = TrafficFilterState(),
    val editingRule: TrafficRule? = null,
    val showRuleEditor: Boolean = false,
    val statusBanner: String? = null
)

class TrafficControlViewModel(
    private val preferencesRepository: PreferencesRepository,
    private val vpnManager: VpnManager
) : ViewModel() {

    private val localState = MutableStateFlow(LocalUiState())

    val uiState: StateFlow<TrafficControlUiState> = combine(
        preferencesRepository.preferences,
        preferencesRepository.connectionHistory,
        vpnManager.activeConnections,
        localState
    ) { prefs, history, active, local ->
        val config = prefs.trafficRulesConfig.normalized()
        val f = local.filters
        val filteredActive = active.filter { conn ->
            matchesProtocol(conn.protocol, conn.isDns, f.activeProtocol) &&
                (f.activeNetwork == null || conn.networkType == f.activeNetwork) &&
                matchesQuery(
                    query = f.activeQuery,
                    fields = listOfNotNull(
                        conn.appName,
                        conn.packageName,
                        conn.remoteEndpoint,
                        conn.localEndpoint,
                        conn.appliedRuleName
                    )
                )
        }
        val filteredHistory = history.filter { entry ->
            matchesProtocol(entry.protocol, entry.protocol.startsWith("DNS"), f.historyProtocol) &&
                (f.historyNetwork == null || entry.networkType == f.historyNetwork) &&
                (f.historyResult == null || entry.result == f.historyResult) &&
                matchesQuery(
                    query = f.historyQuery,
                    fields = listOfNotNull(
                        entry.packageName,
                        entry.destinationEndpoint,
                        entry.appliedRuleName,
                        entry.failureReason
                    )
                )
        }
        TrafficControlUiState(
            selectedTab = local.selectedTab,
            rulesConfig = config,
            activeConnections = active,
            filteredActiveConnections = filteredActive,
            historyEntries = history,
            filteredHistoryEntries = filteredHistory,
            filters = f,
            editingRule = local.editingRule,
            showRuleEditor = local.showRuleEditor,
            statusBanner = local.statusBanner
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = TrafficControlUiState()
    )

    fun selectTab(tab: TrafficControlTab) {
        localState.update { it.copy(selectedTab = tab) }
    }

    fun openCreateRule() {
        localState.update { it.copy(editingRule = null, showRuleEditor = true) }
    }

    fun openEditRule(rule: TrafficRule) {
        localState.update { it.copy(editingRule = rule, showRuleEditor = true) }
    }

    fun dismissRuleEditor() {
        localState.update { it.copy(editingRule = null, showRuleEditor = false) }
    }

    fun saveRule(draft: TrafficRule) {
        val current = uiState.value.rulesConfig
        val updatedRules = if (draft.id.isBlank()) {
            val newRule = draft.copy(
                id = "rule-${UUID.randomUUID()}",
                order = current.rules.size
            )
            current.rules + newRule
        } else {
            val idx = current.rules.indexOfFirst { it.id == draft.id }
            if (idx >= 0) {
                current.rules.toMutableList().apply { set(idx, draft) }
            } else {
                current.rules + draft.copy(order = current.rules.size)
            }
        }
        persistConfig(current.copy(rules = updatedRules), "Traffic rule saved.")
        localState.update { it.copy(editingRule = null, showRuleEditor = false) }
    }

    fun toggleRuleEnabled(ruleId: String, enabled: Boolean) {
        val current = uiState.value.rulesConfig
        val updated = current.rules.map { if (it.id == ruleId) it.copy(enabled = enabled) else it }
        persistConfig(current.copy(rules = updated), null)
    }

    fun deleteRule(ruleId: String) {
        val current = uiState.value.rulesConfig
        val updated = current.rules.filterNot { it.id == ruleId }
        persistConfig(current.copy(rules = updated), "Traffic rule deleted.")
        localState.update { it.copy(editingRule = null, showRuleEditor = false) }
    }

    fun moveRuleUp(ruleId: String) {
        reorderRule(ruleId, delta = -1)
    }

    fun moveRuleDown(ruleId: String) {
        reorderRule(ruleId, delta = +1)
    }

    private fun reorderRule(ruleId: String, delta: Int) {
        val current = uiState.value.rulesConfig
        val list = current.rules.toMutableList()
        val index = list.indexOfFirst { it.id == ruleId }
        if (index < 0) return
        val target = index + delta
        if (target !in list.indices) return
        val item = list.removeAt(index)
        list.add(target, item)
        val reindexed = list.mapIndexed { idx, rule -> rule.copy(order = idx) }
        persistConfig(current.copy(rules = reindexed), null)
    }

    fun setCategoryPriority(category: TrafficCategory, priority: TrafficPriority) {
        val current = uiState.value.rulesConfig
        val updated = current.categoryPriorities.toMutableMap().apply { put(category, priority) }
        persistConfig(current.copy(categoryPriorities = updated), null)
    }

    fun setCategoryBandwidthLimit(category: TrafficCategory, limit: BandwidthLimitSpec) {
        val current = uiState.value.rulesConfig
        val updated = current.categoryBandwidthLimits.toMutableMap().apply {
            val clean = limit.normalized()
            if (clean.isUnlimited) remove(category) else put(category, clean)
        }
        persistConfig(current.copy(categoryBandwidthLimits = updated), "Category bandwidth limit updated.")
    }

    fun setGlobalBandwidthLimit(limit: BandwidthLimitSpec) {
        val current = uiState.value.rulesConfig
        persistConfig(current.copy(globalBandwidthLimit = limit.normalized()), "Global bandwidth limit updated.")
    }

    fun setAppPriority(packageName: String, priority: TrafficPriority?) {
        val cleanPkg = packageName.trim()
        if (cleanPkg.isEmpty()) return
        val current = uiState.value.rulesConfig
        val updated = current.appPriorities.toMutableMap().apply {
            if (priority == null) remove(cleanPkg) else put(cleanPkg, priority)
        }
        persistConfig(current.copy(appPriorities = updated), "App priority updated.")
    }

    fun setAppBandwidthLimit(packageName: String, limit: BandwidthLimitSpec) {
        val cleanPkg = packageName.trim()
        if (cleanPkg.isEmpty()) return
        val current = uiState.value.rulesConfig
        val updated = current.appBandwidthLimits.toMutableMap().apply {
            val clean = limit.normalized()
            if (clean.isUnlimited) remove(cleanPkg) else put(cleanPkg, clean)
        }
        persistConfig(current.copy(appBandwidthLimits = updated), "App bandwidth limit updated.")
    }

    fun removeAppOverride(packageName: String) {
        val current = uiState.value.rulesConfig
        val updatedPrio = current.appPriorities.toMutableMap().apply { remove(packageName) }
        val updatedLimits = current.appBandwidthLimits.toMutableMap().apply { remove(packageName) }
        persistConfig(
            current.copy(appPriorities = updatedPrio, appBandwidthLimits = updatedLimits),
            "App override removed."
        )
    }

    fun updateActiveProtocolFilter(filter: TrafficProtocolFilter) {
        localState.update { it.copy(filters = it.filters.copy(activeProtocol = filter)) }
    }

    fun updateActiveNetworkFilter(network: NetworkType?) {
        localState.update { it.copy(filters = it.filters.copy(activeNetwork = network)) }
    }

    fun updateActiveQuery(query: String) {
        localState.update { it.copy(filters = it.filters.copy(activeQuery = query)) }
    }

    fun updateHistoryProtocolFilter(filter: TrafficProtocolFilter) {
        localState.update { it.copy(filters = it.filters.copy(historyProtocol = filter)) }
    }

    fun updateHistoryNetworkFilter(network: NetworkType?) {
        localState.update { it.copy(filters = it.filters.copy(historyNetwork = network)) }
    }

    fun updateHistoryResultFilter(result: ConnectionResult?) {
        localState.update { it.copy(filters = it.filters.copy(historyResult = result)) }
    }

    fun updateHistoryQuery(query: String) {
        localState.update { it.copy(filters = it.filters.copy(historyQuery = query)) }
    }

    fun closeActiveConnection(sessionId: String) {
        val closed = vpnManager.closeActiveConnection(sessionId)
        localState.update {
            it.copy(statusBanner = if (closed) "Session closed safely." else "Session already ended.")
        }
    }

    fun clearHistory() {
        viewModelScope.launch {
            preferencesRepository.clearConnectionHistory()
            localState.update { it.copy(statusBanner = "Connection history cleared.") }
        }
    }

    fun clearBanner() {
        localState.update { it.copy(statusBanner = null) }
    }

    private fun persistConfig(config: TrafficRulesConfig, banner: String?) {
        viewModelScope.launch {
            preferencesRepository.saveTrafficRulesConfig(config.normalized())
            if (banner != null) {
                localState.update { it.copy(statusBanner = banner) }
            }
        }
    }

    private fun matchesProtocol(protocol: String, isDns: Boolean, filter: TrafficProtocolFilter): Boolean {
        return when (filter) {
            TrafficProtocolFilter.ANY -> true
            TrafficProtocolFilter.TCP -> protocol.contains("TCP", ignoreCase = true)
            TrafficProtocolFilter.UDP -> protocol.contains("UDP", ignoreCase = true)
            TrafficProtocolFilter.DNS -> isDns || protocol.contains("DNS", ignoreCase = true)
        }
    }

    private fun matchesQuery(query: String, fields: List<String>): Boolean {
        val needle = query.trim()
        if (needle.isEmpty()) return true
        return fields.any { it.contains(needle, ignoreCase = true) }
    }

    private data class LocalUiState(
        val selectedTab: TrafficControlTab = TrafficControlTab.RULES,
        val filters: TrafficFilterState = TrafficFilterState(),
        val editingRule: TrafficRule? = null,
        val showRuleEditor: Boolean = false,
        val statusBanner: String? = null
    )

    companion object {
        fun factory(
            preferencesRepository: PreferencesRepository,
            vpnManager: VpnManager
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return TrafficControlViewModel(preferencesRepository, vpnManager) as T
            }
        }
    }
}

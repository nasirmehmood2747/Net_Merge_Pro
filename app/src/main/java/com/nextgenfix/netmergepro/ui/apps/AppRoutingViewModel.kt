package com.nextgenfix.netmergepro.ui.apps

import android.graphics.drawable.Drawable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.nextgenfix.netmergepro.data.repository.NetworkRepository
import com.nextgenfix.netmergepro.data.repository.PreferencesRepository
import com.nextgenfix.netmergepro.model.AppFilterMode
import com.nextgenfix.netmergepro.model.AppNetworkPreference
import com.nextgenfix.netmergepro.model.AppRoutingConfig
import com.nextgenfix.netmergepro.model.AppVpnRoutingMode
import com.nextgenfix.netmergepro.model.InstalledAppInfo
import com.nextgenfix.netmergepro.model.VpnStatus
import com.nextgenfix.netmergepro.networking.InstalledAppFilter
import com.nextgenfix.netmergepro.networking.InstalledAppSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class AppRoutingUiState(
    val isLoading: Boolean = true,
    val allApps: List<InstalledAppInfo> = emptyList(),
    val filteredApps: List<InstalledAppInfo> = emptyList(),
    val searchQuery: String = "",
    val filterMode: AppFilterMode = AppFilterMode.ALL,
    val savedConfig: AppRoutingConfig = AppRoutingConfig(),
    val draftConfig: AppRoutingConfig = AppRoutingConfig(),
    val uninstalledRulePackages: List<String> = emptyList(),
    val selfPackageName: String = "",
    val vpnStatus: VpnStatus = VpnStatus.DISCONNECTED,
    val hasUnsavedChanges: Boolean = false,
    val showReconnectDialog: Boolean = false,
    val statusBannerMessage: String? = null,
    val errorMessage: String? = null
) {
    val requiresReconnectToApply: Boolean
        get() = vpnStatus == VpnStatus.CONNECTED || vpnStatus == VpnStatus.STARTING

    val isIncludeModeEmptyInvalid: Boolean
        get() = draftConfig.vpnRoutingMode == AppVpnRoutingMode.INCLUDE_MODE &&
            draftConfig.effectiveAllowedPackages(
                allApps.map { it.packageName }.toSet(),
                selfPackageName
            ).isEmpty()

    val unsavedChangeCount: Int
        get() {
            var diff = if (savedConfig.vpnRoutingMode != draftConfig.vpnRoutingMode) 1 else 0
            val allKeys = savedConfig.rules.keys + draftConfig.rules.keys
            diff += allKeys.count { pkg -> savedConfig.rules[pkg] != draftConfig.rules[pkg] }
            return diff
        }
}

class AppRoutingViewModel(
    private val appSource: InstalledAppSource,
    private val preferencesRepository: PreferencesRepository,
    private val networkRepository: NetworkRepository
) : ViewModel() {

    private val _searchQuery = MutableStateFlow("")
    private val _filterMode = MutableStateFlow(AppFilterMode.ALL)
    private val _isLoading = MutableStateFlow(true)
    private val _installedApps = MutableStateFlow<List<InstalledAppInfo>>(emptyList())
    private val _draftConfig = MutableStateFlow<AppRoutingConfig?>(null)
    private val _showReconnectDialog = MutableStateFlow(false)
    private val _statusBannerMessage = MutableStateFlow<String?>(null)
    private val _errorMessage = MutableStateFlow<String?>(null)

    private val _uiState = MutableStateFlow(
        AppRoutingUiState(selfPackageName = appSource.selfPackageName)
    )
    val uiState: StateFlow<AppRoutingUiState> = _uiState.asStateFlow()

    init {
        loadInstalledApps()
        observeState()
    }

    private fun observeState() {
        viewModelScope.launch {
            combine(
                combine(_isLoading, _installedApps, _searchQuery) { loading, apps, query ->
                    Triple(loading, apps, query)
                },
                combine(_filterMode, _draftConfig, preferencesRepository.preferences) { filter, draft, prefs ->
                    Triple(filter, draft, prefs.appRoutingConfig)
                },
                combine(networkRepository.vpnState, _showReconnectDialog, _statusBannerMessage) { vpn, dlg, banner ->
                    Triple(vpn.status, dlg, banner)
                },
                _errorMessage
            ) { (loading, apps, query), (filter, draft, saved), (vpnStatus, showDlg, banner), error ->
                val normalizedSaved = saved.normalized(appSource.selfPackageName)
                val activeDraft = (draft ?: normalizedSaved).normalized(appSource.selfPackageName)
                val installedSet = apps.map { it.packageName }.toSet()
                val uninstalled = if (loading) {
                    emptyList()
                } else {
                    activeDraft.findUninstalledRules(installedSet).map { it.packageName }
                }
                val filtered = InstalledAppFilter.filterAndSort(apps, query, filter)
                AppRoutingUiState(
                    isLoading = loading,
                    allApps = apps,
                    filteredApps = filtered,
                    searchQuery = query,
                    filterMode = filter,
                    savedConfig = normalizedSaved,
                    draftConfig = activeDraft,
                    uninstalledRulePackages = uninstalled,
                    selfPackageName = appSource.selfPackageName,
                    vpnStatus = vpnStatus,
                    hasUnsavedChanges = activeDraft != normalizedSaved,
                    showReconnectDialog = showDlg,
                    statusBannerMessage = banner,
                    errorMessage = error
                )
            }.collect { state ->
                _uiState.value = state
            }
        }
    }

    fun loadInstalledApps() {
        viewModelScope.launch {
            _isLoading.value = true
            _errorMessage.value = null
            val loaded = withContext(Dispatchers.IO) {
                appSource.loadInstalledApps()
            }
            _installedApps.value = loaded
            _isLoading.value = false
        }
    }

    fun loadAppIcon(packageName: String): Drawable? = appSource.loadAppIcon(packageName)

    fun onSearchQueryChanged(query: String) {
        _searchQuery.value = query
    }

    fun onFilterModeSelected(mode: AppFilterMode) {
        _filterMode.value = mode
    }

    fun onVpnRoutingModeSelected(mode: AppVpnRoutingMode) {
        _errorMessage.value = null
        _statusBannerMessage.value = null
        val current = currentDraft()
        _draftConfig.value = current.withMode(mode, appSource.selfPackageName)
    }

    fun onToggleAppRouting(app: InstalledAppInfo, checked: Boolean) {
        if (app.isSelfApp) return
        _errorMessage.value = null
        _statusBannerMessage.value = null
        val current = currentDraft()
        val existing = current.ruleFor(app.packageName)
        val updated = when (current.vpnRoutingMode) {
            AppVpnRoutingMode.INCLUDE_MODE -> existing.copy(
                includedInVpn = checked,
                excludedFromVpn = false,
                lastKnownLabel = app.appName
            )
            AppVpnRoutingMode.EXCLUDE_MODE -> existing.copy(
                includedInVpn = false,
                excludedFromVpn = checked,
                lastKnownLabel = app.appName
            )
        }
        _draftConfig.value = current.withRule(updated, appSource.selfPackageName)
    }

    fun onNetworkPreferenceSelected(app: InstalledAppInfo, preference: AppNetworkPreference) {
        if (app.isSelfApp) return
        _errorMessage.value = null
        _statusBannerMessage.value = null
        val current = currentDraft()
        val existing = current.ruleFor(app.packageName)
        val updated = existing.copy(
            networkPreference = preference,
            lastKnownLabel = app.appName
        )
        _draftConfig.value = current.withRule(updated, appSource.selfPackageName)
    }

    fun onRequestSaveAndApply() {
        val state = _uiState.value
        if (state.requiresReconnectToApply && state.isIncludeModeEmptyInvalid) {
            _errorMessage.value = "Include mode requires at least one installed app selected while VPN is active."
            return
        }
        val routingRulesChanged =
            state.savedConfig.vpnRoutingMode != state.draftConfig.vpnRoutingMode ||
                state.savedConfig.effectiveAllowedPackages(state.allApps.map { it.packageName }.toSet(), state.selfPackageName) !=
                state.draftConfig.effectiveAllowedPackages(state.allApps.map { it.packageName }.toSet(), state.selfPackageName) ||
                state.savedConfig.effectiveDisallowedPackages(state.allApps.map { it.packageName }.toSet(), state.selfPackageName) !=
                state.draftConfig.effectiveDisallowedPackages(state.allApps.map { it.packageName }.toSet(), state.selfPackageName)

        if (state.requiresReconnectToApply && routingRulesChanged) {
            _showReconnectDialog.value = true
        } else {
            persistDraft(reconnectVpn = false)
        }
    }

    fun onConfirmSaveAndReconnect() {
        _showReconnectDialog.value = false
        persistDraft(reconnectVpn = true)
    }

    fun onConfirmSaveForNextStart() {
        _showReconnectDialog.value = false
        persistDraft(reconnectVpn = false)
    }

    fun onDismissReconnectDialog() {
        _showReconnectDialog.value = false
    }

    fun onResetDefaults() {
        viewModelScope.launch {
            _errorMessage.value = null
            preferencesRepository.resetAppRoutingConfig()
            _draftConfig.value = null
            _statusBannerMessage.value = "Per-app routing reset to defaults."
        }
    }

    fun onCleanupUninstalledRules() {
        viewModelScope.launch {
            val installedSet = _installedApps.value.map { it.packageName }.toSet()
            val removed = preferencesRepository.pruneUninstalledAppRules(installedSet)
            val currentDraft = _draftConfig.value
            if (currentDraft != null) {
                val (cleaned, _) = currentDraft.pruneUninstalled(installedSet)
                _draftConfig.value = cleaned
            }
            if (removed.isNotEmpty()) {
                _statusBannerMessage.value = "Removed ${removed.size} uninstalled app rule(s)."
            }
        }
    }

    fun clearBanner() {
        _statusBannerMessage.value = null
        _errorMessage.value = null
    }

    private fun persistDraft(reconnectVpn: Boolean) {
        viewModelScope.launch {
            val configToSave = currentDraft().normalized(appSource.selfPackageName)
            preferencesRepository.saveAppRoutingConfig(configToSave, appSource.selfPackageName)
            _draftConfig.value = null
            _errorMessage.value = null

            if (reconnectVpn) {
                _statusBannerMessage.value = "Saved. Reconnecting VPN to apply app rules…"
                networkRepository.stopVpn()
                // Wait briefly for service teardown before requesting start.
                val startWait = System.currentTimeMillis()
                while (System.currentTimeMillis() - startWait < 3_000L) {
                    val status = networkRepository.vpnState.first().status
                    if (status == VpnStatus.DISCONNECTED || status == VpnStatus.ERROR) break
                    delay(100L)
                }
                networkRepository.startVpn()
            } else {
                _statusBannerMessage.value = "Per-app routing preferences saved."
            }
        }
    }

    private fun currentDraft(): AppRoutingConfig =
        _draftConfig.value ?: _uiState.value.savedConfig

    companion object {
        fun factory(
            appSource: InstalledAppSource,
            preferencesRepository: PreferencesRepository,
            networkRepository: NetworkRepository
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return AppRoutingViewModel(appSource, preferencesRepository, networkRepository) as T
            }
        }
    }
}

package com.nextgenfix.netmergepro.ui.dashboard

import android.content.Intent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.nextgenfix.netmergepro.data.repository.NetworkRepository
import com.nextgenfix.netmergepro.data.repository.PreferencesRepository
import com.nextgenfix.netmergepro.model.GoEngineStatus
import com.nextgenfix.netmergepro.model.LoadBalancingMode
import com.nextgenfix.netmergepro.model.MergeEngineState
import com.nextgenfix.netmergepro.model.NetworkInterfaceStatus
import com.nextgenfix.netmergepro.model.NetworkType
import com.nextgenfix.netmergepro.model.SchedulingMode
import com.nextgenfix.netmergepro.model.TrafficSummary
import com.nextgenfix.netmergepro.model.VpnEngineMetrics
import com.nextgenfix.netmergepro.model.VpnState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class DashboardUiState(
    val engineState: MergeEngineState = MergeEngineState.PHASE1_UNAVAILABLE,
    val vpnState: VpnState = VpnState(),
    val vpnEngineMetrics: VpnEngineMetrics = VpnEngineMetrics(),
    val goEngineStatus: GoEngineStatus = GoEngineStatus(),
    val preferredUpstreamType: NetworkType? = null,
    val trafficSummary: TrafficSummary = TrafficSummary(),
    val interfaces: List<NetworkInterfaceStatus> = NetworkType.entries.map {
        NetworkInterfaceStatus(type = it)
    },
    val selectedMode: LoadBalancingMode = LoadBalancingMode.SMART,
    val schedulingMode: SchedulingMode = SchedulingMode.BALANCED,
    val priorityNetwork: NetworkType = NetworkType.WIFI,
    val compactDashboard: Boolean = false,
    val showPhaseOneDialog: Boolean = false
)

class DashboardViewModel(
    private val networkRepository: NetworkRepository,
    preferencesRepository: PreferencesRepository
) : ViewModel() {

    private val showPhaseOneDialog = MutableStateFlow(false)

    val uiState: StateFlow<DashboardUiState> = combine(
        combine(
            networkRepository.engineState,
            networkRepository.vpnState,
            networkRepository.vpnEngineMetrics,
            networkRepository.preferredUpstreamType,
            networkRepository.trafficSummary
        ) { engineState, vpnState, metrics, preferredUpstream, summary ->
            VpnDashboardBundle(engineState, vpnState, metrics, preferredUpstream, summary)
        },
        networkRepository.goEngineStatus,
        networkRepository.networkInterfaces,
        preferencesRepository.preferences,
        showPhaseOneDialog
    ) { bundle, goStatus, interfaces, prefs, dialogVisible ->
        DashboardUiState(
            engineState = bundle.engineState,
            vpnState = bundle.vpnState,
            vpnEngineMetrics = bundle.metrics,
            goEngineStatus = goStatus,
            preferredUpstreamType = bundle.preferredUpstream,
            trafficSummary = bundle.summary,
            interfaces = interfaces,
            selectedMode = prefs.loadBalancingMode,
            schedulingMode = prefs.schedulingMode,
            priorityNetwork = prefs.priorityNetwork,
            compactDashboard = prefs.compactDashboard,
            showPhaseOneDialog = dialogVisible
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = DashboardUiState()
    )

    private data class VpnDashboardBundle(
        val engineState: MergeEngineState,
        val vpnState: VpnState,
        val metrics: VpnEngineMetrics,
        val preferredUpstream: NetworkType?,
        val summary: TrafficSummary
    )

    fun prepareVpnConsentIntent(): Intent? = networkRepository.prepareVpnConsentIntent()

    fun onVpnRequestingPermission() {
        networkRepository.onVpnRequestingPermission()
    }

    fun onVpnPermissionDenied(message: String) {
        networkRepository.onVpnPermissionDenied(message)
    }

    fun onNotificationPermissionResult(granted: Boolean) {
        networkRepository.onNotificationPermissionResult(granted)
    }

    fun onUpstreamTypeSelected(type: NetworkType?) {
        networkRepository.selectPreferredUpstreamType(type)
    }

    fun onStartVpn() {
        networkRepository.startVpn()
    }

    fun onStopVpn() {
        networkRepository.stopVpn()
    }

    fun onDismissPhaseOneDialog() {
        showPhaseOneDialog.value = false
    }

    fun onNetworkParticipationChanged(type: NetworkType, enabled: Boolean) {
        viewModelScope.launch {
            networkRepository.setNetworkParticipation(type, enabled)
        }
    }

    fun onLoadBalancingModeSelected(mode: LoadBalancingMode) {
        viewModelScope.launch {
            networkRepository.selectLoadBalancingMode(mode)
        }
    }

    fun onSchedulingModeSelected(mode: SchedulingMode) {
        viewModelScope.launch {
            networkRepository.selectSchedulingMode(mode)
        }
    }

    fun onPriorityNetworkSelected(networkType: NetworkType) {
        viewModelScope.launch {
            networkRepository.selectPriorityNetwork(networkType)
        }
    }

    companion object {
        fun factory(
            networkRepository: NetworkRepository,
            preferencesRepository: PreferencesRepository
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return DashboardViewModel(networkRepository, preferencesRepository) as T
            }
        }
    }
}

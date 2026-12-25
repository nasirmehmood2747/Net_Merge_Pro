package com.nextgenfix.netmergepro.data.repository

import android.content.Intent
import com.nextgenfix.netmergepro.model.GoEngineStatus
import com.nextgenfix.netmergepro.model.LoadBalancingMode
import com.nextgenfix.netmergepro.model.MergeEngineState
import com.nextgenfix.netmergepro.model.NetworkInterfaceStatus
import com.nextgenfix.netmergepro.model.NetworkType
import com.nextgenfix.netmergepro.model.SchedulingMode
import com.nextgenfix.netmergepro.model.TrafficDataPoint
import com.nextgenfix.netmergepro.model.TrafficSummary
import com.nextgenfix.netmergepro.model.UpstreamDiagnosticReport
import com.nextgenfix.netmergepro.model.VpnCommandResult
import com.nextgenfix.netmergepro.model.VpnEngineMetrics
import com.nextgenfix.netmergepro.model.VpnState
import com.nextgenfix.netmergepro.networking.EngineControlResult
import com.nextgenfix.netmergepro.networking.LoadBalancerEngine
import com.nextgenfix.netmergepro.networking.NetworkManager
import com.nextgenfix.netmergepro.service.VpnManager
import com.nextgenfix.netmergepro.vpn.engine.UpstreamBinding
import com.nextgenfix.netmergepro.vpn.engine.UpstreamDiagnosticsRunner
import com.nextgenfix.netmergepro.vpn.engine.UpstreamNetworkProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/**
 * Coordinates detected network state from [NetworkManager], VPN engine state/metrics from
 * [VpnManager], participation/weight/scheduling rules from [PreferencesRepository], and lifecycle
 * commands for [LoadBalancerEngine].
 */
interface NetworkRepository {
    val engineState: StateFlow<MergeEngineState>
    val vpnState: StateFlow<VpnState>
    val vpnEngineMetrics: StateFlow<VpnEngineMetrics>
    val goEngineStatus: StateFlow<GoEngineStatus>
    val diagnosticReport: StateFlow<UpstreamDiagnosticReport>
    val preferredUpstreamType: StateFlow<NetworkType?>
    val trafficSummary: Flow<TrafficSummary>
    val networkInterfaces: Flow<List<NetworkInterfaceStatus>>
    val throughputHistory60s: Flow<List<TrafficDataPoint>>

    fun prepareVpnConsentIntent(): Intent?
    fun onVpnRequestingPermission()
    fun onVpnPermissionDenied(message: String)
    fun onNotificationPermissionResult(granted: Boolean)
    fun selectPreferredUpstreamType(type: NetworkType?)
    suspend fun runUpstreamDiagnostics()
    fun startVpn(): VpnCommandResult
    fun stopVpn(): VpnCommandResult

    suspend fun requestStartMerging(): EngineControlResult
    suspend fun requestStopMerging(): EngineControlResult
    suspend fun selectLoadBalancingMode(mode: LoadBalancingMode)
    suspend fun selectSchedulingMode(mode: SchedulingMode)
    suspend fun selectPriorityNetwork(networkType: NetworkType)
    suspend fun setNetworkParticipation(type: NetworkType, enabled: Boolean)
    suspend fun setNetworkWeight(type: NetworkType, weight: Int)
    suspend fun setNetworkPriority(type: NetworkType, priority: Int)
}

class DefaultNetworkRepository(
    private val networkManager: NetworkManager,
    private val vpnManager: VpnManager,
    private val loadBalancerEngine: LoadBalancerEngine,
    private val preferencesRepository: PreferencesRepository
) : NetworkRepository {

    override val engineState: StateFlow<MergeEngineState> = loadBalancerEngine.engineState

    override val vpnState: StateFlow<VpnState> = vpnManager.vpnState

    override val vpnEngineMetrics: StateFlow<VpnEngineMetrics> = vpnManager.engineMetrics

    override val goEngineStatus: StateFlow<GoEngineStatus> = vpnManager.goEngineStatus

    private val _diagnosticReport = MutableStateFlow(UpstreamDiagnosticReport())
    override val diagnosticReport: StateFlow<UpstreamDiagnosticReport> = _diagnosticReport.asStateFlow()

    override val preferredUpstreamType: StateFlow<NetworkType?> =
        networkManager.preferredUpstreamType

    override val trafficSummary: Flow<TrafficSummary> = combine(
        networkManager.trafficSummary,
        vpnManager.engineMetrics,
        vpnManager.vpnState
    ) { summary, engineMetrics, vpnState ->
        val hasRealStats = engineMetrics.isRunning || engineMetrics.perNetworkStats.isNotEmpty() ||
            engineMetrics.bytesReceived > 0L || engineMetrics.bytesTransmitted > 0L
        if (!hasRealStats) {
            summary
        } else {
            val totalDown = if (engineMetrics.perNetworkStats.isNotEmpty()) {
                engineMetrics.perNetworkStats.sumOf { it.bytesReceived }
            } else {
                engineMetrics.bytesReceived
            }
            val totalUp = if (engineMetrics.perNetworkStats.isNotEmpty()) {
                engineMetrics.perNetworkStats.sumOf { it.bytesSent }
            } else {
                engineMetrics.bytesTransmitted
            }
            val durationSec = vpnState.connectedSinceEpochMs?.let { start ->
                ((System.currentTimeMillis() - start) / 1000L).coerceAtLeast(0L)
            } ?: 0L
            summary.copy(
                downloadBps = if (engineMetrics.isRunning) engineMetrics.totalDownloadBps else null,
                uploadBps = if (engineMetrics.isRunning) engineMetrics.totalUploadBps else null,
                totalDownloadedBytes = totalDown,
                totalUploadedBytes = totalUp,
                sessionDurationSeconds = durationSec
            )
        }
    }

    override val throughputHistory60s: Flow<List<TrafficDataPoint>> =
        networkManager.throughputHistory60s

    override val networkInterfaces: Flow<List<NetworkInterfaceStatus>> = combine(
        networkManager.interfaceStatuses,
        preferencesRepository.preferences,
        vpnManager.engineMetrics
    ) { statuses, prefs, engineMetrics ->
        val statsByType = engineMetrics.perNetworkStats.groupBy { it.networkType }
        statuses.map { status ->
            val typeStats = statsByType[status.type].orEmpty()
            val hasStats = typeStats.isNotEmpty()
            val combinedBytes = if (hasStats) typeStats.sumOf { it.bytesSent + it.bytesReceived } else 0L
            val allCombined = engineMetrics.perNetworkStats.sumOf { it.bytesSent + it.bytesReceived }
            val share = if (hasStats && allCombined > 0L) {
                (combinedBytes.toFloat() / allCombined.toFloat()) * 100f
            } else {
                null
            }
            val worstHealth = typeStats.maxByOrNull { it.healthState.ordinal }
            status.copy(
                isParticipating = prefs.isNetworkEnabled(status.type),
                weight = prefs.weightFor(status.type),
                priority = prefs.priorityFor(status.type),
                downloadBps = if (engineMetrics.isRunning && hasStats) typeStats.sumOf { it.downloadBps } else null,
                uploadBps = if (engineMetrics.isRunning && hasStats) typeStats.sumOf { it.uploadBps } else null,
                sharePercentage = share,
                activeConnections = typeStats.sumOf { it.activeConnections },
                successfulConnections = typeStats.sumOf { it.successfulConnections },
                failedConnections = typeStats.sumOf { it.failedConnections },
                totalBytesSent = typeStats.sumOf { it.bytesSent },
                totalBytesReceived = typeStats.sumOf { it.bytesReceived },
                healthState = worstHealth?.healthState,
                healthReason = worstHealth?.healthReason
            )
        }
    }

    override fun prepareVpnConsentIntent(): Intent? = vpnManager.prepareVpnIntent()

    override fun onVpnRequestingPermission() = vpnManager.onRequestingPermission()

    override fun onVpnPermissionDenied(message: String) = vpnManager.onPermissionDenied(message)

    override fun onNotificationPermissionResult(granted: Boolean) =
        vpnManager.onNotificationPermissionResult(granted)

    override fun selectPreferredUpstreamType(type: NetworkType?) {
        networkManager.selectPreferredUpstreamType(type)
        vpnManager.updatePreferredUpstreamType(type)
    }

    override suspend fun runUpstreamDiagnostics() {
        _diagnosticReport.value = _diagnosticReport.value.copy(isRunning = true)
        val report = withContext(Dispatchers.IO) {
            networkManager.startMonitoring()
            val provider = object : UpstreamNetworkProvider {
                override fun currentUpstream(): UpstreamBinding? {
                    val active = networkManager.resolveUpstreamNetwork() ?: return null
                    val summary = NetworkManager.toUpstreamSummary(active.detected)
                    val network = active.network
                    return UpstreamBinding(
                        summary = summary,
                        tcpBinder = { socket -> network.bindSocket(socket) },
                        udpBinder = { socket -> network.bindSocket(socket) }
                    )
                }
            }
            UpstreamDiagnosticsRunner.run(provider)
        }
        _diagnosticReport.value = report
    }

    override fun startVpn(): VpnCommandResult = vpnManager.startVpn()

    override fun stopVpn(): VpnCommandResult = vpnManager.stopVpn()

    override suspend fun requestStartMerging(): EngineControlResult {
        val prefs = preferencesRepository.preferences.first()
        val enabled = prefs.enabledNetworkTypes()
        return loadBalancerEngine.startMerging(
            mode = prefs.loadBalancingMode,
            priorityNetwork = prefs.priorityNetwork,
            enabledNetworks = enabled
        )
    }

    override suspend fun requestStopMerging(): EngineControlResult {
        return loadBalancerEngine.stopMerging()
    }

    override suspend fun selectLoadBalancingMode(mode: LoadBalancingMode) {
        val prefs = preferencesRepository.preferences.first()
        preferencesRepository.setLoadBalancingMode(mode)
        loadBalancerEngine.updateStrategy(mode, prefs.priorityNetwork)
    }

    override suspend fun selectSchedulingMode(mode: SchedulingMode) {
        preferencesRepository.setSchedulingMode(mode)
    }

    override suspend fun selectPriorityNetwork(networkType: NetworkType) {
        val prefs = preferencesRepository.preferences.first()
        preferencesRepository.setPriorityNetwork(networkType)
        loadBalancerEngine.updateStrategy(prefs.loadBalancingMode, networkType)
    }

    override suspend fun setNetworkParticipation(type: NetworkType, enabled: Boolean) {
        preferencesRepository.setNetworkEnabled(type, enabled)
    }

    override suspend fun setNetworkWeight(type: NetworkType, weight: Int) {
        preferencesRepository.setNetworkWeight(type, weight)
    }

    override suspend fun setNetworkPriority(type: NetworkType, priority: Int) {
        preferencesRepository.setNetworkPriority(type, priority)
    }
}

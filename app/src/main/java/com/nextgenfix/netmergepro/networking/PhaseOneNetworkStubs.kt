package com.nextgenfix.netmergepro.networking

import com.nextgenfix.netmergepro.model.ConnectionState
import com.nextgenfix.netmergepro.model.LoadBalancingMode
import com.nextgenfix.netmergepro.model.MergeEngineState
import com.nextgenfix.netmergepro.model.MonitoringInterval
import com.nextgenfix.netmergepro.model.NetworkInterfaceStatus
import com.nextgenfix.netmergepro.model.NetworkType
import com.nextgenfix.netmergepro.model.TrafficDataPoint
import com.nextgenfix.netmergepro.model.TrafficSummary
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Phase 1 honest stub implementation of [NetworkMonitor].
 *
 * Emits unavailable telemetry states and an empty 60-second history buffer.
 * Never fabricates network speeds, signal strengths, carriers, or connected interfaces.
 */
class PhaseOneNetworkMonitor : NetworkMonitor {

    private val _interfaceStatuses = MutableStateFlow(
        NetworkType.entries.map { type ->
            NetworkInterfaceStatus(
                type = type,
                connectionState = ConnectionState.UNAVAILABLE,
                isParticipating = true,
                primaryLabel = null,
                secondaryLabel = null,
                downloadBps = null,
                uploadBps = null,
                sharePercentage = null
            )
        }
    )
    override val interfaceStatuses: Flow<List<NetworkInterfaceStatus>> =
        _interfaceStatuses.asStateFlow()

    private val _trafficSummary = MutableStateFlow(
        TrafficSummary(
            downloadBps = null,
            uploadBps = null,
            totalDownloadedBytes = null,
            totalUploadedBytes = null,
            sessionDurationSeconds = 0L,
            activeNetworkCount = 0,
            totalInterfaceCount = NetworkType.entries.size,
            overallState = ConnectionState.UNAVAILABLE
        )
    )
    override val trafficSummary: Flow<TrafficSummary> = _trafficSummary.asStateFlow()

    private val _throughputHistory60s = MutableStateFlow<List<TrafficDataPoint>>(emptyList())
    override val throughputHistory60s: Flow<List<TrafficDataPoint>> =
        _throughputHistory60s.asStateFlow()

    @Volatile
    private var configuredInterval: MonitoringInterval = MonitoringInterval.SEC_1

    @Volatile
    private var batterySaver: Boolean = false

    override fun setMonitoringInterval(interval: MonitoringInterval) {
        configuredInterval = interval
    }

    override fun setBatterySaverEnabled(enabled: Boolean) {
        batterySaver = enabled
    }
}

/**
 * Phase 1 honest stub implementation of [LoadBalancerEngine].
 *
 * Always reports [MergeEngineState.PHASE1_UNAVAILABLE] and declines start requests
 * so the UI never pretends to merge or forward real internet traffic.
 */
class PhaseOneLoadBalancerEngine : LoadBalancerEngine {

    private val _engineState = MutableStateFlow(MergeEngineState.PHASE1_UNAVAILABLE)
    override val engineState: StateFlow<MergeEngineState> = _engineState.asStateFlow()

    override suspend fun startMerging(
        mode: LoadBalancingMode,
        priorityNetwork: NetworkType,
        enabledNetworks: Set<NetworkType>
    ): EngineControlResult {
        return EngineControlResult.Unavailable(
            reason = "Multi-network traffic merging is not implemented in Phase 1."
        )
    }

    override suspend fun stopMerging(): EngineControlResult {
        return EngineControlResult.Unavailable(
            reason = "No active merging session exists in Phase 1."
        )
    }

    override suspend fun updateStrategy(
        mode: LoadBalancingMode,
        priorityNetwork: NetworkType
    ) {
        // Strategy is persisted via DataStore for future engine activation.
    }
}

package com.nextgenfix.netmergepro.networking

import android.net.Network
import com.nextgenfix.netmergepro.model.DetectedNetwork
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

/**
 * Pairs a [DetectedNetwork] snapshot with its live Android [Network] handle
 * for socket binding (`Network.bindSocket`). Never retain beyond [NetworkMonitor]'s
 * `onLost` notification.
 */
data class ActiveAndroidNetwork(
    val detected: DetectedNetwork,
    val network: Network
)

/**
 * Contract for observing real network interface state and live throughput telemetry.
 *
 * Phase 2 implements genuine ConnectivityManager network detection.
 * Phase 4 exposes active Android [Network] handles for safe single-upstream VPN socket binding.
 */
interface NetworkMonitor {
    val detectedNetworks: StateFlow<List<DetectedNetwork>>
        get() = MutableStateFlow(emptyList())

    val interfaceStatuses: Flow<List<NetworkInterfaceStatus>>
    val trafficSummary: Flow<TrafficSummary>
    val throughputHistory60s: Flow<List<TrafficDataPoint>>

    fun start() {}
    fun stop() {}
    fun refresh() {}

    fun getActiveNetwork(networkId: String): ActiveAndroidNetwork? = null
    fun getAllActiveNetworks(): List<ActiveAndroidNetwork> = emptyList()
    fun addOnNetworkLostListener(listener: (String) -> Unit) {}
    fun removeOnNetworkLostListener(listener: (String) -> Unit) {}
    fun evictStaleNetwork(networkId: String) {}

    fun setMonitoringInterval(interval: MonitoringInterval)
    fun setBatterySaverEnabled(enabled: Boolean)
    fun setKeepSecondaryNetworksAlive(enabled: Boolean) {}
}

/**
 * Result returned when attempting to control the merging engine.
 */
sealed interface EngineControlResult {
    data object Success : EngineControlResult
    data class Unavailable(val reason: String) : EngineControlResult
}

/**
 * Contract for the future multi-network load-balancing and failover engine.
 *
 * Phase 1 intentionally contains NO VpnService, TUN packet handling, or forwarding logic.
 */
interface LoadBalancerEngine {
    val engineState: StateFlow<MergeEngineState>

    suspend fun startMerging(
        mode: LoadBalancingMode,
        priorityNetwork: NetworkType,
        enabledNetworks: Set<NetworkType>
    ): EngineControlResult

    suspend fun stopMerging(): EngineControlResult

    suspend fun updateStrategy(
        mode: LoadBalancingMode,
        priorityNetwork: NetworkType
    )
}

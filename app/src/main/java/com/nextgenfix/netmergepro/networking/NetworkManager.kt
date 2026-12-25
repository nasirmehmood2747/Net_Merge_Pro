package com.nextgenfix.netmergepro.networking

import com.nextgenfix.netmergepro.model.DetectedNetwork
import com.nextgenfix.netmergepro.model.MonitoringInterval
import com.nextgenfix.netmergepro.model.NetworkInterfaceStatus
import com.nextgenfix.netmergepro.model.NetworkType
import com.nextgenfix.netmergepro.model.TrafficDataPoint
import com.nextgenfix.netmergepro.model.TrafficSummary
import com.nextgenfix.netmergepro.model.UpstreamNetworkSummary
import com.nextgenfix.netmergepro.vpn.engine.Ipv4Address
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Coordinates lifecycle and organizes detected network state from [NetworkMonitor]
 * for consumption by repositories, VPN engine, and UI layers.
 */
class NetworkManager(
    private val networkMonitor: NetworkMonitor
) {
    private val _preferredUpstreamType = MutableStateFlow<NetworkType?>(null)

    /**
     * Optional user-selected upstream interface type for Phase 4 single-upstream testing.
     * `null` means Auto (active default validated network from Android).
     */
    val preferredUpstreamType: StateFlow<NetworkType?> = _preferredUpstreamType.asStateFlow()

    val detectedNetworks: StateFlow<List<DetectedNetwork>>
        get() = networkMonitor.detectedNetworks

    val interfaceStatuses: Flow<List<NetworkInterfaceStatus>>
        get() = networkMonitor.interfaceStatuses

    val trafficSummary: Flow<TrafficSummary>
        get() = networkMonitor.trafficSummary

    val throughputHistory60s: Flow<List<TrafficDataPoint>>
        get() = networkMonitor.throughputHistory60s

    fun startMonitoring() {
        networkMonitor.start()
    }

    fun stopMonitoring() {
        networkMonitor.stop()
    }

    fun refresh() {
        networkMonitor.refresh()
    }

    fun selectPreferredUpstreamType(type: NetworkType?) {
        _preferredUpstreamType.value = type
    }

    /**
     * Resolves a single active non-VPN upstream [ActiveAndroidNetwork].
     */
    fun resolveUpstreamNetwork(
        preferredType: NetworkType? = _preferredUpstreamType.value
    ): ActiveAndroidNetwork? {
        val candidates = getAllActiveNetworks()
            .filter { !it.detected.isVpn && it.detected.hasInternetCapability }
        if (candidates.isEmpty()) return null

        if (preferredType != null) {
            val matching = candidates.filter { it.detected.networkType == preferredType }
            val bestMatch = matching.firstOrNull { it.detected.isInternetValidated && it.detected.isDefaultNetwork }
                ?: matching.firstOrNull { it.detected.isInternetValidated }
                ?: matching.firstOrNull()
            if (bestMatch != null) return bestMatch
        }

        return candidates.firstOrNull { it.detected.isDefaultNetwork && it.detected.isInternetValidated }
            ?: candidates.firstOrNull { it.detected.isInternetValidated }
            ?: candidates.firstOrNull { it.detected.isDefaultNetwork }
            ?: candidates.firstOrNull()
    }

    fun getAllActiveNetworks(): List<ActiveAndroidNetwork> =
        networkMonitor.getAllActiveNetworks().filter { !it.detected.isVpn }

    fun getActiveNetwork(networkId: String): ActiveAndroidNetwork? =
        networkMonitor.getActiveNetwork(networkId)?.takeIf { !it.detected.isVpn }

    fun setKeepSecondaryNetworksAlive(enabled: Boolean) {
        networkMonitor.setKeepSecondaryNetworksAlive(enabled)
    }

    fun addOnNetworkLostListener(listener: (String) -> Unit) {
        networkMonitor.addOnNetworkLostListener(listener)
    }

    fun removeOnNetworkLostListener(listener: (String) -> Unit) {
        networkMonitor.removeOnNetworkLostListener(listener)
    }

    fun evictStaleNetwork(networkId: String) {
        networkMonitor.evictStaleNetwork(networkId)
    }

    fun setMonitoringInterval(interval: MonitoringInterval) {
        networkMonitor.setMonitoringInterval(interval)
    }

    fun setBatterySaverEnabled(enabled: Boolean) {
        networkMonitor.setBatterySaverEnabled(enabled)
    }

    companion object {
        fun toUpstreamSummary(detected: DetectedNetwork): UpstreamNetworkSummary {
            val ipv4Dns = detected.dnsServers.filter { Ipv4Address.parse(it) != null }
            return UpstreamNetworkSummary(
                networkId = detected.networkId,
                networkType = detected.networkType,
                interfaceName = detected.interfaceName,
                ipv4DnsServers = ipv4Dns,
                isValidated = detected.isInternetValidated,
                isDefaultNetwork = detected.isDefaultNetwork
            )
        }
    }
}

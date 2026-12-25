package com.nextgenfix.netmergepro.networking

import com.nextgenfix.netmergepro.model.AppNetworkPreference
import com.nextgenfix.netmergepro.model.DetectedNetwork
import com.nextgenfix.netmergepro.model.FailoverEvent
import com.nextgenfix.netmergepro.model.NetMergePreferences
import com.nextgenfix.netmergepro.model.NetworkHealthState
import com.nextgenfix.netmergepro.model.NetworkType
import com.nextgenfix.netmergepro.model.PerNetworkTrafficStats
import com.nextgenfix.netmergepro.model.SchedulingMode
import com.nextgenfix.netmergepro.model.TrafficPriority
import com.nextgenfix.netmergepro.model.TrafficRulesConfig
import com.nextgenfix.netmergepro.model.UpstreamNetworkSummary
import com.nextgenfix.netmergepro.vpn.engine.Ipv4Address
import com.nextgenfix.netmergepro.vpn.engine.PerNetworkTrafficTracker
import com.nextgenfix.netmergepro.vpn.engine.UpstreamBinding
import com.nextgenfix.netmergepro.vpn.engine.UpstreamNetworkProvider
import com.nextgenfix.netmergepro.vpn.engine.VpnLog
import java.net.DatagramSocket
import java.net.Socket

/**
 * Abstraction for binding sockets to an OS network handle so [ConnectionManager]
 * can be unit-tested cleanly without requiring a real Android [android.net.Network].
 */
data class ManagedUpstreamCandidate(
    val detected: DetectedNetwork,
    val tcpBinder: (Socket) -> Unit,
    val udpBinder: (DatagramSocket) -> Unit
)

/**
 * Coordinates Phase 5 multi-network connection-level load balancing:
 * - Evaluates every discovered non-VPN Android network via [NetworkHealthMonitor]
 * - Assigns each NEW TCP/UDP connection one healthy, participating network via [NetworkScheduler]
 * - Never moves an active TCP connection between networks after establishment
 * - Guarantees DNS queries hit DNS servers reachable through their assigned network
 * - Records real connection success/failure/timeout events to drive health-based failover
 * - Feeds [PerNetworkTrafficTracker] with honest per-network counters
 */
class ConnectionManager(
    private val candidateSource: () -> List<ManagedUpstreamCandidate>,
    private val preferencesProvider: () -> NetMergePreferences,
    private val scheduler: NetworkScheduler = NetworkScheduler(),
    val healthMonitor: NetworkHealthMonitor = NetworkHealthMonitor(),
    val trafficTracker: PerNetworkTrafficTracker = PerNetworkTrafficTracker(),
    private val fallbackIpv4Dns: List<String> = DEFAULT_FALLBACK_IPV4_DNS,
    private val vpnCapabilityGuard: ((String) -> Boolean)? = null,
    val ruleEngine: TrafficRuleEngine = TrafficRuleEngine(),
    private val preferredUpstreamTypeProvider: () -> NetworkType? = { null },
    private val fallbackDnsProvider: (() -> List<String>)? = null,
    private val isNetworkStillUsable: ((String) -> Boolean)? = null
) : UpstreamNetworkProvider {

    private val lock = Any()
    private val networkTypes = linkedMapOf<String, NetworkType>()
    private val historicalNetworkDns = linkedMapOf<String, Set<String>>()
    @Volatile
    private var lastSelectedNetworkId: String? = null
    @Volatile
    private var lastSyncedRulesConfig: TrafficRulesConfig? = null

    fun updateSensitivity(sensitivity: com.nextgenfix.netmergepro.model.FailoverSensitivity) {
        healthMonitor.updateSensitivity(sensitivity)
    }

    private fun syncRulesIfChanged(prefs: NetMergePreferences) {
        val current = prefs.trafficRulesConfig
        if (current !== lastSyncedRulesConfig && current != lastSyncedRulesConfig) {
            ruleEngine.updateRules(current)
            lastSyncedRulesConfig = current
        }
    }

    fun syncCandidatesWithHealthAndTracker(): List<ManagedUpstreamCandidate> {
        val prefs = preferencesProvider()
        syncRulesIfChanged(prefs)
        val raw = candidateSource()
        val usable = mutableListOf<ManagedUpstreamCandidate>()
        for (candidate in raw) {
            val d = candidate.detected
            val liveVpn = vpnCapabilityGuard?.invoke(d.networkId) == true
            val effective = if (liveVpn) d.copy(isVpn = true) else d
            val ipv4Dns = effective.dnsServers.filter { Ipv4Address.parse(it) != null }.toSet()
            synchronized(lock) {
                networkTypes[effective.networkId] = effective.networkType
                if (ipv4Dns.isNotEmpty()) {
                    historicalNetworkDns[effective.networkId] = ipv4Dns
                    while (historicalNetworkDns.size > MAX_HISTORICAL_DNS_NETWORKS) {
                        val oldest = historicalNetworkDns.keys.firstOrNull() ?: break
                        historicalNetworkDns.remove(oldest)
                    }
                }
            }
            healthMonitor.onNetworkCapabilitiesUpdated(effective)
            val health = healthMonitor.snapshot(effective.networkId)
            trafficTracker.ensureNetwork(
                networkId = effective.networkId,
                networkType = effective.networkType,
                interfaceName = effective.interfaceName,
                isValidated = effective.isInternetValidated,
                isParticipating = prefs.isNetworkEnabled(effective.networkType),
                healthState = health?.state ?: NetworkHealthState.HEALTHY,
                healthReason = health?.reason,
                weight = prefs.weightFor(effective.networkType),
                priority = prefs.priorityFor(effective.networkType)
            )
            if (!effective.isVpn && (isNetworkStillUsable?.invoke(effective.networkId) != false)) {
                usable.add(candidate.copy(detected = effective))
            }
        }
        return usable
    }

    override fun currentUpstream(): UpstreamBinding? {
        val candidates = syncCandidatesWithHealthAndTracker()
        val prefs = preferencesProvider()
        val userPreferredType = preferredUpstreamTypeProvider()
        val eligibleOrdered = stableEligibleCandidates(candidates, prefs, userPreferredType)
        if (eligibleOrdered.isEmpty()) {
            lastSelectedNetworkId = null
            return null
        }

        // Preserve the existing primary anchor only when it remains eligible AND matches
        // explicit user preference / scheduling mode affinity.
        val preferred = lastSelectedNetworkId
        if (preferred != null) {
            val topRankType = eligibleOrdered.first().detected.networkType
            val modeAnchorType = when (prefs.schedulingMode) {
                SchedulingMode.WIFI_FIRST -> NetworkType.WIFI
                SchedulingMode.CELLULAR_FIRST -> NetworkType.MOBILE
                else -> userPreferredType
            }
            val existing = eligibleOrdered.firstOrNull { candidate ->
                val d = candidate.detected
                d.networkId == preferred &&
                    (userPreferredType == null || d.networkType == userPreferredType) &&
                    (modeAnchorType == null || topRankType != modeAnchorType || d.networkType == modeAnchorType)
            }
            if (existing != null) {
                return toBinding(existing, candidates)
            }
        }

        val chosen = eligibleOrdered.first()
        lastSelectedNetworkId = chosen.detected.networkId
        return toBinding(chosen, candidates)
    }

    /**
     * Deterministic, stable ordering for Android `setUnderlyingNetworks()`.
     * Intentionally independent of per-connection round-robin dispatches so BALANCED/WEIGHTED
     * load balancing never causes `setUnderlyingNetworks()` to ping-pong back and forth.
     */
    fun orderedEligibleNetworkIds(): List<String> {
        val candidates = syncCandidatesWithHealthAndTracker()
        val prefs = preferencesProvider()
        val preferredType = preferredUpstreamTypeProvider()
        return stableEligibleCandidates(candidates, prefs, preferredType)
            .map { it.detected.networkId }
    }

    private fun stableEligibleCandidates(
        candidates: List<ManagedUpstreamCandidate>,
        prefs: NetMergePreferences,
        preferredType: NetworkType?
    ): List<ManagedUpstreamCandidate> {
        val modePreferredType = when (prefs.schedulingMode) {
            SchedulingMode.WIFI_FIRST -> NetworkType.WIFI
            SchedulingMode.CELLULAR_FIRST -> NetworkType.MOBILE
            else -> null
        }
        return candidates
            .filter { c ->
                val d = c.detected
                !d.isVpn &&
                    d.isAvailable &&
                    d.hasInternetCapability &&
                    d.isInternetValidated &&
                    prefs.isNetworkEnabled(d.networkType) &&
                    healthMonitor.isHealthy(d.networkId)
            }
            .sortedWith(
                compareBy<ManagedUpstreamCandidate>(
                    { if (preferredType != null && it.detected.networkType == preferredType) 0 else 1 },
                    { if (modePreferredType != null && it.detected.networkType == modePreferredType) 0 else 1 },
                    { prefs.priorityFor(it.detected.networkType) },
                    { if (it.detected.isDefaultNetwork) 0 else 1 },
                    { it.detected.networkType.ordinal },
                    { it.detected.networkId }
                )
            )
    }

    override fun allocateForNewConnection(): UpstreamBinding? {
        val candidates = syncCandidatesWithHealthAndTracker()
        val prefs = preferencesProvider()
        return allocateForNewConnectionInternal(candidates, prefs, AppNetworkPreference.AUTO, null)
    }

    override fun allocateForNewConnection(
        appPreference: AppNetworkPreference,
        appPackageName: String?
    ): UpstreamBinding? = allocateForNewConnection(
        appPreference = appPreference,
        appPackageName = appPackageName,
        priority = TrafficPriority.NORMAL
    )

    override fun allocateForNewConnection(
        appPreference: AppNetworkPreference,
        appPackageName: String?,
        priority: TrafficPriority
    ): UpstreamBinding? {
        val candidates = syncCandidatesWithHealthAndTracker()
        val prefs = preferencesProvider()
        val effectivePref = when {
            appPreference != AppNetworkPreference.AUTO -> appPreference
            else -> {
                val perApp = prefs.appRoutingConfig.networkPreferenceFor(appPackageName)
                if (perApp != AppNetworkPreference.AUTO) {
                    perApp
                } else {
                    preferredUpstreamTypeProvider().toAppPreferenceOrAuto()
                }
            }
        }
        return allocateForNewConnectionInternal(
            candidates = candidates,
            prefs = prefs,
            appPreference = effectivePref,
            appPackageName = appPackageName,
            trafficPriority = priority
        )
    }

    override fun allocateForNewConnectionExcluding(
        appPreference: AppNetworkPreference,
        appPackageName: String?,
        priority: TrafficPriority,
        excludedNetworkIds: Set<String>
    ): UpstreamBinding? {
        val candidates = syncCandidatesWithHealthAndTracker()
            .filterNot { it.detected.networkId in excludedNetworkIds }
        if (candidates.isEmpty()) return null
        val prefs = preferencesProvider()
        val effectivePref = when {
            appPreference != AppNetworkPreference.AUTO -> appPreference
            else -> {
                val perApp = prefs.appRoutingConfig.networkPreferenceFor(appPackageName)
                if (perApp != AppNetworkPreference.AUTO) {
                    perApp
                } else {
                    preferredUpstreamTypeProvider().toAppPreferenceOrAuto()
                }
            }
        }
        return allocateForNewConnectionInternal(
            candidates = candidates,
            prefs = prefs,
            appPreference = effectivePref,
            appPackageName = appPackageName,
            trafficPriority = priority,
            updatePrimaryAnchor = false
        )
    }

    override fun evaluateFlow(flow: TrafficFlowDescriptor): RuleEvaluationResult {
        val prefs = preferencesProvider()
        syncRulesIfChanged(prefs)
        return ruleEngine.evaluate(flow, prefs.appRoutingConfig)
    }

    override fun preferenceForPackage(packageName: String?): AppNetworkPreference {
        return preferencesProvider().appRoutingConfig.networkPreferenceFor(packageName)
    }

    override fun allBindings(): List<UpstreamBinding> {
        val candidates = syncCandidatesWithHealthAndTracker()
        return candidates.filter { !it.detected.isVpn }.map { toBinding(it, candidates) }
    }

    override fun currentSchedulingMode(): SchedulingMode = preferencesProvider().schedulingMode

    override fun onConnectionEstablished(networkId: String) {
        val type = lookupNetworkType(networkId) ?: return
        healthMonitor.recordConnectSuccess(networkId, type)
        trafficTracker.recordConnectionSucceeded(networkId, type)
    }

    override fun onConnectionFailed(networkId: String, reason: String) {
        val type = lookupNetworkType(networkId) ?: return
        if (NetworkHealthMonitor.isStaleBindError(reason)) {
            healthMonitor.recordNetworkUnavailable(networkId, type, reason)
            if (lastSelectedNetworkId == networkId) {
                lastSelectedNetworkId = null
            }
        } else {
            healthMonitor.recordConnectFailure(networkId, type, reason)
        }
        trafficTracker.recordConnectionFailed(networkId, type)
    }

    fun markNetworkUnavailable(networkId: String, reason: String) {
        val type = lookupNetworkType(networkId)
        if (type != null) {
            healthMonitor.recordNetworkUnavailable(networkId, type, reason)
        }
        if (lastSelectedNetworkId == networkId) {
            lastSelectedNetworkId = null
        }
    }

    override fun onDnsTimeout(networkId: String) {
        val type = lookupNetworkType(networkId) ?: return
        healthMonitor.recordDnsTimeout(networkId, type)
    }

    override fun onResponseReceived(networkId: String) {
        val type = lookupNetworkType(networkId) ?: return
        healthMonitor.recordResponseReceived(networkId, type)
    }

    override fun onResponseFailed(networkId: String, reason: String) {
        val type = lookupNetworkType(networkId) ?: return
        healthMonitor.recordResponseFailure(networkId, type, reason)
    }

    override fun onNetworkBytesSent(networkId: String, byteCount: Int) {
        val type = lookupNetworkType(networkId) ?: return
        trafficTracker.recordBytesSent(networkId, type, byteCount)
    }

    override fun onNetworkBytesReceived(networkId: String, byteCount: Int) {
        val type = lookupNetworkType(networkId) ?: return
        trafficTracker.recordBytesReceived(networkId, type, byteCount)
    }

    override fun onTcpSessionOpened(networkId: String) {
        val type = lookupNetworkType(networkId) ?: return
        trafficTracker.onTcpSessionOpened(networkId, type)
    }

    override fun onTcpSessionClosed(networkId: String) {
        trafficTracker.onTcpSessionClosed(networkId)
    }

    override fun onUdpSessionOpened(networkId: String) {
        val type = lookupNetworkType(networkId) ?: return
        trafficTracker.onUdpSessionOpened(networkId, type)
    }

    override fun onUdpSessionClosed(networkId: String) {
        trafficTracker.onUdpSessionClosed(networkId)
    }

    fun onNetworkLost(networkId: String, closedSessions: Int = 0) {
        healthMonitor.onNetworkLost(networkId, closedSessions)
        trafficTracker.markNetworkDisconnected(networkId)
        if (lastSelectedNetworkId == networkId) {
            lastSelectedNetworkId = null
        }
    }

    fun perNetworkStatsSnapshot(): List<PerNetworkTrafficStats> {
        syncCandidatesWithHealthAndTracker()
        return trafficTracker.snapshot()
    }

    fun failoverEventsSnapshot(): List<FailoverEvent> = healthMonitor.failoverEvents()

    fun reset() {
        scheduler.reset()
        healthMonitor.reset()
        trafficTracker.reset()
        lastSelectedNetworkId = null
        synchronized(lock) {
            networkTypes.clear()
            historicalNetworkDns.clear()
        }
    }

    private fun NetworkType?.toAppPreferenceOrAuto(): AppNetworkPreference = when (this) {
        NetworkType.WIFI -> AppNetworkPreference.WIFI_PREFERRED
        NetworkType.MOBILE -> AppNetworkPreference.CELLULAR_PREFERRED
        NetworkType.ETHERNET -> AppNetworkPreference.ETHERNET_PREFERRED
        null -> AppNetworkPreference.AUTO
    }

    private fun allocateForNewConnectionInternal(
        candidates: List<ManagedUpstreamCandidate>,
        prefs: NetMergePreferences,
        appPreference: AppNetworkPreference = AppNetworkPreference.AUTO,
        appPackageName: String? = null,
        trafficPriority: TrafficPriority = TrafficPriority.NORMAL,
        updatePrimaryAnchor: Boolean = true
    ): UpstreamBinding? {
        val schedulable = candidates.map { c ->
            val d = c.detected
            SchedulableNetwork(
                networkId = d.networkId,
                networkType = d.networkType,
                hasInternetCapability = d.hasInternetCapability,
                isInternetValidated = d.isInternetValidated,
                isVpn = d.isVpn,
                isAvailable = d.isAvailable,
                isParticipating = prefs.isNetworkEnabled(d.networkType),
                isHealthy = healthMonitor.isHealthy(d.networkId),
                isDefaultNetwork = d.isDefaultNetwork,
                weight = prefs.weightFor(d.networkType),
                priority = prefs.priorityFor(d.networkType)
            )
        }

        val (chosen, usedFallback) = scheduler.selectNetworkWithPriority(
            candidates = schedulable,
            mode = prefs.schedulingMode,
            preferredNetworkType = appPreference.toNetworkTypeOrNull(),
            trafficPriority = trafficPriority
        )
        if (chosen == null) return null
        if (usedFallback && appPreference != AppNetworkPreference.AUTO) {
            VpnLog.w(
                "Preferred upstream $appPreference for ${appPackageName ?: "global"} unavailable; " +
                    "falling back to ${chosen.networkType} (${chosen.networkId}) via ${prefs.schedulingMode}"
            )
        }
        val match = candidates.firstOrNull { it.detected.networkId == chosen.networkId } ?: return null
        // Do not let per-flow BALANCED/WEIGHTED round-robin dispatches flip the stable primary anchor.
        val isRoundRobin = prefs.schedulingMode == SchedulingMode.BALANCED ||
            prefs.schedulingMode == SchedulingMode.WEIGHTED
        if (updatePrimaryAnchor && (lastSelectedNetworkId == null || (!isRoundRobin && appPreference == AppNetworkPreference.AUTO))) {
            lastSelectedNetworkId = match.detected.networkId
        }
        return toBinding(match, candidates)
    }

    private fun toBinding(
        candidate: ManagedUpstreamCandidate,
        allCandidates: List<ManagedUpstreamCandidate>
    ): UpstreamBinding {
        val d = candidate.detected
        val ownIpv4Dns = d.dnsServers.filter { Ipv4Address.parse(it) != null }
        val usingFallback = ownIpv4Dns.isEmpty()
        val effectiveFallback = (fallbackDnsProvider?.invoke() ?: fallbackIpv4Dns)
            .filter { Ipv4Address.parse(it) != null }
            .ifEmpty { DEFAULT_FALLBACK_IPV4_DNS }
        val effectiveDns = if (usingFallback) effectiveFallback else ownIpv4Dns
        val liveOtherDns = allCandidates
            .asSequence()
            .filter { it.detected.networkId != d.networkId }
            .flatMap { it.detected.dnsServers.asSequence() }
            .filter { it !in effectiveDns && Ipv4Address.parse(it) != null }
            .toSet()
        // Include DNS servers remembered from previously seen/disconnected interfaces so a cached
        // Wi-Fi router or ISP DNS IP configured on TUN is ALWAYS rewritten after switching to Cellular.
        val rememberedOtherDns = synchronized(lock) {
            historicalNetworkDns.entries
                .asSequence()
                .filter { it.key != d.networkId }
                .flatMap { it.value.asSequence() }
                .filter { it !in effectiveDns }
                .toSet()
        }
        val otherDns = liveOtherDns + rememberedOtherDns

        val summary = UpstreamNetworkSummary(
            networkId = d.networkId,
            networkType = d.networkType,
            interfaceName = d.interfaceName,
            ipv4DnsServers = effectiveDns,
            isValidated = d.isInternetValidated,
            isDefaultNetwork = d.isDefaultNetwork,
            usingFallbackDns = usingFallback
        )
        return UpstreamBinding(
            summary = summary,
            tcpBinder = candidate.tcpBinder,
            udpBinder = candidate.udpBinder,
            otherNetworkDnsServers = otherDns
        )
    }

    private fun lookupNetworkType(networkId: String): NetworkType? = synchronized(lock) {
        networkTypes[networkId]
    }

    companion object {
        val DEFAULT_FALLBACK_IPV4_DNS = listOf("8.8.8.8", "1.1.1.1")
        private const val MAX_HISTORICAL_DNS_NETWORKS = 32

        /**
         * Resolves the DNS server IP reachable through [assigned]'s bound Android network.
         * Never sends one interface's private/unique DNS IP over a different interface.
         * Keeps the original destination IP intact on the return packet header sent back to the app.
         */
        fun resolveDnsTargetForBinding(
            originalDestIp: ByteArray,
            assigned: UpstreamBinding
        ): ByteArray {
            val originalStr = Ipv4Address.format(originalDestIp)
            val assignedFirstDns = assigned.summary.ipv4DnsServers
                .firstNotNullOfOrNull { Ipv4Address.parse(it) }
                ?: return originalDestIp

            val isTunVirtual = originalStr.startsWith("10.89.0.")
            val belongsToOtherNetwork = originalStr in assigned.otherNetworkDnsServers
            val isPrivateNotOwnedByAssigned = isPrivateOrLinkLocalIpv4(originalDestIp) &&
                originalStr !in assigned.summary.ipv4DnsServers

            return if (isTunVirtual || belongsToOtherNetwork || isPrivateNotOwnedByAssigned) {
                if (belongsToOtherNetwork) {
                    VpnLog.d(
                        "DNS rewrite for network consistency: $originalStr -> " +
                            "${Ipv4Address.format(assignedFirstDns)} on ${assigned.summary.interfaceName ?: assigned.networkId}"
                    )
                }
                assignedFirstDns
            } else {
                originalDestIp
            }
        }

        private fun isPrivateOrLinkLocalIpv4(ip: ByteArray): Boolean {
            if (ip.size != 4) return false
            val b0 = ip[0].toInt() and 0xFF
            val b1 = ip[1].toInt() and 0xFF
            return when {
                b0 == 10 -> true
                b0 == 172 && b1 in 16..31 -> true
                b0 == 192 && b1 == 168 -> true
                b0 == 169 && b1 == 254 -> true
                b0 == 100 && b1 in 64..127 -> true // Carrier-grade NAT (RFC 6598)
                else -> false
            }
        }
    }
}

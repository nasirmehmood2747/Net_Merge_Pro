package com.nextgenfix.netmergepro.networking

import com.nextgenfix.netmergepro.model.AppNetworkPreference
import com.nextgenfix.netmergepro.model.AppRoutingConfig
import com.nextgenfix.netmergepro.model.BandwidthLimitSpec
import com.nextgenfix.netmergepro.model.Ipv4Cidr
import com.nextgenfix.netmergepro.model.PortRangeSpec
import com.nextgenfix.netmergepro.model.TrafficCategory
import com.nextgenfix.netmergepro.model.TrafficPriority
import com.nextgenfix.netmergepro.model.TrafficProtocolFilter
import com.nextgenfix.netmergepro.model.TrafficRule
import com.nextgenfix.netmergepro.model.TrafficRulesConfig

/**
 * Real metadata observable for a new IPv4 TCP/UDP connection.
 * Does NOT include encrypted HTTPS URLs or TLS payload content.
 */
data class TrafficFlowDescriptor(
    val isTcp: Boolean,
    val isDns: Boolean,
    val destinationIp: ByteArray,
    val destinationPort: Int,
    val packageName: String? = null
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TrafficFlowDescriptor) return false
        return isTcp == other.isTcp &&
            isDns == other.isDns &&
            destinationIp.contentEquals(other.destinationIp) &&
            destinationPort == other.destinationPort &&
            packageName == other.packageName
    }

    override fun hashCode(): Int {
        var result = isTcp.hashCode()
        result = 31 * result + isDns.hashCode()
        result = 31 * result + destinationIp.contentHashCode()
        result = 31 * result + destinationPort
        result = 31 * result + (packageName?.hashCode() ?: 0)
        return result
    }
}

/**
 * Honest transport-layer traffic classifier based strictly on protocol and port.
 */
object TrafficClassifier {
    fun classify(isTcp: Boolean, isDns: Boolean, destinationPort: Int): TrafficCategory {
        return when {
            isDns -> TrafficCategory.DNS
            isTcp && (destinationPort == 80 || destinationPort == 443) -> TrafficCategory.TCP_WEB
            isTcp -> TrafficCategory.TCP_OTHER
            else -> TrafficCategory.UDP_OTHER
        }
    }
}

/**
 * Deterministic decision produced once per NEW connection and pinned for that session's lifetime.
 */
data class RuleEvaluationResult(
    val matchedRule: TrafficRule?,
    val category: TrafficCategory,
    val networkPreference: AppNetworkPreference,
    val priority: TrafficPriority,
    val bandwidthLimit: BandwidthLimitSpec,
    val reason: String
)

/**
 * Pre-compiled immutable rule snapshot for fast, lock-free concurrent evaluation.
 */
private data class CompiledRule(
    val rule: TrafficRule,
    val cidr: Ipv4Cidr?,
    val ports: PortRangeSpec?
) {
    fun matches(flow: TrafficFlowDescriptor): Boolean {
        if (!rule.enabled) return false
        if (rule.packageName != null && rule.packageName != flow.packageName) return false
        val protocolOk = when (rule.protocol) {
            TrafficProtocolFilter.ANY -> true
            TrafficProtocolFilter.TCP -> flow.isTcp
            TrafficProtocolFilter.UDP -> !flow.isTcp
            TrafficProtocolFilter.DNS -> flow.isDns
        }
        if (!protocolOk) return false
        if (cidr != null && !cidr.matches(flow.destinationIp)) return false
        if (ports != null && !ports.matches(flow.destinationPort)) return false
        return true
    }
}

private data class CompiledSnapshot(
    val config: TrafficRulesConfig,
    val orderedRules: List<CompiledRule>
)

/**
 * Thread-safe, deterministic rule evaluation engine.
 *
 * Explicit precedence:
 * 1. First enabled custom [TrafficRule] (ascending `order`, tie-broken by `id`) matching all criteria.
 *    If that rule specifies `AUTO` network preference, inherit the Phase 6 per-app preference.
 * 2. Phase 6 per-app network preference + per-app priority/bandwidth overrides (if configured).
 * 3. Category priority and bandwidth limits (DNS is always exempt from bandwidth limiting).
 * 4. Global defaults (`NORMAL` priority, `AUTO` network preference, global limit or unlimited).
 */
class TrafficRuleEngine(initialConfig: TrafficRulesConfig = TrafficRulesConfig()) {
    @Volatile
    private var snapshot: CompiledSnapshot = compile(initialConfig)

    fun updateRules(config: TrafficRulesConfig) {
        snapshot = compile(config)
    }

    fun currentConfig(): TrafficRulesConfig = snapshot.config

    fun evaluate(
        flow: TrafficFlowDescriptor,
        appRoutingConfig: AppRoutingConfig = AppRoutingConfig()
    ): RuleEvaluationResult {
        val snap = snapshot
        val cfg = snap.config
        val category = TrafficClassifier.classify(flow.isTcp, flow.isDns, flow.destinationPort)
        val appPref = appRoutingConfig.networkPreferenceFor(flow.packageName)
        val appPriority = flow.packageName?.let { cfg.appPriorities[it] }
        val appLimit = flow.packageName?.let { cfg.appBandwidthLimits[it] }
        val catPriority = cfg.categoryPriorities[category] ?: TrafficPriority.NORMAL
        val catLimit = cfg.categoryBandwidthLimits[category]

        val matched = snap.orderedRules.firstOrNull { it.matches(flow) }?.rule
        if (matched != null) {
            val effectivePref = if (matched.networkPreference != AppNetworkPreference.AUTO) {
                matched.networkPreference
            } else {
                appPref
            }
            val rawLimit = when {
                !matched.bandwidthLimit.isUnlimited -> matched.bandwidthLimit
                appLimit != null && !appLimit.isUnlimited -> appLimit
                catLimit != null && !catLimit.isUnlimited -> catLimit
                else -> cfg.globalBandwidthLimit
            }
            val effectiveLimit = if (flow.isDns) BandwidthLimitSpec.UNLIMITED else rawLimit
            return RuleEvaluationResult(
                matchedRule = matched,
                category = category,
                networkPreference = effectivePref,
                priority = matched.priority,
                bandwidthLimit = effectiveLimit,
                reason = "Matched rule '${matched.name}'"
            )
        }

        val effectivePriority = appPriority ?: catPriority
        val rawLimit = when {
            appLimit != null && !appLimit.isUnlimited -> appLimit
            catLimit != null && !catLimit.isUnlimited -> catLimit
            else -> cfg.globalBandwidthLimit
        }
        val effectiveLimit = if (flow.isDns) BandwidthLimitSpec.UNLIMITED else rawLimit
        val reason = when {
            appPriority != null -> "Per-app priority (${flow.packageName})"
            appPref != AppNetworkPreference.AUTO -> "Per-app network preference (${flow.packageName})"
            else -> "Category default (${category.name})"
        }
        return RuleEvaluationResult(
            matchedRule = null,
            category = category,
            networkPreference = appPref,
            priority = effectivePriority,
            bandwidthLimit = effectiveLimit,
            reason = reason
        )
    }

    private fun compile(config: TrafficRulesConfig): CompiledSnapshot {
        val norm = config.normalized()
        val compiled = norm.rules.map { rule ->
            CompiledRule(
                rule = rule,
                cidr = Ipv4Cidr.parse(rule.destinationCidr),
                ports = PortRangeSpec.parse(rule.destinationPortRange)
            )
        }
        return CompiledSnapshot(config = norm, orderedRules = compiled)
    }
}

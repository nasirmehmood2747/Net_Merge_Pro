package com.nextgenfix.netmergepro.networking

import com.nextgenfix.netmergepro.model.NetworkType
import com.nextgenfix.netmergepro.model.SchedulingMode
import com.nextgenfix.netmergepro.model.TrafficPriority

/**
 * Snapshot of a candidate upstream network evaluated by [NetworkScheduler].
 */
data class SchedulableNetwork(
    val networkId: String,
    val networkType: NetworkType,
    val hasInternetCapability: Boolean,
    val isInternetValidated: Boolean,
    val isVpn: Boolean = false,
    val isAvailable: Boolean = true,
    val isParticipating: Boolean = true,
    val isHealthy: Boolean = true,
    val isDefaultNetwork: Boolean = false,
    val weight: Int = 50,
    val priority: Int = 1
) {
    /**
     * Strict upstream eligibility invariant:
     * Never select VPN networks, disconnected networks, disabled networks,
     * unhealthy networks, or networks lacking INTERNET/VALIDATED capability.
     */
    fun isEligible(): Boolean =
        isAvailable &&
            !isVpn &&
            hasInternetCapability &&
            isInternetValidated &&
            isParticipating &&
            isHealthy
}

/**
 * Deterministic, thread-safe connection-level scheduler supporting:
 * - [SchedulingMode.PRIORITY]: highest-priority (lowest priority number) healthy network.
 * - [SchedulingMode.WEIGHTED]: smooth weighted round-robin (SWRR) according to configured weights.
 * - [SchedulingMode.BALANCED]: deterministic round-robin across eligible networks.
 * - [SchedulingMode.WIFI_FIRST]: prefer Wi-Fi, falling back to other healthy networks by priority.
 * - [SchedulingMode.CELLULAR_FIRST]: prefer Cellular, falling back to other healthy networks by priority.
 *
 * Phase 7 adds priority-aware selection ([selectNetworkWithPriority]) with anti-starvation:
 * CRITICAL/HIGH flows prefer the highest-priority healthy network when no explicit network
 * preference overrides them, while after [ANTI_STARVATION_THRESHOLD] consecutive elevated
 * dispatches, NORMAL/LOW flows are guaranteed fair scheduling rotation.
 *
 * This distributes separate connections across upstream networks; it does NOT perform
 * packet-level bonding or single-flow bandwidth aggregation.
 */
class NetworkScheduler {
    private val lock = Any()
    private var roundRobinCursor: Int = 0
    private val smoothWeights = linkedMapOf<String, Int>()
    private var consecutiveHighPriorityDispatches: Int = 0

    fun selectNetwork(
        candidates: List<SchedulableNetwork>,
        mode: SchedulingMode
    ): SchedulableNetwork? = selectNetworkWithPreference(candidates, mode, preferredNetworkType = null).first

    /**
     * Selects a network honoring an optional per-app [preferredNetworkType].
     * Returns pair of (selectedNetwork, usedFallback).
     * Never returns an ineligible/unavailable network: if [preferredNetworkType] is not healthy,
     * falls back cleanly to the global Phase 5 [mode].
     */
    fun selectNetworkWithPreference(
        candidates: List<SchedulableNetwork>,
        mode: SchedulingMode,
        preferredNetworkType: NetworkType?
    ): Pair<SchedulableNetwork?, Boolean> = selectNetworkWithPriority(
        candidates = candidates,
        mode = mode,
        preferredNetworkType = preferredNetworkType,
        trafficPriority = TrafficPriority.NORMAL
    )

    /**
     * Priority-aware selection with explicit anti-starvation guarantees.
     * - If [preferredNetworkType] is healthy, honors it directly.
     * - For [TrafficPriority.CRITICAL] / [TrafficPriority.HIGH] without an explicit preference,
     *   prefers the lowest-rank (highest-priority) healthy network unless anti-starvation yields
     *   a turn to the global fair scheduler.
     * - For [TrafficPriority.NORMAL] / [TrafficPriority.LOW], uses the global [mode] and resets
     *   the elevated dispatch counter when anti-starvation triggers.
     */
    fun selectNetworkWithPriority(
        candidates: List<SchedulableNetwork>,
        mode: SchedulingMode,
        preferredNetworkType: NetworkType?,
        trafficPriority: TrafficPriority
    ): Pair<SchedulableNetwork?, Boolean> = synchronized(lock) {
        val eligible = candidates
            .filter { it.isEligible() }
            .sortedWith(stableComparator)

        if (eligible.isEmpty()) {
            smoothWeights.clear()
            consecutiveHighPriorityDispatches = 0
            return@synchronized null to false
        }

        val eligibleIds = eligible.map { it.networkId }.toSet()
        smoothWeights.keys.retainAll(eligibleIds)

        if (preferredNetworkType != null) {
            val preferredMatches = eligible.filter { it.networkType == preferredNetworkType }
            if (preferredMatches.isNotEmpty()) {
                recordDispatch(trafficPriority)
                return@synchronized selectByPriority(preferredMatches) to false
            }
            // Explicit fallback policy: preferred network unavailable/unhealthy -> fall back to global schedule.
            val fallback = dispatchByMode(eligible, mode, trafficPriority, allowPriorityBoost = true)
            return@synchronized fallback to true
        }

        val selected = dispatchByMode(eligible, mode, trafficPriority, allowPriorityBoost = true)
        return@synchronized selected to false
    }

    private fun dispatchByMode(
        eligible: List<SchedulableNetwork>,
        mode: SchedulingMode,
        trafficPriority: TrafficPriority,
        allowPriorityBoost: Boolean
    ): SchedulableNetwork {
        val isElevated = trafficPriority == TrafficPriority.CRITICAL || trafficPriority == TrafficPriority.HIGH
        if (allowPriorityBoost && isElevated && eligible.size > 1 &&
            consecutiveHighPriorityDispatches < ANTI_STARVATION_THRESHOLD
        ) {
            consecutiveHighPriorityDispatches++
            return selectByPriority(eligible)
        }

        // Anti-starvation or normal/low dispatch: use the configured global scheduling mode.
        if (consecutiveHighPriorityDispatches >= ANTI_STARVATION_THRESHOLD || !isElevated) {
            consecutiveHighPriorityDispatches = 0
        }

        return when (mode) {
            SchedulingMode.PRIORITY -> selectByPriority(eligible)
            SchedulingMode.WEIGHTED -> selectSmoothWeighted(eligible)
            SchedulingMode.BALANCED -> selectBalancedRoundRobin(eligible)
            SchedulingMode.WIFI_FIRST -> selectPreferredType(eligible, NetworkType.WIFI)
            SchedulingMode.CELLULAR_FIRST -> selectPreferredType(eligible, NetworkType.MOBILE)
        }
    }

    private fun recordDispatch(trafficPriority: TrafficPriority) {
        if (trafficPriority == TrafficPriority.CRITICAL || trafficPriority == TrafficPriority.HIGH) {
            consecutiveHighPriorityDispatches = (consecutiveHighPriorityDispatches + 1)
                .coerceAtMost(ANTI_STARVATION_THRESHOLD)
        } else {
            consecutiveHighPriorityDispatches = 0
        }
    }

    fun reset() = synchronized(lock) {
        roundRobinCursor = 0
        smoothWeights.clear()
        consecutiveHighPriorityDispatches = 0
    }

    private fun selectByPriority(eligible: List<SchedulableNetwork>): SchedulableNetwork {
        return eligible.minWith(
            compareBy<SchedulableNetwork>(
                { it.priority },
                { if (it.isDefaultNetwork) 0 else 1 },
                { it.networkType.ordinal },
                { it.networkId }
            )
        )
    }

    private fun selectPreferredType(
        eligible: List<SchedulableNetwork>,
        preferredType: NetworkType
    ): SchedulableNetwork {
        val preferred = eligible.filter { it.networkType == preferredType }
        return if (preferred.isNotEmpty()) {
            selectByPriority(preferred)
        } else {
            selectByPriority(eligible)
        }
    }

    private fun selectBalancedRoundRobin(eligible: List<SchedulableNetwork>): SchedulableNetwork {
        val index = ((roundRobinCursor % eligible.size) + eligible.size) % eligible.size
        roundRobinCursor = (index + 1) % eligible.size
        return eligible[index]
    }

    /**
     * Smooth Weighted Round-Robin (Nginx SWRR) for deterministic proportional distribution
     * without bursty runs of consecutive connections on a single link.
     */
    private fun selectSmoothWeighted(eligible: List<SchedulableNetwork>): SchedulableNetwork {
        if (eligible.size == 1) return eligible[0]

        var totalWeight = 0
        var best: SchedulableNetwork = eligible[0]
        var bestCurrent = Int.MIN_VALUE

        for (candidate in eligible) {
            val effectiveWeight = candidate.weight.coerceAtLeast(1)
            totalWeight += effectiveWeight
            val updated = (smoothWeights[candidate.networkId] ?: 0) + effectiveWeight
            smoothWeights[candidate.networkId] = updated
            if (updated > bestCurrent) {
                bestCurrent = updated
                best = candidate
            }
        }

        smoothWeights[best.networkId] = (smoothWeights[best.networkId] ?: 0) - totalWeight
        return best
    }

    companion object {
        const val ANTI_STARVATION_THRESHOLD = 4
        private val stableComparator = compareBy<SchedulableNetwork>(
            { it.networkType.ordinal },
            { it.networkId }
        )
    }
}

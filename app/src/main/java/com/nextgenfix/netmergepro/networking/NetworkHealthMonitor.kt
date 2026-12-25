package com.nextgenfix.netmergepro.networking

import com.nextgenfix.netmergepro.model.DetectedNetwork
import com.nextgenfix.netmergepro.model.FailoverEvent
import com.nextgenfix.netmergepro.model.NetworkHealthSnapshot
import com.nextgenfix.netmergepro.model.NetworkHealthState
import com.nextgenfix.netmergepro.model.NetworkType
import com.nextgenfix.netmergepro.vpn.engine.VpnLog
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Monitors per-network health across:
 * - Disconnection
 * - Loss of NET_CAPABILITY_INTERNET
 * - Loss of NET_CAPABILITY_VALIDATED
 * - Repeated socket connection failures
 * - Repeated DNS timeouts
 * - Repeated upstream response failures
 *
 * Marks unhealthy networks unavailable to new connections, emits bounded [FailoverEvent] history,
 * and automatically restores networks once capabilities are valid again and either recovery
 * cooldown elapses or real upstream traffic succeeds.
 */
class NetworkHealthMonitor(
    @Volatile private var connectFailureThreshold: Int = DEFAULT_CONNECT_FAILURE_THRESHOLD,
    @Volatile private var dnsTimeoutThreshold: Int = DEFAULT_DNS_TIMEOUT_THRESHOLD,
    @Volatile private var responseFailureThreshold: Int = DEFAULT_RESPONSE_FAILURE_THRESHOLD,
    @Volatile private var unhealthyCooldownMs: Long = DEFAULT_UNHEALTHY_COOLDOWN_MS,
    private val maxEvents: Int = DEFAULT_MAX_FAILOVER_EVENTS,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private val lock = Any()
    private val entries = linkedMapOf<String, MutableHealthEntry>()
    private val events = ArrayDeque<FailoverEvent>()
    private val unhealthyListeners = CopyOnWriteArrayList<(networkId: String, reason: String, shouldCloseSessions: Boolean) -> Unit>()

    fun updateSensitivity(sensitivity: com.nextgenfix.netmergepro.model.FailoverSensitivity) {
        when (sensitivity) {
            com.nextgenfix.netmergepro.model.FailoverSensitivity.FAST -> {
                connectFailureThreshold = 2
                dnsTimeoutThreshold = 2
                responseFailureThreshold = 2
                unhealthyCooldownMs = 10_000L
            }
            com.nextgenfix.netmergepro.model.FailoverSensitivity.BALANCED -> {
                connectFailureThreshold = DEFAULT_CONNECT_FAILURE_THRESHOLD
                dnsTimeoutThreshold = DEFAULT_DNS_TIMEOUT_THRESHOLD
                responseFailureThreshold = DEFAULT_RESPONSE_FAILURE_THRESHOLD
                unhealthyCooldownMs = DEFAULT_UNHEALTHY_COOLDOWN_MS
            }
            com.nextgenfix.netmergepro.model.FailoverSensitivity.CONSERVATIVE -> {
                connectFailureThreshold = 5
                dnsTimeoutThreshold = 5
                responseFailureThreshold = 6
                unhealthyCooldownMs = 30_000L
            }
        }
    }

    private data class MutableHealthEntry(
        val networkId: String,
        var networkType: NetworkType,
        var hasInternet: Boolean = true,
        var isValidated: Boolean = true,
        var isAvailable: Boolean = true,
        var isVpn: Boolean = false,
        var state: NetworkHealthState = NetworkHealthState.HEALTHY,
        var consecutiveConnectFailures: Int = 0,
        var consecutiveDnsTimeouts: Int = 0,
        var consecutiveResponseFailures: Int = 0,
        var reason: String? = null,
        var markedUnhealthyAtMs: Long = 0L,
        var lastUpdatedEpochMs: Long = 0L
    ) {
        fun toSnapshot(): NetworkHealthSnapshot = NetworkHealthSnapshot(
            networkId = networkId,
            networkType = networkType,
            state = state,
            consecutiveConnectFailures = consecutiveConnectFailures,
            consecutiveDnsTimeouts = consecutiveDnsTimeouts,
            consecutiveResponseFailures = consecutiveResponseFailures,
            reason = reason,
            lastUpdatedEpochMs = lastUpdatedEpochMs
        )
    }

    fun addUnhealthyListener(listener: (networkId: String, reason: String, shouldCloseSessions: Boolean) -> Unit) {
        unhealthyListeners.addIfAbsent(listener)
    }

    fun removeUnhealthyListener(listener: (networkId: String, reason: String, shouldCloseSessions: Boolean) -> Unit) {
        unhealthyListeners.remove(listener)
    }

    fun onNetworkCapabilitiesUpdated(detected: DetectedNetwork) {
        val now = clockMs()
        var transitionToNotify: Triple<String, String, Boolean>? = null

        synchronized(lock) {
            val entry = entries.getOrPut(detected.networkId) {
                MutableHealthEntry(
                    networkId = detected.networkId,
                    networkType = detected.networkType,
                    lastUpdatedEpochMs = now
                )
            }
            entry.networkType = detected.networkType
            entry.hasInternet = detected.hasInternetCapability
            entry.isValidated = detected.isInternetValidated
            entry.isAvailable = detected.isAvailable
            entry.isVpn = detected.isVpn
            entry.lastUpdatedEpochMs = now

            when {
                detected.isVpn -> {
                    transitionToNotify = transitionLocked(
                        entry,
                        NetworkHealthState.UNHEALTHY,
                        "VPN network excluded from upstream",
                        now,
                        closeSessions = true
                    )
                }
                !detected.isAvailable -> {
                    transitionToNotify = transitionLocked(
                        entry,
                        NetworkHealthState.UNHEALTHY,
                        "Network disconnected",
                        now,
                        closeSessions = true
                    )
                }
                !detected.hasInternetCapability -> {
                    transitionToNotify = transitionLocked(
                        entry,
                        NetworkHealthState.UNHEALTHY,
                        "Lost INTERNET capability",
                        now,
                        closeSessions = true
                    )
                }
                !detected.isInternetValidated -> {
                    transitionToNotify = transitionLocked(
                        entry,
                        NetworkHealthState.UNHEALTHY,
                        "Lost VALIDATED status",
                        now,
                        closeSessions = false
                    )
                }
                else -> {
                    // Capabilities are fully healthy again.
                    val hasSocketFailures = entry.consecutiveConnectFailures >= connectFailureThreshold ||
                        entry.consecutiveDnsTimeouts >= dnsTimeoutThreshold ||
                        entry.consecutiveResponseFailures >= responseFailureThreshold
                    if (entry.state == NetworkHealthState.UNHEALTHY && !hasSocketFailures) {
                        resetFailureCountersLocked(entry)
                        transitionLocked(entry, NetworkHealthState.HEALTHY, "Internet validated", now, closeSessions = false)
                    } else if (entry.state == NetworkHealthState.UNHEALTHY &&
                        now - entry.markedUnhealthyAtMs >= unhealthyCooldownMs
                    ) {
                        resetFailureCountersLocked(entry)
                        transitionLocked(entry, NetworkHealthState.HEALTHY, "Recovered after cooldown", now, closeSessions = false)
                    }
                }
            }
        }

        transitionToNotify?.let { (netId, reason, closeSessions) ->
            notifyUnhealthy(netId, reason, closeSessions)
        }
    }

    fun onNetworkLost(networkId: String, closedSessions: Int = 0) {
        val now = clockMs()
        synchronized(lock) {
            val entry = entries[networkId] ?: return
            entry.isAvailable = false
            entry.lastUpdatedEpochMs = now
            transitionLocked(
                entry = entry,
                newState = NetworkHealthState.UNHEALTHY,
                reason = "Network disconnected",
                now = now,
                closeSessions = true,
                closedSessions = closedSessions
            )
            entries.remove(networkId)
        }
    }

    fun recordConnectSuccess(networkId: String, networkType: NetworkType) {
        val now = clockMs()
        synchronized(lock) {
            val entry = entries.getOrPut(networkId) {
                MutableHealthEntry(networkId = networkId, networkType = networkType, lastUpdatedEpochMs = now)
            }
            entry.networkType = networkType
            entry.lastUpdatedEpochMs = now
            entry.consecutiveConnectFailures = 0
            if (entry.hasInternet && entry.isValidated && entry.isAvailable && !entry.isVpn &&
                entry.consecutiveDnsTimeouts < dnsTimeoutThreshold &&
                entry.consecutiveResponseFailures < responseFailureThreshold &&
                entry.state != NetworkHealthState.HEALTHY
            ) {
                entry.consecutiveDnsTimeouts = 0
                entry.consecutiveResponseFailures = 0
                transitionLocked(entry, NetworkHealthState.HEALTHY, "Connection succeeded", now, closeSessions = false)
            }
        }
    }

    fun recordResponseReceived(networkId: String, networkType: NetworkType) {
        val now = clockMs()
        synchronized(lock) {
            val entry = entries.getOrPut(networkId) {
                MutableHealthEntry(networkId = networkId, networkType = networkType, lastUpdatedEpochMs = now)
            }
            entry.networkType = networkType
            entry.lastUpdatedEpochMs = now
            entry.consecutiveResponseFailures = 0
            entry.consecutiveDnsTimeouts = 0
            if (entry.hasInternet && entry.isValidated && entry.isAvailable && !entry.isVpn &&
                entry.state != NetworkHealthState.HEALTHY
            ) {
                entry.consecutiveConnectFailures = 0
                transitionLocked(entry, NetworkHealthState.HEALTHY, "Upstream response received", now, closeSessions = false)
            }
        }
    }

    fun recordConnectFailure(networkId: String, networkType: NetworkType, reason: String) {
        val now = clockMs()
        var transitionToNotify: Triple<String, String, Boolean>? = null
        synchronized(lock) {
            val entry = entries.getOrPut(networkId) {
                MutableHealthEntry(networkId = networkId, networkType = networkType, lastUpdatedEpochMs = now)
            }
            entry.networkType = networkType
            entry.lastUpdatedEpochMs = now
            entry.consecutiveConnectFailures++
            val newState = when {
                entry.consecutiveConnectFailures >= connectFailureThreshold -> NetworkHealthState.UNHEALTHY
                else -> NetworkHealthState.DEGRADED
            }
            if (newState != entry.state) {
                transitionToNotify = transitionLocked(
                    entry,
                    newState,
                    "Connect failures (${entry.consecutiveConnectFailures}): $reason",
                    now,
                    closeSessions = false
                )
            }
        }
        transitionToNotify?.let { (netId, r, closeSessions) -> notifyUnhealthy(netId, r, closeSessions) }
    }

    fun recordNetworkUnavailable(networkId: String, networkType: NetworkType, reason: String) {
        val now = clockMs()
        var transitionToNotify: Triple<String, String, Boolean>? = null
        synchronized(lock) {
            val entry = entries.getOrPut(networkId) {
                MutableHealthEntry(networkId = networkId, networkType = networkType, lastUpdatedEpochMs = now)
            }
            entry.networkType = networkType
            entry.isAvailable = false
            entry.consecutiveConnectFailures = maxOf(entry.consecutiveConnectFailures, connectFailureThreshold)
            entry.lastUpdatedEpochMs = now
            transitionToNotify = transitionLocked(
                entry = entry,
                newState = NetworkHealthState.UNHEALTHY,
                reason = "Network unavailable: $reason",
                now = now,
                closeSessions = true
            )
        }
        transitionToNotify?.let { (netId, r, closeSessions) -> notifyUnhealthy(netId, r, closeSessions) }
    }

    fun recordDnsTimeout(networkId: String, networkType: NetworkType) {
        val now = clockMs()
        var transitionToNotify: Triple<String, String, Boolean>? = null
        synchronized(lock) {
            val entry = entries.getOrPut(networkId) {
                MutableHealthEntry(networkId = networkId, networkType = networkType, lastUpdatedEpochMs = now)
            }
            entry.networkType = networkType
            entry.lastUpdatedEpochMs = now
            entry.consecutiveDnsTimeouts++
            val degradedThreshold = minOf(2, dnsTimeoutThreshold)
            val newState = when {
                entry.consecutiveDnsTimeouts >= dnsTimeoutThreshold -> NetworkHealthState.UNHEALTHY
                entry.consecutiveDnsTimeouts >= degradedThreshold -> NetworkHealthState.DEGRADED
                else -> entry.state
            }
            if (newState != entry.state) {
                transitionToNotify = transitionLocked(
                    entry,
                    newState,
                    "Repeated DNS timeouts (${entry.consecutiveDnsTimeouts})",
                    now,
                    closeSessions = false
                )
            }
        }
        transitionToNotify?.let { (netId, r, closeSessions) -> notifyUnhealthy(netId, r, closeSessions) }
    }

    fun recordResponseFailure(networkId: String, networkType: NetworkType, reason: String) {
        val now = clockMs()
        var transitionToNotify: Triple<String, String, Boolean>? = null
        synchronized(lock) {
            val entry = entries.getOrPut(networkId) {
                MutableHealthEntry(networkId = networkId, networkType = networkType, lastUpdatedEpochMs = now)
            }
            entry.networkType = networkType
            entry.lastUpdatedEpochMs = now
            entry.consecutiveResponseFailures++
            val newState = when {
                entry.consecutiveResponseFailures >= responseFailureThreshold -> NetworkHealthState.UNHEALTHY
                else -> NetworkHealthState.DEGRADED
            }
            if (newState != entry.state) {
                transitionToNotify = transitionLocked(
                    entry,
                    newState,
                    "Upstream response failures (${entry.consecutiveResponseFailures}): $reason",
                    now,
                    closeSessions = false
                )
            }
        }
        transitionToNotify?.let { (netId, r, closeSessions) -> notifyUnhealthy(netId, r, closeSessions) }
    }

    fun recordClosedSessionsForLastEvent(networkId: String, closedCount: Int) {
        if (closedCount <= 0) return
        synchronized(lock) {
            val idx = events.indexOfLast { it.networkId == networkId }
            if (idx >= 0) {
                val list = events.toMutableList()
                list[idx] = list[idx].copy(closedSessions = closedCount)
                events.clear()
                list.forEach { events.addLast(it) }
            }
        }
    }

    /**
     * Checks whether [networkId] is eligible for new connections right now.
     * Evaluates cooldown recovery if capabilities are still valid.
     */
    fun isHealthy(networkId: String): Boolean {
        val now = clockMs()
        synchronized(lock) {
            val entry = entries[networkId] ?: return true
            if (entry.isVpn || !entry.isAvailable || !entry.hasInternet || !entry.isValidated) {
                return false
            }
            if (entry.state == NetworkHealthState.UNHEALTHY) {
                if (now - entry.markedUnhealthyAtMs >= unhealthyCooldownMs) {
                    resetFailureCountersLocked(entry)
                    transitionLocked(entry, NetworkHealthState.HEALTHY, "Recovered after cooldown", now, closeSessions = false)
                    return true
                }
                return false
            }
            return true
        }
    }

    fun snapshot(networkId: String): NetworkHealthSnapshot? = synchronized(lock) {
        entries[networkId]?.toSnapshot()
    }

    fun allSnapshots(): List<NetworkHealthSnapshot> = synchronized(lock) {
        entries.values.map { it.toSnapshot() }
    }

    fun failoverEvents(): List<FailoverEvent> = synchronized(lock) {
        events.toList().asReversed()
    }

    fun reset() = synchronized(lock) {
        entries.clear()
        events.clear()
    }

    private fun resetFailureCountersLocked(entry: MutableHealthEntry) {
        entry.consecutiveConnectFailures = 0
        entry.consecutiveDnsTimeouts = 0
        entry.consecutiveResponseFailures = 0
    }

    private fun transitionLocked(
        entry: MutableHealthEntry,
        newState: NetworkHealthState,
        reason: String,
        now: Long,
        closeSessions: Boolean,
        closedSessions: Int = 0
    ): Triple<String, String, Boolean>? {
        val prev = entry.state
        if (prev == newState && entry.reason == reason) return null
        entry.state = newState
        entry.reason = reason
        entry.lastUpdatedEpochMs = now
        if (newState == NetworkHealthState.UNHEALTHY && prev != NetworkHealthState.UNHEALTHY) {
            entry.markedUnhealthyAtMs = now
        }
        val event = FailoverEvent(
            timestampEpochMs = now,
            networkId = entry.networkId,
            networkType = entry.networkType,
            fromState = prev,
            toState = newState,
            reason = reason,
            closedSessions = closedSessions
        )
        events.addLast(event)
        while (events.size > maxEvents) {
            events.removeFirst()
        }
        VpnLog.i(
            "Health ${entry.networkType} (${entry.networkId}): $prev -> $newState | $reason"
        )
        return if (newState == NetworkHealthState.UNHEALTHY && prev != NetworkHealthState.UNHEALTHY) {
            Triple(entry.networkId, reason, closeSessions)
        } else {
            null
        }
    }

    private fun notifyUnhealthy(networkId: String, reason: String, closeSessions: Boolean) {
        unhealthyListeners.forEach { listener ->
            try {
                listener(networkId, reason, closeSessions)
            } catch (_: RuntimeException) {
                // Keep monitoring isolated from listener failures.
            }
        }
    }

    companion object {
        const val DEFAULT_CONNECT_FAILURE_THRESHOLD = 3
        const val DEFAULT_DNS_TIMEOUT_THRESHOLD = 3
        const val DEFAULT_RESPONSE_FAILURE_THRESHOLD = 4
        const val DEFAULT_UNHEALTHY_COOLDOWN_MS = 15_000L
        const val DEFAULT_MAX_FAILOVER_EVENTS = 50

        /**
         * Identifies socket-binding errors indicating that the Android [android.net.Network] handle
         * no longer exists or is unreachable (for example Linux `ENONET` after Wi-Fi drops).
         */
        fun isStaleBindError(message: String?): Boolean {
            if (message.isNullOrBlank()) return false
            val upper = message.uppercase()
            return upper.contains("ENONET") ||
                upper.contains("NETWORK_UNAVAILABLE") ||
                upper.contains("NO LONGER AVAILABLE") ||
                upper.contains("NO SUCH DEVICE") ||
                upper.contains("ENODEV") ||
                upper.contains("STALE_NETWORK")
        }
    }
}

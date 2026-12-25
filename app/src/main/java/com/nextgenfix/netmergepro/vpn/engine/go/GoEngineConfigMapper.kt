package com.nextgenfix.netmergepro.vpn.engine.go

import com.nextgenfix.netmergepro.model.DetectedNetwork
import com.nextgenfix.netmergepro.model.NetMergePreferences
import com.nextgenfix.netmergepro.model.NetworkType
import com.nextgenfix.netmergepro.model.SchedulingMode
import com.nextgenfix.netmergepro.vpn.engine.Ipv4Address
import org.json.JSONArray
import org.json.JSONObject

/**
 * Strict JSON serializers and parsers matching `go/netmergeengine/API_CONTRACT.md` v1.0.0.
 *
 * Important contract invariants enforced here:
 * - `NetworkDescriptor[]` excludes VPN interfaces (`isVpn == true` is rejected by Go).
 * - `NetworkPolicy.priorities` and `weights` must be strictly `> 0`; Kotlin's `0..10` priority
 *   scale (e.g., Ethernet default `0`) is shifted to `p + 1` (`1..11`).
 * - `NetworkPolicy.pinFlowsToNetwork` is always `true` (single-flow bonding is unsupported).
 */
object GoEngineConfigMapper {

    fun toNetworkDescriptorsJson(
        networks: List<DetectedNetwork>,
        preferences: NetMergePreferences
    ): String {
        val array = JSONArray()
        val seenIds = mutableSetOf<String>()

        networks.forEach { net ->
            val trimmedId = net.networkId.trim()
            if (net.isVpn || !net.isNotVpnCapability || trimmedId.isEmpty() || !seenIds.add(trimmedId)) {
                return@forEach
            }
            val ipv4Dns = JSONArray()
            val ipv6Dns = JSONArray()
            net.dnsServers.forEach { rawDns ->
                val dns = rawDns.trim()
                if (dns.isEmpty()) return@forEach
                if (Ipv4Address.parse(dns) != null) {
                    ipv4Dns.put(dns)
                } else if (dns.contains(':')) {
                    ipv6Dns.put(dns)
                }
            }

            val obj = JSONObject().apply {
                put("networkId", trimmedId)
                put("networkType", net.networkType.name)
                put("interfaceName", net.interfaceName ?: "")
                put("isValidated", net.isInternetValidated)
                put("isAvailable", net.isAvailable)
                put("isVpn", false)
                put("isDefault", net.isDefaultNetwork)
                put("ipv4DnsServers", ipv4Dns)
                put("ipv6DnsServers", ipv6Dns)
                put("weight", preferences.weightFor(net.networkType).coerceAtLeast(1))
                // Descriptor allows >= 0; keep consistent with policy scale (>= 1).
                put("priority", (preferences.priorityFor(net.networkType) + 1).coerceAtLeast(1))
            }
            array.put(obj)
        }
        return array.toString()
    }

    fun toNetworkPolicyJson(
        preferences: NetMergePreferences,
        schedulingModeOverride: SchedulingMode? = null
    ): String {
        val mode = schedulingModeOverride ?: preferences.schedulingMode
        val enabledTypes = JSONArray()
        val weights = JSONObject()
        val priorities = JSONObject()

        NetworkType.entries.forEach { type ->
            if (preferences.isNetworkEnabled(type)) {
                enabledTypes.put(type.name)
            }
            weights.put(type.name, preferences.weightFor(type).coerceAtLeast(1))
            // Go PolicyStore rejects priorities <= 0; shift Kotlin's 0..10 scale to 1..11.
            priorities.put(type.name, (preferences.priorityFor(type) + 1).coerceAtLeast(1))
        }

        return JSONObject().apply {
            put("schedulingMode", mode.name)
            put("enabledTypes", enabledTypes)
            put("weights", weights)
            put("priorities", priorities)
            put("pinFlowsToNetwork", true)
        }.toString()
    }

    fun parseEngineInfo(json: String): GoEngineInfo? {
        if (json.isBlank()) return null
        return try {
            val obj = JSONObject(json)
            GoEngineInfo(
                version = obj.optString("version", ""),
                phase = obj.optString("phase", ""),
                stackBackend = obj.optString("stackBackend", ""),
                forwardingImplemented = obj.optBoolean("forwardingImplemented", false),
                supportsIpv6 = obj.optBoolean("supportsIpv6", false),
                defaultMtu = obj.optLong("defaultMtu", 1500L),
                requires16KbAlignment = obj.optBoolean("requires16KbAlignment", true),
                applicationIdTarget = obj.optString("applicationIdTarget", "")
            )
        } catch (_: Exception) {
            null
        }
    }

    fun parseMetricsSnapshot(json: String): GoMetricsSnapshot? {
        if (json.isBlank()) return null
        return try {
            val obj = JSONObject(json)
            GoMetricsSnapshot(
                isRunning = obj.optBoolean("isRunning", false),
                forwardingImplemented = obj.optBoolean("forwardingImplemented", false),
                tunPacketsReceived = obj.optLong("tunPacketsReceived", 0L),
                ipv4PacketsReceived = obj.optLong("ipv4PacketsReceived", 0L),
                ipv6PacketsReceived = obj.optLong("ipv6PacketsReceived", 0L),
                tcpPacketsReceived = obj.optLong("tcpPacketsReceived", 0L),
                udpPacketsReceived = obj.optLong("udpPacketsReceived", 0L),
                upstreamConnectionsEstablished = obj.optLong("upstreamConnectionsEstablished", 0L),
                upstreamResponsesReceived = obj.optLong("upstreamResponsesReceived", 0L),
                packetsWrittenToTun = obj.optLong("packetsWrittenToTun", 0L),
                packetsDropped = obj.optLong("packetsDropped", 0L),
                activeTcpConnections = obj.optLong("activeTcpConnections", 0L),
                activeUdpSessions = obj.optLong("activeUdpSessions", 0L),
                dnsQueriesSent = obj.optLong("dnsQueriesSent", 0L),
                dnsResponsesReceived = obj.optLong("dnsResponsesReceived", 0L),
                dnsTimeouts = obj.optLong("dnsTimeouts", 0L),
                dnsReceiveErrors = obj.optLong("dnsReceiveErrors", 0L),
                bytesReceived = obj.optLong("bytesReceived", 0L),
                bytesTransmitted = obj.optLong("bytesTransmitted", 0L),
                protectFailures = obj.optLong("protectFailures", 0L),
                bindFailures = obj.optLong("bindFailures", 0L),
                engineErrors = obj.optLong("engineErrors", 0L),
                lastError = obj.optString("lastError", "")
            )
        } catch (_: Exception) {
            null
        }
    }
}

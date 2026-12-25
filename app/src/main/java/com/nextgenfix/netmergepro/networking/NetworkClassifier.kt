package com.nextgenfix.netmergepro.networking

import android.net.NetworkCapabilities
import android.telephony.TelephonyManager
import com.nextgenfix.netmergepro.model.ConnectionState
import com.nextgenfix.netmergepro.model.DetectedNetwork
import com.nextgenfix.netmergepro.model.NetworkInterfaceStatus
import com.nextgenfix.netmergepro.model.NetworkType
import com.nextgenfix.netmergepro.model.TrafficSummary

/**
 * Pure classification and aggregation rules for Android network detection.
 * Isolated from Android system services so every state transition is deterministically testable.
 */
object NetworkClassifier {

    /**
     * Classifies [NetworkCapabilities] into a supported [NetworkType].
     * Pure VPN tunnels are ignored so we only report physical/underlying transports.
     */
    fun classifyTransport(capabilities: NetworkCapabilities): NetworkType? {
        return classifyTransportFlags(
            hasWifi = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
            hasCellular = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
            hasEthernet = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET),
            isVpn = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        )
    }

    /**
     * Pure transport-flag classifier.
     * Always ignores VPN tunnels (including VPNs backed by an underlying Wi-Fi/Cellular/Ethernet
     * transport via setUnderlyingNetworks) so NetMergePro never treats its own TUN as upstream.
     */
    fun classifyTransportFlags(
        hasWifi: Boolean,
        hasCellular: Boolean,
        hasEthernet: Boolean,
        isVpn: Boolean = false
    ): NetworkType? {
        if (isVpn) return null
        return when {
            hasEthernet -> NetworkType.ETHERNET
            hasWifi -> NetworkType.WIFI
            hasCellular -> NetworkType.MOBILE
            else -> null
        }
    }

    /**
     * Resolves an honest [ConnectionState] distinguishing validated internet access
     * from raw interface availability.
     */
    fun resolveConnectionState(
        hasInternetCapability: Boolean,
        isInternetValidated: Boolean
    ): ConnectionState {
        return when {
            hasInternetCapability && isInternetValidated -> ConnectionState.CONNECTED
            hasInternetCapability -> ConnectionState.CONNECTED_NO_INTERNET
            else -> ConnectionState.AVAILABLE
        }
    }

    /**
     * Sanitizes a raw SSID string returned by Android WifiInfo.
     * Returns pair of (cleanSsid, isRestrictedByPrivacy).
     */
    fun sanitizeSsid(rawSsid: String?): Pair<String?, Boolean> {
        if (rawSsid == null) return null to false
        val trimmed = rawSsid.trim().removeSurrounding("\"")
        if (trimmed.isEmpty() || trimmed.equals("0x", ignoreCase = true)) {
            return null to false
        }
        if (trimmed.equals("<unknown ssid>", ignoreCase = true)) {
            return null to true
        }
        return trimmed to false
    }

    /**
     * Maps Android TelephonyManager data network type constants to human-readable technology labels.
     * Returns null for unknown/unsupported values instead of guessing.
     */
    @Suppress("DEPRECATION")
    fun formatCellularTechnology(dataNetworkType: Int): String? {
        return when (dataNetworkType) {
            TelephonyManager.NETWORK_TYPE_NR -> "5G NR"
            TelephonyManager.NETWORK_TYPE_LTE -> "4G / LTE"
            TelephonyManager.NETWORK_TYPE_IWLAN -> "IWLAN"
            TelephonyManager.NETWORK_TYPE_HSPAP -> "3G (HSPA+)"
            TelephonyManager.NETWORK_TYPE_HSPA,
            TelephonyManager.NETWORK_TYPE_HSDPA,
            TelephonyManager.NETWORK_TYPE_HSUPA,
            TelephonyManager.NETWORK_TYPE_UMTS,
            TelephonyManager.NETWORK_TYPE_EVDO_0,
            TelephonyManager.NETWORK_TYPE_EVDO_A,
            TelephonyManager.NETWORK_TYPE_EVDO_B,
            TelephonyManager.NETWORK_TYPE_EHRPD,
            TelephonyManager.NETWORK_TYPE_TD_SCDMA -> "3G"
            TelephonyManager.NETWORK_TYPE_EDGE,
            TelephonyManager.NETWORK_TYPE_GPRS,
            TelephonyManager.NETWORK_TYPE_CDMA,
            TelephonyManager.NETWORK_TYPE_1xRTT,
            TelephonyManager.NETWORK_TYPE_IDEN,
            TelephonyManager.NETWORK_TYPE_GSM -> "2G"
            else -> null
        }
    }

    /**
     * Aggregates raw detected networks into exactly one [NetworkInterfaceStatus] per [NetworkType].
     */
    fun aggregateInterfaceStatuses(
        detectedNetworks: List<DetectedNetwork>,
        globalErrorState: ConnectionState? = null
    ): List<NetworkInterfaceStatus> {
        val grouped = detectedNetworks.groupBy { it.networkType }

        return NetworkType.entries.map { type ->
            val candidates = grouped[type].orEmpty()
            val best = candidates.maxWithOrNull(networkPriorityComparator)

            if (best == null) {
                NetworkInterfaceStatus(
                    type = type,
                    connectionState = globalErrorState ?: ConnectionState.DISCONNECTED,
                    isParticipating = true
                )
            } else {
                NetworkInterfaceStatus(
                    type = type,
                    connectionState = best.connectionState,
                    isParticipating = true,
                    networkId = best.networkId,
                    hasInternetCapability = best.hasInternetCapability,
                    isInternetValidated = best.isInternetValidated,
                    isDefaultNetwork = best.isDefaultNetwork,
                    interfaceName = best.interfaceName,
                    dnsServers = best.dnsServers,
                    ssid = best.ssid,
                    ssidRestricted = best.ssidRestricted,
                    carrierName = best.carrierName,
                    networkTechnology = best.networkTechnology,
                    linkSpeedMbps = best.linkSpeedMbps,
                    downstreamBandwidthKbps = best.downstreamBandwidthKbps,
                    upstreamBandwidthKbps = best.upstreamBandwidthKbps,
                    lastUpdatedEpochMs = best.lastUpdatedEpochMs,
                    // Phase 2 never fabricates live traffic speeds or shares.
                    downloadBps = null,
                    uploadBps = null,
                    sharePercentage = null
                )
            }
        }
    }

    /**
     * Computes overall connectivity summary strictly from organized interface states.
     * Only interfaces with validated internet count as activeNetworkCount.
     */
    fun buildTrafficSummary(
        interfaces: List<NetworkInterfaceStatus>,
        globalErrorState: ConnectionState? = null
    ): TrafficSummary {
        val validatedCount = interfaces.count { it.connectionState == ConnectionState.CONNECTED }
        val noInternetCount = interfaces.count {
            it.connectionState == ConnectionState.CONNECTED_NO_INTERNET
        }
        val availableCount = interfaces.count { it.connectionState == ConnectionState.AVAILABLE }

        val overallState = when {
            validatedCount > 0 -> ConnectionState.CONNECTED
            noInternetCount > 0 -> ConnectionState.CONNECTED_NO_INTERNET
            availableCount > 0 -> ConnectionState.AVAILABLE
            globalErrorState != null -> globalErrorState
            else -> ConnectionState.DISCONNECTED
        }

        return TrafficSummary(
            downloadBps = null,
            uploadBps = null,
            totalDownloadedBytes = null,
            totalUploadedBytes = null,
            sessionDurationSeconds = 0L,
            activeNetworkCount = validatedCount,
            connectedNoInternetCount = noInternetCount,
            totalInterfaceCount = NetworkType.entries.size,
            overallState = overallState
        )
    }

    private fun stateRank(state: ConnectionState): Int = when (state) {
        ConnectionState.CONNECTED -> 4
        ConnectionState.CONNECTED_NO_INTERNET -> 3
        ConnectionState.AVAILABLE -> 2
        ConnectionState.UNKNOWN, ConnectionState.ERROR -> 1
        ConnectionState.PERMISSION_REQUIRED, ConnectionState.UNAVAILABLE, ConnectionState.DISCONNECTED -> 0
    }

    private val networkPriorityComparator = compareBy<DetectedNetwork>(
        { stateRank(it.connectionState) },
        { if (it.isDefaultNetwork) 1 else 0 },
        { it.lastUpdatedEpochMs }
    )
}

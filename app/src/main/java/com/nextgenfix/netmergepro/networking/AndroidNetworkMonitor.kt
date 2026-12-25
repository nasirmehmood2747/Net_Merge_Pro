package com.nextgenfix.netmergepro.networking

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.telephony.TelephonyManager
import com.nextgenfix.netmergepro.model.ConnectionState
import com.nextgenfix.netmergepro.model.DetectedNetwork
import com.nextgenfix.netmergepro.model.MonitoringInterval
import com.nextgenfix.netmergepro.model.NetworkInterfaceStatus
import com.nextgenfix.netmergepro.model.NetworkType
import com.nextgenfix.netmergepro.model.TrafficDataPoint
import com.nextgenfix.netmergepro.model.TrafficSummary
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Real Android network monitor backed by [ConnectivityManager], [ConnectivityManager.NetworkCallback],
 * [NetworkCapabilities], and [LinkProperties].
 *
 * - Detects Wi-Fi, Cellular, and Ethernet (including USB-C OTG adapters exposed by Android).
 * - Tracks the active default network explicitly without assuming cellular is default.
 * - Uses only install-time permissions (ACCESS_NETWORK_STATE, ACCESS_WIFI_STATE).
 * - Never requests READ_PHONE_STATE or location permissions; handles restricted SSID / RAT honestly.
 * - Never fabricates speeds, signal strengths, or carrier info.
 */
class AndroidNetworkMonitor(
    context: Context,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    ioDispatcher: CoroutineDispatcher = Dispatchers.Default
) : NetworkMonitor {

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)

    private val connectivityManager: ConnectivityManager? = try {
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    } catch (_: RuntimeException) {
        null
    }

    private val wifiManager: WifiManager? = try {
        appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    } catch (_: RuntimeException) {
        null
    }

    private val telephonyManager: TelephonyManager? = try {
        appContext.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
    } catch (_: RuntimeException) {
        null
    }

    private val lock = Any()
    private var isMonitoring = false
    private var defaultNetworkId: String? = null
    private var globalErrorState: ConnectionState? = null
    private val networkMap = linkedMapOf<String, DetectedNetwork>()
    private val androidNetworkMap = linkedMapOf<String, Network>()
    private val networkLostListeners = java.util.concurrent.CopyOnWriteArrayList<(String) -> Unit>()
    private val registeredCallbacks = mutableListOf<ConnectivityManager.NetworkCallback>()
    private val keepAliveCallbacks = mutableListOf<ConnectivityManager.NetworkCallback>()
    private var scanJob: kotlinx.coroutines.Job? = null
    private var keepSecondaryAlive = false

    private val _detectedNetworks = MutableStateFlow<List<DetectedNetwork>>(emptyList())
    override val detectedNetworks: StateFlow<List<DetectedNetwork>> = _detectedNetworks.asStateFlow()

    private val _interfaceStatuses = MutableStateFlow(
        NetworkClassifier.aggregateInterfaceStatuses(emptyList())
    )
    override val interfaceStatuses: Flow<List<NetworkInterfaceStatus>> =
        _interfaceStatuses.asStateFlow()

    private val _trafficSummary = MutableStateFlow(
        NetworkClassifier.buildTrafficSummary(_interfaceStatuses.value)
    )
    override val trafficSummary: Flow<TrafficSummary> = _trafficSummary.asStateFlow()

    // Phase 2 does not collect live throughput samples (reserved for Phase 3).
    private val _throughputHistory60s = MutableStateFlow<List<TrafficDataPoint>>(emptyList())
    override val throughputHistory60s: Flow<List<TrafficDataPoint>> =
        _throughputHistory60s.asStateFlow()

    @Volatile
    private var configuredInterval: MonitoringInterval = MonitoringInterval.SEC_1

    @Volatile
    private var batterySaver: Boolean = false

    override fun start() {
        val cm = connectivityManager
        if (cm == null) {
            synchronized(lock) {
                globalErrorState = ConnectionState.UNKNOWN
                networkMap.clear()
                publishSnapshotLocked()
            }
            return
        }

        synchronized(lock) {
            if (isMonitoring) return
            isMonitoring = true
            globalErrorState = null
        }

        try {
            // Register default-network callback so isDefaultNetwork is accurate.
            val defaultCallback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    updateDefaultNetwork(network.toString())
                }

                override fun onLost(network: Network) {
                    val lostId = network.toString()
                    val fallbackDefault = try {
                        cm.activeNetwork?.toString()?.takeIf { it != lostId }
                    } catch (_: RuntimeException) {
                        null
                    }
                    synchronized(lock) {
                        if (defaultNetworkId == lostId) {
                            defaultNetworkId = fallbackDefault
                            recomputeDefaultFlagsLocked()
                            publishSnapshotLocked()
                        }
                    }
                }
            }
            cm.registerDefaultNetworkCallback(defaultCallback)
            synchronized(lock) { registeredCallbacks.add(defaultCallback) }

            // Register separate lightweight callbacks per transport to avoid OEM multi-transport bugs.
            val transports = listOf(
                NetworkCapabilities.TRANSPORT_WIFI,
                NetworkCapabilities.TRANSPORT_CELLULAR,
                NetworkCapabilities.TRANSPORT_ETHERNET
            )

            transports.forEach { transport ->
                val request = NetworkRequest.Builder()
                    .addTransportType(transport)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build()

                val callback = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        inspectAndStoreNetwork(cm, network)
                    }

                    override fun onCapabilitiesChanged(
                        network: Network,
                        networkCapabilities: NetworkCapabilities
                    ) {
                        val linkProps = safeGetLinkProperties(cm, network)
                        storeNetworkSnapshot(network, networkCapabilities, linkProps)
                    }

                    override fun onLinkPropertiesChanged(
                        network: Network,
                        linkProperties: LinkProperties
                    ) {
                        val caps = safeGetCapabilities(cm, network)
                        if (caps != null) {
                            storeNetworkSnapshot(network, caps, linkProperties)
                        }
                    }

                    override fun onLost(network: Network) {
                        removeNetwork(network.toString())
                    }
                }

                cm.registerNetworkCallback(request, callback)
                synchronized(lock) { registeredCallbacks.add(callback) }
            }

            // Perform initial synchronous discovery off the main thread.
            scanJob?.cancel()
            scanJob = scope.launch { performInitialScan(cm) }
        } catch (_: SecurityException) {
            unregisterAllCallbacksLocked(cm)
            synchronized(lock) {
                isMonitoring = false
                globalErrorState = ConnectionState.PERMISSION_REQUIRED
                networkMap.clear()
                androidNetworkMap.clear()
                publishSnapshotLocked()
            }
        } catch (_: RuntimeException) {
            unregisterAllCallbacksLocked(cm)
            synchronized(lock) {
                isMonitoring = false
                globalErrorState = ConnectionState.UNKNOWN
                networkMap.clear()
                androidNetworkMap.clear()
                publishSnapshotLocked()
            }
        }
    }

    override fun stop() {
        val cm = connectivityManager
        synchronized(lock) {
            keepSecondaryAlive = false
            scanJob?.cancel()
            scanJob = null
            if (!isMonitoring && registeredCallbacks.isEmpty() && keepAliveCallbacks.isEmpty()) return
            isMonitoring = false
            if (cm != null) {
                unregisterCallbacks(cm, registeredCallbacks.toList())
                unregisterCallbacks(cm, keepAliveCallbacks.toList())
            }
            registeredCallbacks.clear()
            keepAliveCallbacks.clear()
        }
    }

    override fun setKeepSecondaryNetworksAlive(enabled: Boolean) {
        val cm = connectivityManager ?: return
        synchronized(lock) {
            if (keepSecondaryAlive == enabled) return
            keepSecondaryAlive = enabled
            if (!enabled) {
                unregisterCallbacks(cm, keepAliveCallbacks.toList())
                keepAliveCallbacks.clear()
                return
            }
        }
        val transports = listOf(
            NetworkCapabilities.TRANSPORT_CELLULAR,
            NetworkCapabilities.TRANSPORT_WIFI,
            NetworkCapabilities.TRANSPORT_ETHERNET
        )
        val created = mutableListOf<ConnectivityManager.NetworkCallback>()
        transports.forEach { transport ->
            try {
                val request = NetworkRequest.Builder()
                    .addTransportType(transport)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build()
                val cb = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        inspectAndStoreNetwork(cm, network)
                    }
                    override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                        storeNetworkSnapshot(network, caps, safeGetLinkProperties(cm, network))
                    }
                    override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) {
                        safeGetCapabilities(cm, network)?.let { storeNetworkSnapshot(network, it, lp) }
                    }
                    override fun onLost(network: Network) {
                        removeNetwork(network.toString())
                    }
                }
                cm.requestNetwork(request, cb)
                created.add(cb)
            } catch (_: SecurityException) {
                // CHANGE_NETWORK_STATE denied or restricted by OS policy.
            } catch (_: RuntimeException) {
                // Device/OEM does not support simultaneous request for this transport.
            }
        }
        synchronized(lock) {
            if (!keepSecondaryAlive) {
                unregisterCallbacks(cm, created)
            } else {
                keepAliveCallbacks.addAll(created)
            }
        }
    }

    override fun refresh() {
        val cm = connectivityManager ?: return
        scanJob?.cancel()
        scanJob = scope.launch { performInitialScan(cm) }
    }

    override fun getActiveNetwork(networkId: String): ActiveAndroidNetwork? {
        return synchronized(lock) {
            val detected = networkMap[networkId] ?: return@synchronized null
            val handle = androidNetworkMap[networkId] ?: return@synchronized null
            ActiveAndroidNetwork(detected = detected, network = handle)
        }
    }

    override fun getAllActiveNetworks(): List<ActiveAndroidNetwork> {
        return synchronized(lock) {
            networkMap.values.mapNotNull { detected ->
                val handle = androidNetworkMap[detected.networkId] ?: return@mapNotNull null
                ActiveAndroidNetwork(detected = detected, network = handle)
            }
        }
    }

    override fun addOnNetworkLostListener(listener: (String) -> Unit) {
        networkLostListeners.addIfAbsent(listener)
    }

    override fun removeOnNetworkLostListener(listener: (String) -> Unit) {
        networkLostListeners.remove(listener)
    }

    override fun evictStaleNetwork(networkId: String) {
        com.nextgenfix.netmergepro.vpn.engine.VpnLog.w("Evicting stale Android Network handle: netId=$networkId")
        removeNetwork(networkId)
    }

    override fun setMonitoringInterval(interval: MonitoringInterval) {
        configuredInterval = interval
    }

    override fun setBatterySaverEnabled(enabled: Boolean) {
        batterySaver = enabled
    }

    @Suppress("DEPRECATION")
    private fun performInitialScan(cm: ConnectivityManager) {
        try {
            val activeDefault = cm.activeNetwork?.toString()
            val allNetworks = cm.allNetworks
            val discovered = linkedMapOf<String, DetectedNetwork>()
            val discoveredHandles = linkedMapOf<String, Network>()

            for (network in allNetworks) {
                val caps = safeGetCapabilities(cm, network) ?: continue
                val linkProps = safeGetLinkProperties(cm, network)
                val snapshot = buildDetectedNetwork(
                    network = network,
                    capabilities = caps,
                    linkProperties = linkProps,
                    isDefault = network.toString() == activeDefault
                )
                if (snapshot != null) {
                    discovered[snapshot.networkId] = snapshot
                    discoveredHandles[snapshot.networkId] = network
                }
            }

            val lostIds: List<String>
            synchronized(lock) {
                lostIds = networkMap.keys.filterNot { it in discovered.keys }
                globalErrorState = null
                defaultNetworkId = activeDefault
                networkMap.clear()
                networkMap.putAll(discovered)
                androidNetworkMap.clear()
                androidNetworkMap.putAll(discoveredHandles)
                publishSnapshotLocked()
            }
            lostIds.forEach { notifyNetworkLost(it) }
        } catch (_: SecurityException) {
            val lostIds: List<String>
            synchronized(lock) {
                lostIds = networkMap.keys.toList()
                globalErrorState = ConnectionState.PERMISSION_REQUIRED
                networkMap.clear()
                androidNetworkMap.clear()
                publishSnapshotLocked()
            }
            lostIds.forEach { notifyNetworkLost(it) }
        } catch (_: RuntimeException) {
            synchronized(lock) {
                globalErrorState = ConnectionState.UNKNOWN
                publishSnapshotLocked()
            }
        }
    }

    private fun inspectAndStoreNetwork(cm: ConnectivityManager, network: Network) {
        val caps = safeGetCapabilities(cm, network) ?: return
        val linkProps = safeGetLinkProperties(cm, network)
        storeNetworkSnapshot(network, caps, linkProps)
    }

    private fun storeNetworkSnapshot(
        network: Network,
        capabilities: NetworkCapabilities,
        linkProperties: LinkProperties?
    ) {
        val id = network.toString()
        val lazyActiveDefault = synchronized(lock) {
            if (defaultNetworkId == null) {
                try {
                    connectivityManager?.activeNetwork?.toString()
                } catch (_: RuntimeException) {
                    null
                }
            } else {
                defaultNetworkId
            }
        }
        val isDefault = lazyActiveDefault == id
        val snapshot = buildDetectedNetwork(network, capabilities, linkProperties, isDefault)
        if (snapshot == null) {
            // Network became VPN or lost supported transport: remove any stale entry immediately.
            removeNetwork(id)
            return
        }

        synchronized(lock) {
            if (defaultNetworkId == null && lazyActiveDefault != null) {
                defaultNetworkId = lazyActiveDefault
            }
            globalErrorState = null
            networkMap[id] = snapshot
            androidNetworkMap[id] = network
            publishSnapshotLocked()
        }
    }

    private fun removeNetwork(networkId: String) {
        val wasRemoved = synchronized(lock) {
            val removed = networkMap.remove(networkId)
            androidNetworkMap.remove(networkId)
            if (removed != null) {
                if (defaultNetworkId == networkId) {
                    defaultNetworkId = null
                    recomputeDefaultFlagsLocked()
                }
                publishSnapshotLocked()
                true
            } else {
                false
            }
        }
        if (wasRemoved) {
            notifyNetworkLost(networkId)
        }
    }

    private fun notifyNetworkLost(networkId: String) {
        networkLostListeners.forEach { listener ->
            try {
                listener(networkId)
            } catch (_: RuntimeException) {
                // Isolate callback failures so other listeners still receive cleanup signal.
            }
        }
    }

    private fun updateDefaultNetwork(networkId: String) {
        synchronized(lock) {
            defaultNetworkId = networkId
            recomputeDefaultFlagsLocked()
            publishSnapshotLocked()
        }
    }

    private fun recomputeDefaultFlagsLocked() {
        val currentDefault = defaultNetworkId
        val updated = networkMap.mapValues { (id, network) ->
            network.copy(isDefaultNetwork = id == currentDefault)
        }
        networkMap.clear()
        networkMap.putAll(updated)
    }

    private fun publishSnapshotLocked() {
        val list = networkMap.values.toList()
        _detectedNetworks.value = list
        val aggregated = NetworkClassifier.aggregateInterfaceStatuses(list, globalErrorState)
        _interfaceStatuses.value = aggregated
        _trafficSummary.value = NetworkClassifier.buildTrafficSummary(aggregated, globalErrorState)
    }

    private fun buildDetectedNetwork(
        network: Network,
        capabilities: NetworkCapabilities,
        linkProperties: LinkProperties?,
        isDefault: Boolean
    ): DetectedNetwork? {
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return null
        val networkType = NetworkClassifier.classifyTransport(capabilities) ?: return null
        val hasInternet = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val isValidated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        val connectionState = NetworkClassifier.resolveConnectionState(hasInternet, isValidated)

        val downstreamKbps = capabilities.linkDownstreamBandwidthKbps.takeIf { it > 0 }
        val upstreamKbps = capabilities.linkUpstreamBandwidthKbps.takeIf { it > 0 }
        val interfaceName = linkProperties?.interfaceName?.takeIf { it.isNotBlank() }
        val ipAddresses = linkProperties?.linkAddresses
            ?.mapNotNull { it.address?.hostAddress }
            .orEmpty()
        val dnsServers = linkProperties?.dnsServers
            ?.mapNotNull { it.hostAddress }
            .orEmpty()

        var ssid: String? = null
        var ssidRestricted = false
        var linkSpeedMbps: Int? = null
        var carrierName: String? = null
        var technology: String? = null

        when (networkType) {
            NetworkType.WIFI -> {
                val wifiInfo = extractWifiInfo(capabilities)
                if (wifiInfo != null) {
                    val (cleanSsid, restricted) = NetworkClassifier.sanitizeSsid(wifiInfo.ssid)
                    ssid = cleanSsid
                    ssidRestricted = restricted
                    linkSpeedMbps = wifiInfo.linkSpeed.takeIf { it > 0 }
                }
            }
            NetworkType.MOBILE -> {
                carrierName = safeGetCarrierName()
                technology = safeGetCellularTechnology()
            }
            NetworkType.ETHERNET -> {
                // Ethernet metadata comes directly from LinkProperties and NetworkCapabilities.
            }
        }

        val isNotVpnCapability = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        return DetectedNetwork(
            networkId = network.toString(),
            networkType = networkType,
            connectionState = connectionState,
            hasInternetCapability = hasInternet,
            isInternetValidated = isValidated,
            isDefaultNetwork = isDefault,
            isVpn = false,
            isAvailable = true,
            isNotVpnCapability = isNotVpnCapability,
            interfaceName = interfaceName,
            ipAddresses = ipAddresses,
            dnsServers = dnsServers,
            ssid = ssid,
            ssidRestricted = ssidRestricted,
            carrierName = carrierName,
            networkTechnology = technology,
            linkSpeedMbps = linkSpeedMbps,
            downstreamBandwidthKbps = downstreamKbps,
            upstreamBandwidthKbps = upstreamKbps,
            lastUpdatedEpochMs = clockMs()
        )
    }

    @Suppress("DEPRECATION")
    private fun extractWifiInfo(capabilities: NetworkCapabilities): WifiInfo? {
        return try {
            val fromCaps = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                capabilities.transportInfo as? WifiInfo
            } else {
                null
            }
            fromCaps ?: wifiManager?.connectionInfo
        } catch (_: SecurityException) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }

    private fun safeGetCarrierName(): String? {
        return try {
            telephonyManager?.networkOperatorName?.trim()?.takeIf { it.isNotEmpty() }
        } catch (_: SecurityException) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }

    @SuppressLint("MissingPermission")
    private fun safeGetCellularTechnology(): String? {
        return try {
            val tm = telephonyManager ?: return null
            // dataNetworkType may throw SecurityException on API 29+ without READ_PHONE_STATE;
            // we intentionally do NOT request READ_PHONE_STATE and return null honestly if denied.
            NetworkClassifier.formatCellularTechnology(tm.dataNetworkType)
        } catch (_: SecurityException) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }

    private fun safeGetCapabilities(
        cm: ConnectivityManager,
        network: Network
    ): NetworkCapabilities? {
        return try {
            cm.getNetworkCapabilities(network)
        } catch (_: SecurityException) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }

    private fun safeGetLinkProperties(
        cm: ConnectivityManager,
        network: Network
    ): LinkProperties? {
        return try {
            cm.getLinkProperties(network)
        } catch (_: SecurityException) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }

    private fun unregisterAllCallbacksLocked(cm: ConnectivityManager) {
        val copy = synchronized(lock) {
            val list = registeredCallbacks.toList()
            registeredCallbacks.clear()
            list
        }
        unregisterCallbacks(cm, copy)
    }

    private fun unregisterCallbacks(
        cm: ConnectivityManager,
        callbacks: List<ConnectivityManager.NetworkCallback>
    ) {
        callbacks.forEach { callback ->
            try {
                cm.unregisterNetworkCallback(callback)
            } catch (_: IllegalArgumentException) {
                // Already unregistered.
            } catch (_: RuntimeException) {
                // System server unavailable during teardown.
            }
        }
    }
}

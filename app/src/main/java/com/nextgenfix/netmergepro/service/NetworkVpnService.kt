package com.nextgenfix.netmergepro.service

import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.ServiceCompat
import com.nextgenfix.netmergepro.BuildConfig
import com.nextgenfix.netmergepro.NetMergeProApplication
import com.nextgenfix.netmergepro.analytics.UsageAnalyticsTracker
import com.nextgenfix.netmergepro.model.GoEngineStatus
import com.nextgenfix.netmergepro.model.NetMergePreferences
import com.nextgenfix.netmergepro.model.UpstreamNetworkSummary
import com.nextgenfix.netmergepro.model.VpnStatus
import com.nextgenfix.netmergepro.networking.ConnectionManager
import com.nextgenfix.netmergepro.networking.ManagedUpstreamCandidate
import com.nextgenfix.netmergepro.networking.NetworkManager
import com.nextgenfix.netmergepro.vpn.engine.AndroidConnectionUidResolver
import com.nextgenfix.netmergepro.vpn.engine.ConnectionHistoryTracker
import com.nextgenfix.netmergepro.vpn.engine.Ipv4Address
import com.nextgenfix.netmergepro.vpn.engine.SocketProtector
import com.nextgenfix.netmergepro.vpn.engine.StreamPacketSink
import com.nextgenfix.netmergepro.vpn.engine.UpstreamBinding
import com.nextgenfix.netmergepro.vpn.engine.UpstreamNetworkProvider
import com.nextgenfix.netmergepro.vpn.engine.VpnForwardingEngine
import com.nextgenfix.netmergepro.vpn.engine.VpnForwardingEngineContract
import com.nextgenfix.netmergepro.vpn.engine.VpnLog
import com.nextgenfix.netmergepro.vpn.engine.VpnMetricsTracker
import com.nextgenfix.netmergepro.vpn.engine.go.GoEngineAdapter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.DatagramSocket
import java.net.Socket

/**
 * Android VpnService running the Phase 4 IPv4 packet-processing and forwarding engine.
 *
 * Key real-device fixes:
 * - Calls `setUnderlyingNetworks(arrayOf(active.network))` so Android marks the VPN backed by
 *   the selected physical transport instead of treating it as an unvalidated tunnel.
 * - Falls back transparently to public IPv4 DNS (`8.8.8.8`, `1.1.1.1`) ONLY when the selected
 *   upstream `LinkProperties.dnsServers` contains zero IPv4 addresses (common on IPv6/NAT64 carriers).
 * - Keeps `NetworkManager` monitoring alive while VPN runs even when `MainActivity` is backgrounded.
 * - Logs every lifecycle event, FD number, upstream interface, DNS list, and `protect()`/`bindSocket()`
 *   failure under Logcat tag `NetMergeVPN`.
 */
class NetworkVpnService : VpnService() {

    private val serviceLock = Any()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var metricsCollectorJob: Job? = null
    private var prefsCollectorJob: Job? = null
    private var preferredUpstreamJob: Job? = null
    private var historyPersistJob: Job? = null
    private var analyticsPersistJob: Job? = null

    private var tunInterface: ParcelFileDescriptor? = null
    private var forwardingEngine: VpnForwardingEngineContract? = null
    private var activeGoAdapter: GoEngineAdapter? = null
    private var activeConnectionManager: ConnectionManager? = null
    private var activeHistoryTracker: ConnectionHistoryTracker? = null
    private var activeAnalyticsTracker: UsageAnalyticsTracker? = null
    @Volatile
    private var pendingEndReason: String = "User Stopped"
    @Volatile
    private var pendingIsInterruption: Boolean = false
    private val historyListener: (List<com.nextgenfix.netmergepro.model.ConnectionHistoryEntry>) -> Unit = { entries ->
        scheduleHistoryPersist(entries)
    }
    private var isStopping = false
    private var isForegroundPromoted = false
    private var networkLostListenerRegistered = false
    @Volatile
    private var isTunActive = false
    @Volatile
    private var lastLoggedUpstreamId: String? = null
    @Volatile
    private var lastUnderlyingOrder: List<String> = emptyList()
    @Volatile
    private var latestPreferences: NetMergePreferences = NetMergePreferences()
    private val protectLogLimiter = VpnLog.RateLimiter(initialBurst = 10L, everyN = 50L, maxKeys = 16)

    private val networkLostListener: (String) -> Unit = { lostNetworkId ->
        VpnLog.w("Service received onLost for upstream networkId=$lostNetworkId")
        val lostType = try {
            networkManager().getActiveNetwork(lostNetworkId)?.detected?.networkType
        } catch (_: RuntimeException) {
            null
        }
        val (engine, analytics) = synchronized(serviceLock) { forwardingEngine to activeAnalyticsTracker }
        if (lostType != null) {
            analytics?.recordNetworkLoss(lostType)
        }
        engine?.onUpstreamNetworkLost(lostNetworkId)
        refreshUnderlyingNetwork()
    }

    private val unhealthyNetworkListener: (String, String, Boolean) -> Unit = { netId, reason, closeSessions ->
        VpnLog.w("Upstream marked UNHEALTHY: netId=$netId reason=$reason closeSessions=$closeSessions")
        val (engine, analytics) = synchronized(serviceLock) { forwardingEngine to activeAnalyticsTracker }
        val netType = try {
            networkManager().getActiveNetwork(netId)?.detected?.networkType
        } catch (_: RuntimeException) {
            null
        }
        if (netType != null) {
            analytics?.recordNetworkLoss(netType)
        }
        if (closeSessions) {
            engine?.onUpstreamNetworkLost(netId)
        }
        refreshUnderlyingNetwork()
    }

    /**
     * Overridable hooks for unit/Robolectric tests without altering production behavior.
     */
    internal var tunEstablisher: ((UpstreamNetworkSummary) -> ParcelFileDescriptor?)? = null
    internal var permissionGrantedCheck: (() -> Boolean)? = null
    internal var foregroundPromoter: ((VpnStatus, String?) -> Unit)? = null
    internal var upstreamProviderOverride: UpstreamNetworkProvider? = null
    internal var engineFactory: ((ParcelFileDescriptor, SocketProtector, UpstreamNetworkProvider) -> VpnForwardingEngineContract)? = null
    internal var goEngineEnabledProvider: () -> Boolean = { BuildConfig.GO_ENGINE_ENABLED }
    internal var goEngineAdapterFactory: ((ParcelFileDescriptor, SocketProtector, UpstreamNetworkProvider) -> GoEngineAdapter)? = null
    internal var goNativeLibraryPresentCheck: (() -> Boolean)? = null

    private fun vpnManager(): VpnManager {
        return (application as NetMergeProApplication).container.vpnManager
    }

    private fun networkManager(): NetworkManager {
        return (application as NetMergeProApplication).container.networkManager
    }

    private fun createSocketProtector(): SocketProtector = object : SocketProtector {
        override fun protect(socket: Socket): Boolean {
            return try {
                val ok = this@NetworkVpnService.protect(socket)
                if (!ok) {
                    val n = protectLogLimiter.recordAndShouldLog("tcp_false")
                    if (n > 0L) {
                        VpnLog.e(
                            "VpnService.protect(Socket) returned false (#$n) | tunActive=$isTunActive " +
                                "cls=${socket.javaClass.simpleName} ch=${socket.channel != null} " +
                                "closed=${socket.isClosed} bound=${socket.isBound} conn=${socket.isConnected} " +
                                "upstream=$lastLoggedUpstreamId"
                        )
                    }
                }
                ok
            } catch (ex: RuntimeException) {
                val n = protectLogLimiter.recordAndShouldLog("tcp_ex")
                if (n > 0L) {
                    VpnLog.e("VpnService.protect(Socket) threw (#$n) | tunActive=$isTunActive", ex)
                }
                false
            }
        }

        override fun protect(socket: DatagramSocket): Boolean {
            return try {
                val ok = this@NetworkVpnService.protect(socket)
                if (!ok) {
                    val n = protectLogLimiter.recordAndShouldLog("udp_false")
                    if (n > 0L) {
                        VpnLog.e(
                            "VpnService.protect(DatagramSocket) returned false (#$n) | tunActive=$isTunActive " +
                                "cls=${socket.javaClass.simpleName} ch=${socket.channel != null} " +
                                "closed=${socket.isClosed} bound=${socket.isBound} conn=${socket.isConnected} " +
                                "upstream=$lastLoggedUpstreamId"
                        )
                    }
                }
                ok
            } catch (ex: RuntimeException) {
                val n = protectLogLimiter.recordAndShouldLog("udp_ex")
                if (n > 0L) {
                    VpnLog.e("VpnService.protect(DatagramSocket) threw (#$n) | tunActive=$isTunActive", ex)
                }
                false
            }
        }
    }

    private fun buildFallbackDnsList(prefs: NetMergePreferences): List<String> = buildList {
        val custom = prefs.customDnsPrimary.trim()
        if (custom.isNotEmpty() && Ipv4Address.parse(custom) != null) {
            add(custom)
        }
        FALLBACK_IPV4_DNS.forEach { if (it !in this) add(it) }
    }

    private fun createUpstreamProvider(): UpstreamNetworkProvider {
        upstreamProviderOverride?.let { return it }
        val manager = networkManager()
        val cm = try {
            getSystemService(ConnectivityManager::class.java)
        } catch (_: RuntimeException) {
            null
        }
        val connectionManager = ConnectionManager(
            candidateSource = {
                manager.getAllActiveNetworks().mapNotNull { active ->
                    val caps = try {
                        cm?.getNetworkCapabilities(active.network)
                    } catch (_: RuntimeException) {
                        null
                    }
                    if (cm != null && caps == null) {
                        VpnLog.w("Skipping stale network ${active.detected.networkId} (${active.detected.networkType}): capabilities null")
                        manager.evictStaleNetwork(active.detected.networkId)
                        return@mapNotNull null
                    }
                    if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                        VpnLog.e("Excluded VPN network ${active.detected.networkId} from multi-network pool")
                        return@mapNotNull null
                    }
                    val network = active.network
                    val netId = active.detected.networkId
                    val netType = active.detected.networkType
                    val iface = active.detected.interfaceName ?: netId
                    ManagedUpstreamCandidate(
                        detected = active.detected,
                        tcpBinder = { socket ->
                            bindWithLiveCheck(cm, manager, network, netId, netType, iface, "TCP") {
                                network.bindSocket(socket)
                            }
                        },
                        udpBinder = { socket ->
                            bindWithLiveCheck(cm, manager, network, netId, netType, iface, "UDP") {
                                network.bindSocket(socket)
                            }
                        }
                    )
                }
            },
            preferencesProvider = { latestPreferences },
            fallbackIpv4Dns = buildFallbackDnsList(latestPreferences),
            vpnCapabilityGuard = { networkId ->
                val active = manager.getActiveNetwork(networkId)
                val caps = active?.let {
                    try {
                        cm?.getNetworkCapabilities(it.network)
                    } catch (_: RuntimeException) {
                        null
                    }
                }
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            },
            preferredUpstreamTypeProvider = { manager.preferredUpstreamType.value },
            fallbackDnsProvider = { buildFallbackDnsList(latestPreferences) },
            isNetworkStillUsable = { networkId ->
                val active = manager.getActiveNetwork(networkId)
                if (active == null) {
                    false
                } else if (cm == null) {
                    true
                } else {
                    val caps = try {
                        cm.getNetworkCapabilities(active.network)
                    } catch (_: RuntimeException) {
                        null
                    }
                    caps != null &&
                        !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                }
            }
        )
        connectionManager.updateSensitivity(latestPreferences.failoverSensitivity)
        connectionManager.healthMonitor.addUnhealthyListener(unhealthyNetworkListener)
        synchronized(serviceLock) {
            activeConnectionManager?.healthMonitor?.removeUnhealthyListener(unhealthyNetworkListener)
            activeConnectionManager = connectionManager
        }
        return connectionManager
    }

    private fun bindWithLiveCheck(
        cm: ConnectivityManager?,
        manager: NetworkManager,
        network: Network,
        netId: String,
        netType: com.nextgenfix.netmergepro.model.NetworkType,
        iface: String,
        proto: String,
        bindAction: () -> Unit
    ) {
        if (cm != null) {
            val caps = try {
                cm.getNetworkCapabilities(network)
            } catch (_: RuntimeException) {
                null
            }
            if (caps == null) {
                VpnLog.w("BIND_$proto aborted: stale network handle netId=$netId type=$netType iface=$iface (capabilities null)")
                manager.evictStaleNetwork(netId)
                synchronized(serviceLock) { activeConnectionManager }?.markNetworkUnavailable(netId, "ENONET: capabilities null")
                throw IOException("ENONET: network $netId no longer available")
            }
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                VpnLog.e("BIND_$proto aborted: refused VPN network netId=$netId iface=$iface")
                manager.evictStaleNetwork(netId)
                throw IOException("ENONET: refused VPN network $netId")
            }
        }
        try {
            bindAction()
        } catch (ex: Exception) {
            val msg = "${ex.javaClass.simpleName}: ${ex.message ?: ""}"
            if (com.nextgenfix.netmergepro.networking.NetworkHealthMonitor.isStaleBindError(msg)) {
                VpnLog.w("BIND_$proto stale handle netId=$netId type=$netType iface=$iface err=$msg; evicting immediately")
                manager.evictStaleNetwork(netId)
                synchronized(serviceLock) { activeConnectionManager }?.markNetworkUnavailable(netId, msg)
            }
            throw ex
        }
    }

    private fun describeSelectedNetwork(
        cm: ConnectivityManager?,
        network: Network,
        summary: UpstreamNetworkSummary
    ): String {
        val caps = try {
            cm?.getNetworkCapabilities(network)
        } catch (_: RuntimeException) {
            null
        }
        val linkProps = try {
            cm?.getLinkProperties(network)
        } catch (_: RuntimeException) {
            null
        }
        val transports = buildList {
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) add("WIFI")
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true) add("CELLULAR")
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true) add("ETHERNET")
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) add("VPN")
        }.joinToString("+").ifEmpty { summary.networkType.name }
        val isVpn = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        val hasInternet = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ?: true
        val isValidated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ?: summary.isValidated
        val isNotVpn = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) ?: !isVpn
        val iface = linkProps?.interfaceName ?: summary.interfaceName ?: "unknown"
        return "Upstream selected | netId=${summary.networkId} transports=$transports isVpn=$isVpn " +
            "caps=[INTERNET=$hasInternet,VALIDATED=$isValidated,NOT_VPN=$isNotVpn] " +
            "iface=$iface dns=${summary.ipv4DnsServers} fallbackDns=${summary.usingFallbackDns}"
    }

    private fun refreshUnderlyingNetwork() {
        if (upstreamProviderOverride != null) return
        try {
            val cm = try {
                getSystemService(ConnectivityManager::class.java)
            } catch (_: RuntimeException) {
                null
            }
            val prefs = latestPreferences
            val connMgr = synchronized(serviceLock) { activeConnectionManager }
            val health = connMgr?.healthMonitor
            val orderedIds = try {
                connMgr?.orderedEligibleNetworkIds().orEmpty()
            } catch (_: RuntimeException) {
                emptyList()
            }
            val rankMap = orderedIds.withIndex().associate { (idx, id) -> id to idx }
            val usable = networkManager().getAllActiveNetworks()
                .filter { active ->
                    if (active.detected.isVpn || !active.detected.hasInternetCapability || !active.detected.isInternetValidated) {
                        return@filter false
                    }
                    if (!prefs.isNetworkEnabled(active.detected.networkType)) {
                        return@filter false
                    }
                    if (health != null && !health.isHealthy(active.detected.networkId)) {
                        return@filter false
                    }
                    val caps = try {
                        cm?.getNetworkCapabilities(active.network)
                    } catch (_: RuntimeException) {
                        null
                    }
                    if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) {
                        VpnLog.e("Refusing setUnderlyingNetworks() with VPN network ${active.detected.networkId}")
                        return@filter false
                    }
                    true
                }
                .sortedBy { rankMap[it.detected.networkId] ?: Int.MAX_VALUE }
            val newOrder = usable.map { it.detected.networkId }
            if (newOrder != lastUnderlyingOrder) {
                val array = usable.map { it.network }.toTypedArray()
                setUnderlyingNetworks(if (array.isNotEmpty()) array else null)
                lastUnderlyingOrder = newOrder
                lastLoggedUpstreamId = newOrder.firstOrNull()
                val desc = usable.joinToString(", ") {
                    "${it.detected.networkType}(${it.detected.networkId}/${it.detected.interfaceName ?: "?"})"
                }.ifEmpty { "none" }
                VpnLog.i("setUnderlyingNetworks -> [$desc] isVpn=false")
            }
        } catch (ex: RuntimeException) {
            VpnLog.w("setUnderlyingNetworks failed", ex)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            VpnLog.w("onStartCommand received null intent; cleaning up")
            stopAndCleanup(notifyStopped = true)
            return START_NOT_STICKY
        }

        return when (intent.action) {
            ACTION_START -> {
                handleStartAction()
                START_NOT_STICKY
            }
            ACTION_STOP -> {
                handleStopAction()
                START_NOT_STICKY
            }
            else -> START_NOT_STICKY
        }
    }

    private fun handleStartAction() {
        val manager = vpnManager()
        VpnLog.i("ACTION_START received")

        // Ensure network callbacks stay active even when MainActivity is backgrounded.
        try {
            networkManager().startMonitoring()
            networkManager().setKeepSecondaryNetworksAlive(true)
        } catch (ex: RuntimeException) {
            VpnLog.w("Unable to ensure network monitoring", ex)
        }
        startPreferencesObserver()

        // 1. Verify Android VPN consent before touching foreground/TUN resources.
        val isGranted = permissionGrantedCheck?.invoke() ?: try {
            prepare(this) == null
        } catch (ex: RuntimeException) {
            VpnLog.e("VpnService.prepare() failed", ex)
            false
        }

        if (!isGranted) {
            VpnLog.e("VPN consent not granted; aborting start")
            manager.onServiceError("VPN permission is required before starting.")
            stopSelf()
            return
        }

        // 2. Prevent duplicate TUN/engine instances.
        synchronized(serviceLock) {
            if (tunInterface != null && forwardingEngine != null && !isStopping) {
                VpnLog.i("VPN already running; ignoring duplicate ACTION_START")
                manager.onServiceConnected(SESSION_NAME, TUN_INTERFACE_CIDR)
                return
            }
            isStopping = false
        }

        manager.onServiceStarting()

        // 3. Promote to foreground immediately to satisfy Android 8+/14+ FGS rules.
        try {
            promoteToForeground(VpnStatus.STARTING, null)
            VpnLog.i("Foreground service promoted")
        } catch (ex: Exception) {
            VpnLog.e("Failed to promote foreground service", ex)
            stopAndCleanup(notifyStopped = false)
            manager.onServiceError(ex.message ?: "Unable to start foreground notification.")
            return
        }

        // 4. Resolve a single real upstream network BEFORE creating any TUN route.
        val upstreamProvider = createUpstreamProvider()
        val initialUpstream = upstreamProvider.currentUpstream()
        if (initialUpstream == null) {
            VpnLog.e("No active upstream internet network available; refusing to install VPN routes")
            manager.onServiceError("No active upstream internet network available for VPN forwarding.")
            stopAndCleanup(notifyStopped = false)
            return
        }

        val summary = initialUpstream.summary
        VpnLog.i(
            "Selected upstream | type=${summary.networkType} iface=${summary.interfaceName ?: summary.networkId} " +
                "validated=${summary.isValidated} default=${summary.isDefaultNetwork} " +
                "dns=${summary.ipv4DnsServers} fallbackDns=${summary.usingFallbackDns}"
        )
        if (summary.usingFallbackDns) {
            VpnLog.w("LinkProperties had no IPv4 DNS servers; using fallback IPv4 DNS $FALLBACK_IPV4_DNS")
        }

        // 5. Establish TUN interface (IPv4 route only; real IPv4 DNS or logged fallback).
        val established = try {
            val override = tunEstablisher
            if (override != null) {
                override(summary)
            } else {
                buildAndEstablishTun(summary)
            }
        } catch (ex: SecurityException) {
            VpnLog.e("SecurityException establishing TUN", ex)
            manager.onServiceError(ex.message ?: "Security exception while establishing VPN TUN.")
            stopAndCleanup(notifyStopped = false)
            return
        } catch (ex: IllegalArgumentException) {
            VpnLog.e("IllegalArgumentException establishing TUN", ex)
            manager.onServiceError(ex.message ?: "Invalid VPN interface configuration.")
            stopAndCleanup(notifyStopped = false)
            return
        } catch (ex: IllegalStateException) {
            VpnLog.e("IllegalStateException establishing TUN", ex)
            manager.onServiceError(ex.message ?: "VPN interface could not be established right now.")
            stopAndCleanup(notifyStopped = false)
            return
        }

        if (established == null) {
            VpnLog.e("VpnService.Builder.establish() returned null")
            manager.onServiceError("Android returned null when establishing the TUN interface.")
            stopAndCleanup(notifyStopped = false)
            return
        }

        isTunActive = true
        protectLogLimiter.clear()
        VpnLog.i(
            "TUN established | fd=${established.fd} addr=$TUN_INTERFACE_CIDR mtu=$TUN_MTU route=$IPV4_DEFAULT_ROUTE/0"
        )
        refreshUnderlyingNetwork()

        // 6. Initialize & start the forwarding engine; roll back TUN immediately on any failure.
        val protector = createSocketProtector()
        if (!probeGoEngineFoundationIfEnabled(established, protector, upstreamProvider, manager)) {
            // Stop/destroy occurred while the Go foundation probe was running.
            safeClose(established)
            return
        }
        val engine = try {
            val factory = engineFactory
            if (factory != null) {
                factory(established, protector, upstreamProvider)
            } else {
                val tracker = VpnMetricsTracker()
                val input = FileInputStream(established.fileDescriptor)
                val output = FileOutputStream(established.fileDescriptor)
                val sink = StreamPacketSink(output, tracker)
                val cm = getSystemService(ConnectivityManager::class.java)
                val uidResolver = if (cm != null) {
                    AndroidConnectionUidResolver(
                        connectivityManager = cm,
                        packageManager = packageManager,
                        appSource = (application as NetMergeProApplication).container.installedAppSource
                    )
                } else {
                    null
                }
                val historyTracker = ConnectionHistoryTracker()
                seedAndAttachHistoryTracker(historyTracker)
                VpnForwardingEngine(
                    tunInput = input,
                    packetSink = sink,
                    socketProtector = protector,
                    upstreamProvider = upstreamProvider,
                    metricsTracker = tracker,
                    mtu = TUN_MTU,
                    onFatalReadError = { errorMsg ->
                        if (!isStopping) {
                            VpnLog.e("Fatal TUN read error: $errorMsg")
                            pendingEndReason = "TUN Error"
                            pendingIsInterruption = true
                            manager.onServiceError(errorMsg)
                            stopAndCleanup(notifyStopped = false)
                        }
                    },
                    uidResolver = uidResolver,
                    historyTracker = historyTracker,
                    onActiveConnectionsUpdated = { active ->
                        manager.updateActiveConnections(active)
                    }
                )
            }
        } catch (ex: Exception) {
            VpnLog.e("Failed to initialize VPN forwarding engine; rolling back TUN", ex)
            safeClose(established)
            manager.onServiceError(ex.message ?: "Failed to initialize VPN forwarding engine.")
            stopAndCleanup(notifyStopped = false)
            return
        }

        val startResult = try {
            engine.start()
        } catch (ex: Exception) {
            Result.failure(ex)
        }

        if (startResult.isFailure) {
            val cause = startResult.exceptionOrNull()
            VpnLog.e("Forwarding engine start failed; rolling back TUN routes", cause)
            safeStopEngine(engine)
            safeClose(established)
            val errMsg = cause?.message
                ?: "VPN forwarding engine failed to start. Routes rolled back."
            manager.onServiceError(errMsg)
            stopAndCleanup(notifyStopped = false)
            return
        }

        synchronized(serviceLock) {
            if (isStopping) {
                VpnLog.w("Stop requested during startup; tearing down")
                safeStopEngine(engine)
                safeClose(established)
                return
            }
            tunInterface = established
            forwardingEngine = engine
        }

        // 7. Register upstream loss cleanup, active session closer, and begin publishing real metrics & analytics.
        pendingEndReason = "User Stopped"
        pendingIsInterruption = false
        val analyticsTracker = UsageAnalyticsTracker()
        analyticsTracker.startSession()
        synchronized(serviceLock) {
            activeAnalyticsTracker = analyticsTracker
        }
        seedAnalyticsTracker(analyticsTracker, manager)
        registerNetworkLostListener()
        manager.setSessionCloser { sessionId ->
            val current = synchronized(serviceLock) { forwardingEngine }
            current?.closeSessionById(sessionId) ?: false
        }
        startMetricsForwarding(engine, manager, analyticsTracker)

        VpnLog.i("VPN service connected (TUN + engine running; check packetsWrittenToTun for live verification)")
        manager.onServiceConnected(SESSION_NAME, TUN_INTERFACE_CIDR)
        VpnNotificationHelper.updateNotification(this, VpnStatus.CONNECTED)
    }

    private fun buildAndEstablishTun(upstream: UpstreamNetworkSummary): ParcelFileDescriptor? {
        val builder = Builder()
            .setSession(SESSION_NAME)
            .addAddress(TUN_IPV4_ADDRESS, TUN_IPV4_PREFIX)
            .setMtu(TUN_MTU)
            .setBlocking(true)
            // IPv4 default route ONLY — IPv6 (::/0) is intentionally omitted until IPv6 forwarding exists.
            .addRoute(IPV4_DEFAULT_ROUTE, 0)

        upstream.ipv4DnsServers.forEach { dns ->
            try {
                builder.addDnsServer(dns)
                VpnLog.i("Configured TUN DNS server: $dns")
            } catch (ex: IllegalArgumentException) {
                VpnLog.w("Skipped invalid DNS server '$dns'", ex)
            }
        }

        val installedPackages = try {
            (application as NetMergeProApplication).container.installedAppSource
                .loadInstalledApps()
                .map { it.packageName }
                .toSet()
        } catch (_: RuntimeException) {
            setOf(packageName)
        }

        val appRoutingResult = AppRoutingVpnConfigurator.apply(
            config = latestPreferences.appRoutingConfig,
            installedPackages = installedPackages,
            selfPackageName = packageName,
            addAllowedApplication = { pkg -> builder.addAllowedApplication(pkg) },
            addDisallowedApplication = { pkg -> builder.addDisallowedApplication(pkg) }
        )
        val report = appRoutingResult.getOrElse { ex ->
            throw IllegalStateException(ex.message ?: "Invalid per-app VPN routing configuration.", ex)
        }
        VpnLog.i(
            "Per-app VPN routing applied | mode=${report.mode} count=${report.appliedPackages.size} " +
                "skippedUninstalled=${report.skippedUninstalledPackages.size} skippedNotFound=${report.skippedNotFoundPackages.size}"
        )

        return builder.establish()
    }

    private fun registerNetworkLostListener() {
        if (networkLostListenerRegistered) return
        try {
            networkManager().addOnNetworkLostListener(networkLostListener)
            networkLostListenerRegistered = true
        } catch (ex: RuntimeException) {
            VpnLog.w("Failed to register network loss listener", ex)
        }
    }

    private fun unregisterNetworkLostListener() {
        if (!networkLostListenerRegistered) return
        try {
            networkManager().removeOnNetworkLostListener(networkLostListener)
        } catch (_: RuntimeException) {
            // Safe guard during test teardown.
        } finally {
            networkLostListenerRegistered = false
        }
    }

    private fun startPreferencesObserver() {
        if (prefsCollectorJob == null) {
            val prefsRepo = try {
                (application as NetMergeProApplication).container.preferencesRepository
            } catch (_: RuntimeException) {
                null
            }
            if (prefsRepo != null) {
                prefsCollectorJob = serviceScope.launch {
                    prefsRepo.preferences.collect { prefs ->
                        latestPreferences = prefs
                        VpnLog.logLevel = prefs.logLevel
                        val (connMgr, analytics) = synchronized(serviceLock) {
                            activeConnectionManager to activeAnalyticsTracker
                        }
                        connMgr?.updateSensitivity(prefs.failoverSensitivity)
                        analytics?.setRetentionDays(prefs.statsRetentionDays.days)
                        if (isTunActive) {
                            refreshUnderlyingNetwork()
                        }
                    }
                }
            }
        }
        if (preferredUpstreamJob == null) {
            val netMgr = try {
                networkManager()
            } catch (_: RuntimeException) {
                null
            }
            if (netMgr != null) {
                preferredUpstreamJob = serviceScope.launch {
                    netMgr.preferredUpstreamType.collect {
                        if (isTunActive) {
                            val (connMgr, engine) = synchronized(serviceLock) {
                                activeConnectionManager to forwardingEngine
                            }
                            val updated = connMgr?.currentUpstream()?.summary
                            if (updated != null) {
                                engine?.onUpstreamChanged(updated)
                            }
                            refreshUnderlyingNetwork()
                        }
                    }
                }
            }
        }
    }

    private fun startMetricsForwarding(
        engine: VpnForwardingEngineContract,
        manager: VpnManager,
        analyticsTracker: UsageAnalyticsTracker
    ) {
        metricsCollectorJob?.cancel()
        var lastNotifUpdateMs = 0L
        metricsCollectorJob = serviceScope.launch {
            engine.metrics.collect { snapshot ->
                manager.updateEngineMetrics(snapshot)
                val connMgr = synchronized(serviceLock) { activeConnectionManager }
                val currentStableOrder = try {
                    connMgr?.orderedEligibleNetworkIds()
                } catch (_: RuntimeException) {
                    null
                }
                if (isTunActive && currentStableOrder != null && currentStableOrder != lastUnderlyingOrder) {
                    refreshUnderlyingNetwork()
                }
                val nowMs = System.currentTimeMillis()
                val prefs = latestPreferences
                if (isTunActive && (nowMs - lastNotifUpdateMs) >= NOTIFICATION_UPDATE_INTERVAL_MS) {
                    lastNotifUpdateMs = nowMs
                    val upstreamLabel = snapshot.selectedUpstream?.let {
                        "${it.networkType.name} (${it.interfaceName ?: it.networkId})"
                    }
                    VpnNotificationHelper.updateNotification(
                        context = this@NetworkVpnService,
                        status = VpnStatus.CONNECTED,
                        upstreamLabel = upstreamLabel,
                        rxBytes = snapshot.bytesReceived,
                        txBytes = snapshot.bytesTransmitted,
                        showTraffic = prefs.showTrafficInNotification,
                        notificationsEnabled = prefs.notificationsEnabled
                    )
                }
                val availableTypes = try {
                    networkManager().getAllActiveNetworks()
                        .filter { !it.detected.isVpn && it.detected.hasInternetCapability && it.detected.isInternetValidated }
                        .map { it.detected.networkType }
                        .toSet()
                } catch (_: RuntimeException) {
                    null
                }
                val triggers = analyticsTracker.onMetricsSnapshot(
                    metrics = snapshot,
                    alertConfig = latestPreferences.usageAlertConfig,
                    availableNetworkTypes = availableTypes
                )
                manager.updateVpnThroughputHistory(analyticsTracker.vpnThroughputHistory60s.value)
                manager.updateLiveAnalyticsSnapshot(analyticsTracker.currentSnapshot())
                scheduleAnalyticsPersist(analyticsTracker)

                var shouldAutoStop = false
                triggers.forEach { trigger ->
                    if (trigger.shouldNotify) {
                        val ev = trigger.event
                        val title = "${ev.scopeLabel} Data Alert (${ev.thresholdPercent}%)"
                        val body = "VPN-forwarded usage reached ${ev.thresholdPercent}% of your configured ${ev.scopeLabel.lowercase()} limit."
                        VpnNotificationHelper.notifyUsageAlert(
                            context = this@NetworkVpnService,
                            notificationKey = "${ev.scopeLabel}:${ev.thresholdPercent}",
                            title = title,
                            message = body
                        )
                    }
                    if (trigger.shouldAutoDisconnect) {
                        shouldAutoStop = true
                    }
                }
                if (shouldAutoStop) {
                    VpnLog.w("Configured data limit reached with auto-disconnect enabled; stopping VPN")
                    pendingEndReason = "Data Limit Reached"
                    pendingIsInterruption = false
                    handleStopAction()
                }
            }
        }
    }

    private fun seedAnalyticsTracker(tracker: UsageAnalyticsTracker, manager: VpnManager) {
        val prefsRepo = try {
            (application as NetMergeProApplication).container.preferencesRepository
        } catch (_: RuntimeException) {
            return
        }
        serviceScope.launch(Dispatchers.IO) {
            try {
                val existing = prefsRepo.analyticsSnapshot.first()
                tracker.seed(existing)
                manager.updateLiveAnalyticsSnapshot(tracker.currentSnapshot())
            } catch (_: Exception) {
                // Non-fatal; continue tracking live session deltas.
            }
        }
    }

    private fun scheduleAnalyticsPersist(tracker: UsageAnalyticsTracker) {
        if (analyticsPersistJob?.isActive == true) return
        val prefsRepo = try {
            (application as NetMergeProApplication).container.preferencesRepository
        } catch (_: RuntimeException) {
            return
        }
        analyticsPersistJob = serviceScope.launch(Dispatchers.IO) {
            delay(ANALYTICS_PERSIST_DEBOUNCE_MS)
            try {
                prefsRepo.saveAnalyticsSnapshot(tracker.currentSnapshot())
            } catch (_: Exception) {
                // Non-fatal; next interval retries.
            }
        }
    }

    private fun flushAnalyticsNow(tracker: UsageAnalyticsTracker?) {
        if (tracker == null) return
        tracker.endSession(endReason = pendingEndReason, isInterruption = pendingIsInterruption)
        val snap = tracker.currentSnapshot()
        try {
            vpnManager().updateLiveAnalyticsSnapshot(snap)
        } catch (_: RuntimeException) {
            // Safe guard during test teardown.
        }
        val prefsRepo = try {
            (application as NetMergeProApplication).container.preferencesRepository
        } catch (_: RuntimeException) {
            return
        }
        serviceScope.launch(Dispatchers.IO) {
            try {
                prefsRepo.saveAnalyticsSnapshot(snap)
            } catch (_: Exception) {
                // Non-fatal during shutdown.
            }
        }
    }

    private fun seedAndAttachHistoryTracker(tracker: ConnectionHistoryTracker) {
        val prefsRepo = try {
            (application as NetMergeProApplication).container.preferencesRepository
        } catch (_: RuntimeException) {
            return
        }
        synchronized(serviceLock) {
            activeHistoryTracker?.removeListener(historyListener)
            activeHistoryTracker = tracker
        }
        serviceScope.launch(Dispatchers.IO) {
            try {
                val existing = prefsRepo.connectionHistory.first()
                // Only seed if empty or prepend existing history older than newly recorded entries.
                val current = tracker.snapshot()
                if (current.isEmpty() && existing.isNotEmpty()) {
                    tracker.seed(existing)
                } else if (existing.isNotEmpty()) {
                    val existingIds = current.map { it.id }.toSet()
                    tracker.seed(current + existing.filter { it.id !in existingIds })
                }
            } catch (_: Exception) {
                // Keep in-memory history intact if initial read fails.
            }
            tracker.addListener(historyListener)
        }
    }

    private fun scheduleHistoryPersist(
        entries: List<com.nextgenfix.netmergepro.model.ConnectionHistoryEntry>
    ) {
        val prefsRepo = try {
            (application as NetMergeProApplication).container.preferencesRepository
        } catch (_: RuntimeException) {
            return
        }
        historyPersistJob?.cancel()
        historyPersistJob = serviceScope.launch(Dispatchers.IO) {
            delay(HISTORY_PERSIST_DEBOUNCE_MS)
            try {
                prefsRepo.saveConnectionHistory(entries)
            } catch (_: Exception) {
                // Non-fatal; next history update will retry.
            }
        }
    }

    private fun flushHistoryNow(tracker: ConnectionHistoryTracker?) {
        if (tracker == null) return
        val snapshot = tracker.snapshot()
        if (snapshot.isEmpty()) return
        val prefsRepo = try {
            (application as NetMergeProApplication).container.preferencesRepository
        } catch (_: RuntimeException) {
            return
        }
        serviceScope.launch(Dispatchers.IO) {
            try {
                prefsRepo.saveConnectionHistory(snapshot)
            } catch (_: Exception) {
                // Non-fatal during shutdown.
            }
        }
    }

    private fun handleStopAction() {
        synchronized(serviceLock) {
            if (isStopping) return
            isStopping = true
        }

        VpnLog.i("ACTION_STOP received")
        val manager = vpnManager()
        manager.onServiceStopping()
        VpnNotificationHelper.updateNotification(this, VpnStatus.STOPPING)

        stopAndCleanup(notifyStopped = true)
    }

    override fun onRevoke() {
        VpnLog.w("onRevoke() called by system")
        pendingEndReason = "Permission Revoked"
        pendingIsInterruption = true
        synchronized(serviceLock) {
            isStopping = true
        }
        teardownEngineAndTun()
        demoteForeground()
        vpnManager().onPermissionRevoked()
        stopSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        VpnLog.i("NetworkVpnService.onDestroy()")
        synchronized(serviceLock) {
            isStopping = true
        }
        teardownEngineAndTun()
        demoteForeground()
        serviceScope.cancel()
        vpnManager().onServiceDestroyed()
        super.onDestroy()
    }

    private fun stopAndCleanup(notifyStopped: Boolean) {
        teardownEngineAndTun()
        demoteForeground()
        if (notifyStopped) {
            vpnManager().onServiceStopped()
        }
        stopSelf()
    }

    private fun teardownEngineAndTun() {
        unregisterNetworkLostListener()
        metricsCollectorJob?.cancel()
        metricsCollectorJob = null
        prefsCollectorJob?.cancel()
        prefsCollectorJob = null
        preferredUpstreamJob?.cancel()
        preferredUpstreamJob = null
        historyPersistJob?.cancel()
        historyPersistJob = null
        analyticsPersistJob?.cancel()
        analyticsPersistJob = null
        try {
            networkManager().setKeepSecondaryNetworksAlive(false)
        } catch (_: RuntimeException) {
            // Safe guard during test teardown.
        }

        isTunActive = false
        lastLoggedUpstreamId = null
        val engine: VpnForwardingEngineContract?
        val goAdapter: GoEngineAdapter?
        val descriptor: ParcelFileDescriptor?
        val historyTracker: ConnectionHistoryTracker?
        val analyticsTracker: UsageAnalyticsTracker?
        synchronized(serviceLock) {
            activeConnectionManager?.healthMonitor?.removeUnhealthyListener(unhealthyNetworkListener)
            activeConnectionManager = null
            historyTracker = activeHistoryTracker
            historyTracker?.removeListener(historyListener)
            activeHistoryTracker = null
            analyticsTracker = activeAnalyticsTracker
            activeAnalyticsTracker = null
            goAdapter = activeGoAdapter
            activeGoAdapter = null
            engine = forwardingEngine
            forwardingEngine = null
            descriptor = tunInterface
            tunInterface = null
        }

        if (goAdapter != null) {
            safeStopGoAdapter(goAdapter)
        }
        if (engine != null) {
            safeStopEngine(engine)
        }
        if (descriptor != null) {
            safeClose(descriptor)
        }
        flushHistoryNow(historyTracker)
        flushAnalyticsNow(analyticsTracker)
    }

    /**
     * Phase B1 feature-flagged Go engine foundation probe.
     * - When [goEngineEnabledProvider] returns `false` (default), skips Go completely and leaves
     *   the existing Kotlin forwarding engine untouched.
     * - When `true`, probes [GoEngineAdapter] using a duplicated FD (Kotlin retains ownership of
     *   [established]), publishes honest 4-stage status, tears down/detaches the adapter, and falls
     *   back safely to Kotlin forwarding unless `stop()`/`onDestroy()` occurred in-flight.
     *
     * @return `true` to continue starting the Kotlin forwarding engine, `false` if cancelled by teardown.
     */
    private fun probeGoEngineFoundationIfEnabled(
        established: ParcelFileDescriptor,
        protector: SocketProtector,
        upstreamProvider: UpstreamNetworkProvider,
        manager: VpnManager
    ): Boolean {
        if (!goEngineEnabledProvider()) {
            manager.updateGoEngineStatus(
                GoEngineStatus(
                    featureFlagEnabled = false,
                    nativeLibraryLoaded = false,
                    goEngineInitialized = false,
                    packetStackInitialized = false,
                    packetForwardingActive = false,
                    fallbackToKotlin = false,
                    activeBackendLabel = "Kotlin"
                )
            )
            return true
        }

        synchronized(serviceLock) {
            if (isStopping) {
                VpnLog.w("Stop requested before Go engine probe; aborting startup")
                return false
            }
        }

        val adapter = try {
            val override = goEngineAdapterFactory
            if (override != null) {
                override(established, protector, upstreamProvider)
            } else {
                GoEngineAdapter(
                    originalTunPfd = established,
                    socketProtector = protector,
                    upstreamProvider = upstreamProvider,
                    networksSnapshotProvider = {
                        try {
                            networkManager().getAllActiveNetworks().map { it.detected }
                        } catch (_: RuntimeException) {
                            emptyList()
                        }
                    },
                    preferencesProvider = { latestPreferences },
                    mtu = TUN_MTU,
                    onStatusChanged = { status ->
                        manager.updateGoEngineStatus(status)
                    },
                    nativeLibraryPresentCheck = {
                        goNativeLibraryPresentCheck?.invoke() ?: isGoNativeLibraryPresent()
                    }
                )
            }
        } catch (t: Throwable) {
            val msg = t.message ?: "Failed to create GoEngineAdapter."
            VpnLog.w("Go engine adapter creation failed; falling back to Kotlin engine: $msg")
            manager.updateGoEngineStatus(
                GoEngineStatus(
                    featureFlagEnabled = true,
                    nativeLibraryLoaded = false,
                    goEngineInitialized = false,
                    packetStackInitialized = false,
                    packetForwardingActive = false,
                    fallbackToKotlin = true,
                    activeBackendLabel = "Kotlin",
                    lastError = msg
                )
            )
            return synchronized(serviceLock) { !isStopping }
        }

        synchronized(serviceLock) {
            if (isStopping) {
                safeStopGoAdapter(adapter)
                return false
            }
            activeGoAdapter = adapter
        }

        val result = try {
            adapter.start()
        } catch (t: Throwable) {
            Result.failure(t)
        }

        val probedStatus = adapter.status.value
        synchronized(serviceLock) {
            if (activeGoAdapter === adapter) {
                activeGoAdapter = null
            }
        }
        safeStopGoAdapter(adapter)
        VpnLog.i("GO_ENGINE_STOPPED=${adapter.lastEngineStopped}")

        val cancelledDuringProbe = synchronized(serviceLock) { isStopping }
        if (cancelledDuringProbe) {
            VpnLog.i("GO_FALLBACK_TO_KOTLIN=false reason=cancelled_during_probe")
            VpnLog.w("Stop/destroy requested during Go engine probe; skipping Kotlin fallback")
            return false
        }

        val fallbackStatus = probedStatus.copy(
            featureFlagEnabled = true,
            packetStackInitialized = false,
            packetForwardingActive = false,
            fallbackToKotlin = true,
            activeBackendLabel = "Kotlin",
            lastError = probedStatus.lastError ?: result.exceptionOrNull()?.message
        )
        manager.updateGoEngineStatus(fallbackStatus)
        VpnLog.i("GO_FALLBACK_TO_KOTLIN=true")
        VpnLog.i(
            "Go engine diagnostic summary | " +
                "GO_NATIVE_LIBRARY_PRESENT=${adapter.lastNativeLibraryPresent} " +
                "GO_JAVA_BINDINGS_RESOLVED=${adapter.lastJavaBindingsResolved} " +
                "GO_NATIVE_LIBRARY_LOADED=${fallbackStatus.nativeLibraryLoaded} " +
                "GO_ENGINE_INITIALIZED=${fallbackStatus.goEngineInitialized} " +
                "GO_PACKET_STACK_INITIALIZED=false " +
                "GO_PACKET_FORWARDING_ACTIVE=false " +
                "GO_ENGINE_STOPPED=${adapter.lastEngineStopped} " +
                "GO_FALLBACK_TO_KOTLIN=true"
        )
        return true
    }

    /**
     * Truthfully checks whether `libgojni.so` is either extracted in `nativeLibraryDir`
     * or packaged uncompressed inside the installed APK/splits for one of the device ABIs.
     */
    private fun isGoNativeLibraryPresent(): Boolean {
        val nativeDir = applicationInfo?.nativeLibraryDir
        if (!nativeDir.isNullOrBlank()) {
            val extracted = java.io.File(nativeDir, "libgojni.so")
            if (extracted.isFile && extracted.length() > 0L) {
                return true
            }
        }
        val apkPaths = buildList {
            applicationInfo?.sourceDir?.takeIf { it.isNotBlank() }?.let { add(it) }
            applicationInfo?.splitSourceDirs?.filterNotNull()?.filter { it.isNotBlank() }?.let { addAll(it) }
        }
        val supportedAbis = Build.SUPPORTED_ABIS.toList().ifEmpty { listOf("arm64-v8a", "x86_64") }
        apkPaths.forEach { apkPath ->
            try {
                java.util.zip.ZipFile(apkPath).use { zip ->
                    for (abi in supportedAbis) {
                        val entry = zip.getEntry("lib/$abi/libgojni.so")
                        if (entry != null && entry.size > 0L) {
                            return true
                        }
                    }
                }
            } catch (_: Exception) {
                // Ignore unreadable split/source paths and continue checking.
            }
        }
        return false
    }

    private fun safeStopGoAdapter(adapter: GoEngineAdapter) {
        try {
            adapter.stop()
        } catch (ex: RuntimeException) {
            VpnLog.w("Error stopping GoEngineAdapter", ex)
        } finally {
            adapter.detachHost()
        }
    }

    private fun safeStopEngine(engine: VpnForwardingEngineContract) {
        try {
            engine.stop()
        } catch (ex: RuntimeException) {
            VpnLog.w("Error stopping engine", ex)
        }
    }

    private fun promoteToForeground(status: VpnStatus, errorDetail: String?) {
        val override = foregroundPromoter
        if (override != null) {
            override(status, errorDetail)
            isForegroundPromoted = true
            return
        }

        val notification = VpnNotificationHelper.buildNotification(this, status, errorDetail)
        val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED
        } else {
            0
        }

        ServiceCompat.startForeground(
            this,
            VpnNotificationHelper.NOTIFICATION_ID,
            notification,
            serviceType
        )
        isForegroundPromoted = true
    }

    private fun demoteForeground() {
        if (!isForegroundPromoted) return
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (_: RuntimeException) {
            // Safe guard during unexpected teardown.
        } finally {
            isForegroundPromoted = false
        }
    }

    private fun safeClose(descriptor: ParcelFileDescriptor) {
        try {
            descriptor.close()
        } catch (_: IOException) {
            // Already closed or invalid descriptor.
        }
    }

    companion object {
        const val ACTION_START = "com.nextgenfix.netmergepro.action.START_VPN"
        const val ACTION_STOP = "com.nextgenfix.netmergepro.action.STOP_VPN"

        const val SESSION_NAME = "NetMergePro IPv4 Engine"
        const val TUN_IPV4_ADDRESS = "10.89.0.2"
        const val TUN_IPV4_PREFIX = 32
        const val TUN_INTERFACE_CIDR = "$TUN_IPV4_ADDRESS/$TUN_IPV4_PREFIX"
        const val IPV4_DEFAULT_ROUTE = "0.0.0.0"
        const val TUN_MTU = 1500
        private const val HISTORY_PERSIST_DEBOUNCE_MS = 1_500L
        private const val ANALYTICS_PERSIST_DEBOUNCE_MS = 5_000L
        private const val NOTIFICATION_UPDATE_INTERVAL_MS = 3_000L
        val FALLBACK_IPV4_DNS = listOf("8.8.8.8", "1.1.1.1")
    }
}

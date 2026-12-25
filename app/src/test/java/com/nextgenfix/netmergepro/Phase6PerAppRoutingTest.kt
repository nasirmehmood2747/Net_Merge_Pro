package com.nextgenfix.netmergepro

import com.nextgenfix.netmergepro.model.AppAttributionState
import com.nextgenfix.netmergepro.model.AppFilterMode
import com.nextgenfix.netmergepro.model.AppNetworkPreference
import com.nextgenfix.netmergepro.model.AppRoutingCodec
import com.nextgenfix.netmergepro.model.AppRoutingConfig
import com.nextgenfix.netmergepro.model.AppRoutingRule
import com.nextgenfix.netmergepro.model.AppVpnRoutingMode
import com.nextgenfix.netmergepro.model.DetectedNetwork
import com.nextgenfix.netmergepro.model.InstalledAppInfo
import com.nextgenfix.netmergepro.model.NetMergePreferences
import com.nextgenfix.netmergepro.model.NetworkType
import com.nextgenfix.netmergepro.model.SchedulingMode
import com.nextgenfix.netmergepro.networking.ConnectionManager
import com.nextgenfix.netmergepro.networking.InstalledAppFilter
import com.nextgenfix.netmergepro.networking.ManagedUpstreamCandidate
import com.nextgenfix.netmergepro.networking.NetworkClassifier
import com.nextgenfix.netmergepro.networking.NetworkScheduler
import com.nextgenfix.netmergepro.networking.SchedulableNetwork
import com.nextgenfix.netmergepro.service.AppRoutingVpnConfigurator
import com.nextgenfix.netmergepro.vpn.engine.AppConnectionOwner
import com.nextgenfix.netmergepro.vpn.engine.ConnectionUidResolver
import com.nextgenfix.netmergepro.vpn.engine.EnginePacketSink
import com.nextgenfix.netmergepro.vpn.engine.PacketCodec
import com.nextgenfix.netmergepro.vpn.engine.PerAppTrafficTracker
import com.nextgenfix.netmergepro.vpn.engine.SocketProtector
import com.nextgenfix.netmergepro.vpn.engine.VpnForwardingEngine
import com.nextgenfix.netmergepro.vpn.engine.VpnMetricsTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class Phase6PerAppRoutingTest {

    private val selfPkg = "com.nextgenfix.netmergepro"
    private val sampleApps = listOf(
        InstalledAppInfo(selfPkg, "NetMergePro", 10100, isSystemApp = false, isLaunchable = true, isSelfApp = true),
        InstalledAppInfo("com.example.browser", "Fast Browser", 10101, isSystemApp = false, isLaunchable = true),
        InstalledAppInfo("com.example.video", "Stream Video", 10102, isSystemApp = false, isLaunchable = true),
        InstalledAppInfo("com.android.systemsvc", "System Helper", 1000, isSystemApp = true, isLaunchable = false),
        InstalledAppInfo("com.android.settings", "Settings", 1001, isSystemApp = true, isLaunchable = true)
    )

    private fun detected(
        id: String,
        type: NetworkType,
        iface: String,
        dns: List<String> = emptyList(),
        validated: Boolean = true,
        hasInternet: Boolean = true
    ) = DetectedNetwork(
        networkId = id,
        networkType = type,
        connectionState = NetworkClassifier.resolveConnectionState(hasInternet, validated),
        hasInternetCapability = hasInternet,
        isInternetValidated = validated,
        interfaceName = iface,
        dnsServers = dns
    )

    // 1. Application discovery, non-launchable handling, search & filtering
    @Test
    fun appDiscovery_searchAndFiltering_handlesSystemUserAndNonLaunchableApps() {
        val all = InstalledAppFilter.filterAndSort(sampleApps, "", AppFilterMode.ALL)
        assertEquals(5, all.size)
        // Self app floats first for immediate bypass visibility.
        assertEquals(selfPkg, all.first().packageName)

        val userApps = InstalledAppFilter.filterAndSort(sampleApps, "", AppFilterMode.USER)
        assertEquals(3, userApps.size)
        assertTrue(userApps.none { it.isSystemApp })

        val systemApps = InstalledAppFilter.filterAndSort(sampleApps, "", AppFilterMode.SYSTEM)
        assertEquals(2, systemApps.size)
        assertTrue(systemApps.any { !it.isLaunchable && it.packageName == "com.android.systemsvc" })

        val searchByName = InstalledAppFilter.filterAndSort(sampleApps, "browser", AppFilterMode.ALL)
        assertEquals(listOf("com.example.browser"), searchByName.map { it.packageName })

        val searchByPkg = InstalledAppFilter.filterAndSort(sampleApps, "systemsvc", AppFilterMode.SYSTEM)
        assertEquals(listOf("com.android.systemsvc"), searchByPkg.map { it.packageName })

        val noMatches = InstalledAppFilter.filterAndSort(sampleApps, "zzz_missing", AppFilterMode.ALL)
        assertTrue(noMatches.isEmpty())
    }

    // 2. Included/excluded rules & conflict resolution
    @Test
    fun routingRules_resolveConflictsAndAlwaysBypassSelfApp() {
        val conflicting = AppRoutingRule(
            packageName = "com.example.browser",
            includedInVpn = true,
            excludedFromVpn = true,
            networkPreference = AppNetworkPreference.CELLULAR_PREFERRED
        )
        val selfAttempt = AppRoutingRule(
            packageName = selfPkg,
            includedInVpn = true,
            excludedFromVpn = false
        )

        val excludeConfig = AppRoutingConfig(
            vpnRoutingMode = AppVpnRoutingMode.EXCLUDE_MODE,
            rules = mapOf(conflicting.packageName to conflicting, selfPkg to selfAttempt)
        ).normalized(selfPkg)

        assertFalse(excludeConfig.ruleFor("com.example.browser").includedInVpn)
        assertTrue(excludeConfig.ruleFor("com.example.browser").excludedFromVpn)
        assertFalse(excludeConfig.isRoutedThroughVpn(selfPkg, selfPkg))
        assertFalse(excludeConfig.isRoutedThroughVpn("com.example.browser", selfPkg))
        assertTrue(excludeConfig.isRoutedThroughVpn("com.example.video", selfPkg))

        val includeConfig = AppRoutingConfig(
            vpnRoutingMode = AppVpnRoutingMode.INCLUDE_MODE,
            rules = mapOf(conflicting.packageName to conflicting, selfPkg to selfAttempt)
        ).normalized(selfPkg)

        assertTrue(includeConfig.ruleFor("com.example.browser").includedInVpn)
        assertFalse(includeConfig.ruleFor("com.example.browser").excludedFromVpn)
        assertFalse(includeConfig.isRoutedThroughVpn(selfPkg, selfPkg))
        assertTrue(includeConfig.isRoutedThroughVpn("com.example.browser", selfPkg))
        assertFalse(includeConfig.isRoutedThroughVpn("com.example.video", selfPkg))
    }

    // 3. Persistent codec round-trip, deduplication, special chars, and malformed lines
    @Test
    fun codec_roundTripsUnicodeLabelsDeduplicatesAndSkipsMalformedLines() {
        val original = mapOf(
            "com.example.browser" to AppRoutingRule(
                packageName = "com.example.browser",
                excludedFromVpn = true,
                networkPreference = AppNetworkPreference.CELLULAR_PREFERRED,
                lastKnownLabel = "Browser\tPro 🚀"
            ),
            "com.example.video" to AppRoutingRule(
                packageName = "com.example.video",
                includedInVpn = true,
                networkPreference = AppNetworkPreference.WIFI_PREFERRED,
                lastKnownLabel = "Video\nHD"
            )
        )
        val encoded = AppRoutingCodec.encodeRules(original)
        val corrupted = "$encoded\nmalformed_line_without_tabs\n"
        val decoded = AppRoutingCodec.decodeRules(corrupted)

        assertEquals(2, decoded.size)
        assertEquals(original["com.example.browser"], decoded["com.example.browser"])
        assertEquals(original["com.example.video"], decoded["com.example.video"])

        // Reset to empty encodes cleanly to blank string.
        assertEquals("", AppRoutingCodec.encodeRules(emptyMap()))
        assertTrue(AppRoutingCodec.decodeRules("").isEmpty())
    }

    // 4. Uninstalled applications detection and safe pruning
    @Test
    fun uninstalledApplications_areDetectedAndPrunedWithoutLosingInstalledRules() {
        val config = AppRoutingConfig(
            vpnRoutingMode = AppVpnRoutingMode.EXCLUDE_MODE,
            rules = mapOf(
                "com.example.browser" to AppRoutingRule("com.example.browser", excludedFromVpn = true),
                "com.gone.app" to AppRoutingRule("com.gone.app", excludedFromVpn = true, networkPreference = AppNetworkPreference.WIFI_PREFERRED)
            )
        )
        val installed = setOf(selfPkg, "com.example.browser", "com.example.video")
        val missing = config.findUninstalledRules(installed)
        assertEquals(listOf("com.gone.app"), missing.map { it.packageName })

        val (cleaned, removed) = config.pruneUninstalled(installed)
        assertEquals(listOf("com.gone.app"), removed)
        assertEquals(setOf("com.example.browser"), cleaned.rules.keys)
    }

    // 5. VPN Builder allowlist/denylist mutual exclusivity, self-bypass, and empty include guard
    @Test
    fun vpnConfigurator_enforcesMutualExclusivitySelfBypassAndEmptyIncludeGuard() {
        val installed = setOf(selfPkg, "com.example.browser", "com.example.video")

        // Exclude mode: always includes self, skips uninstalled, never calls addAllowed.
        val allowedCalls1 = mutableListOf<String>()
        val disallowedCalls1 = mutableListOf<String>()
        val excludeConfig = AppRoutingConfig(
            vpnRoutingMode = AppVpnRoutingMode.EXCLUDE_MODE,
            rules = mapOf(
                "com.example.browser" to AppRoutingRule("com.example.browser", excludedFromVpn = true),
                "com.uninstalled.pkg" to AppRoutingRule("com.uninstalled.pkg", excludedFromVpn = true)
            )
        )
        val res1 = AppRoutingVpnConfigurator.apply(
            config = excludeConfig,
            installedPackages = installed,
            selfPackageName = selfPkg,
            addAllowedApplication = { allowedCalls1.add(it) },
            addDisallowedApplication = { disallowedCalls1.add(it) }
        )
        assertTrue(res1.isSuccess)
        assertTrue(allowedCalls1.isEmpty())
        assertEquals(listOf("com.example.browser", selfPkg), disallowedCalls1)
        assertEquals(listOf("com.uninstalled.pkg"), res1.getOrThrow().skippedUninstalledPackages)

        // Include mode with zero installed apps MUST fail rather than route all traffic!
        val emptyInclude = AppRoutingConfig(
            vpnRoutingMode = AppVpnRoutingMode.INCLUDE_MODE,
            rules = mapOf("com.uninstalled.pkg" to AppRoutingRule("com.uninstalled.pkg", includedInVpn = true))
        )
        val res2 = AppRoutingVpnConfigurator.apply(
            config = emptyInclude,
            installedPackages = installed,
            selfPackageName = selfPkg,
            addAllowedApplication = {},
            addDisallowedApplication = {}
        )
        assertTrue(res2.isFailure)

        // Include mode with valid selection calls ONLY addAllowedApplication and skips NameNotFoundException.
        val allowedCalls3 = mutableListOf<String>()
        val disallowedCalls3 = mutableListOf<String>()
        val includeConfig = AppRoutingConfig(
            vpnRoutingMode = AppVpnRoutingMode.INCLUDE_MODE,
            rules = mapOf(
                "com.example.browser" to AppRoutingRule("com.example.browser", includedInVpn = true),
                "com.example.video" to AppRoutingRule("com.example.video", includedInVpn = true)
            )
        )
        val res3 = AppRoutingVpnConfigurator.apply(
            config = includeConfig,
            installedPackages = installed,
            selfPackageName = selfPkg,
            addAllowedApplication = { pkg ->
                if (pkg == "com.example.video") throw IllegalArgumentException("not found")
                allowedCalls3.add(pkg)
            },
            addDisallowedApplication = { disallowedCalls3.add(it) }
        )
        assertTrue(res3.isSuccess)
        assertTrue(disallowedCalls3.isEmpty())
        assertEquals(listOf("com.example.browser"), allowedCalls3)
        assertEquals(listOf("com.example.video"), res3.getOrThrow().skippedNotFoundPackages)
    }

    // 6. Scheduler integration with per-app network preference & explicit fallback
    @Test
    fun schedulerAndConnectionManager_honorPerAppPreferenceAndFallBackSafely() {
        val scheduler = NetworkScheduler()
        val wifi = SchedulableNetwork("wifi-1", NetworkType.WIFI, true, true, priority = 1)
        val cell = SchedulableNetwork("cell-1", NetworkType.MOBILE, true, true, priority = 2)
        val eth = SchedulableNetwork("eth-1", NetworkType.ETHERNET, true, true, priority = 0)

        // Preferred Cellular selected even though Ethernet has higher priority.
        val (sel1, fb1) = scheduler.selectNetworkWithPreference(listOf(eth, wifi, cell), SchedulingMode.PRIORITY, NetworkType.MOBILE)
        assertEquals("cell-1", sel1?.networkId)
        assertFalse(fb1)

        // When Cellular is unhealthy, NEVER assign Cellular — fall back cleanly to Ethernet (global PRIORITY).
        val (sel2, fb2) = scheduler.selectNetworkWithPreference(
            listOf(eth, wifi, cell.copy(isHealthy = false)),
            SchedulingMode.PRIORITY,
            NetworkType.MOBILE
        )
        assertEquals("eth-1", sel2?.networkId)
        assertTrue(fb2)

        // ConnectionManager end-to-end preference lookup by package name.
        val routingConfig = AppRoutingConfig(
            rules = mapOf(
                "com.example.video" to AppRoutingRule(
                    packageName = "com.example.video",
                    networkPreference = AppNetworkPreference.CELLULAR_PREFERRED
                ),
                "com.example.browser" to AppRoutingRule(
                    packageName = "com.example.browser",
                    networkPreference = AppNetworkPreference.ETHERNET_PREFERRED
                )
            )
        )
        val cm = ConnectionManager(
            candidateSource = {
                listOf(
                    ManagedUpstreamCandidate(detected("wifi-1", NetworkType.WIFI, "wlan0"), {}, {}),
                    ManagedUpstreamCandidate(detected("cell-1", NetworkType.MOBILE, "rmnet0"), {}, {})
                )
            },
            preferencesProvider = {
                NetMergePreferences(
                    schedulingMode = SchedulingMode.WIFI_FIRST,
                    appRoutingConfig = routingConfig
                )
            }
        )

        // Video app prefers Cellular -> gets cell-1.
        assertEquals("cell-1", cm.allocateForNewConnection(AppNetworkPreference.AUTO, "com.example.video")?.networkId)
        // Browser prefers Ethernet (unavailable) -> falls back safely to global WIFI_FIRST (wifi-1).
        assertEquals("wifi-1", cm.allocateForNewConnection(AppNetworkPreference.AUTO, "com.example.browser")?.networkId)
        // Unknown/unattributed app -> follows global WIFI_FIRST (wifi-1).
        assertEquals("wifi-1", cm.allocateForNewConnection(AppNetworkPreference.AUTO, null)?.networkId)
    }

    // 7. Honest per-app traffic attribution (attributed vs unattributed separated cleanly)
    @Test
    fun forwardingEngine_attributesRealTrafficOnlyWhenUidAvailable_andTracksUnattributedSeparately() {
        val echo = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        val echoDone = CountDownLatch(2)
        val serverThread = Thread {
            repeat(2) {
                try {
                    val buf = ByteArray(256)
                    val pkt = DatagramPacket(buf, buf.size)
                    echo.receive(pkt)
                    echo.send(DatagramPacket(pkt.data, pkt.length, pkt.address, pkt.port))
                    echoDone.countDown()
                } catch (_: Exception) {
                }
            }
        }.apply { isDaemon = true; start() }

        val wifi = detected("wifi-1", NetworkType.WIFI, "wlan0")
        val cm = ConnectionManager(
            candidateSource = { listOf(ManagedUpstreamCandidate(wifi, {}, {})) },
            preferencesProvider = { NetMergePreferences() }
        )
        val resolver = object : ConnectionUidResolver {
            override fun resolveOwner(
                isTcp: Boolean,
                localIp: ByteArray,
                localPort: Int,
                remoteIp: ByteArray,
                remotePort: Int
            ): AppConnectionOwner? = if (localPort == 56001) {
                AppConnectionOwner(uid = 10101, packageName = "com.example.browser", appName = "Fast Browser")
            } else {
                null // Unattributed packet must NOT be fabricated into any app bucket.
            }

            override fun attributionState(): AppAttributionState = AppAttributionState.AVAILABLE
            override fun attributionNote(): String = "Test UID resolver"
        }

        val appTracker = PerAppTrafficTracker()
        val metricsTracker = VpnMetricsTracker()
        val engine = VpnForwardingEngine(
            tunInput = ByteArrayInputStream(ByteArray(0)),
            packetSink = object : EnginePacketSink {
                override fun writePacket(packet: ByteArray, length: Int) = true
            },
            socketProtector = object : SocketProtector {
                override fun protect(socket: Socket) = true
                override fun protect(socket: DatagramSocket) = true
            },
            upstreamProvider = cm,
            metricsTracker = metricsTracker,
            uidResolver = resolver,
            perAppTrafficTracker = appTracker
        )

        val clientIp = byteArrayOf(10, 89, 0, 2)
        val dstIp = byteArrayOf(127, 0, 0, 1)
        val p1 = PacketCodec.buildIpv4UdpPacket(clientIp, 56001, dstIp, echo.localPort, "hello".toByteArray())!!
        val p2 = PacketCodec.buildIpv4UdpPacket(clientIp, 56002, dstIp, echo.localPort, "world!".toByteArray())!!
        engine.processRawPacket(p1, p1.size)
        engine.processRawPacket(p2, p2.size)
        assertTrue(echoDone.await(3, TimeUnit.SECONDS))
        // Allow receive thread to account response bytes briefly.
        Thread.sleep(100L)
        engine.syncMultiNetworkTelemetry()

        val snap = metricsTracker.snapshot()
        assertEquals(1, snap.perAppStats.size)
        val browserStats = snap.perAppStats.first()
        assertEquals("com.example.browser", browserStats.packageName)
        assertEquals(5L, browserStats.bytesSent)
        assertTrue("Expected received bytes for attributed app", browserStats.bytesReceived >= 5L)
        assertTrue("Expected unattributed bytes for unknown flow", snap.unattributedBytes >= 6L)
        assertNotNull(snap.appAttributionNote)

        engine.stop()
        echo.close()
        serverThread.interrupt()
    }
}

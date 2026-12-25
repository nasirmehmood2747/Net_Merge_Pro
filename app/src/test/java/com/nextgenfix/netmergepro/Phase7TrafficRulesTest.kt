package com.nextgenfix.netmergepro

import com.nextgenfix.netmergepro.model.AppNetworkPreference
import com.nextgenfix.netmergepro.model.AppRoutingConfig
import com.nextgenfix.netmergepro.model.BandwidthLimitSpec
import com.nextgenfix.netmergepro.model.BandwidthLimitUnit
import com.nextgenfix.netmergepro.model.ConnectionHistoryCodec
import com.nextgenfix.netmergepro.model.ConnectionHistoryEntry
import com.nextgenfix.netmergepro.model.ConnectionResult
import com.nextgenfix.netmergepro.model.ConnectionState
import com.nextgenfix.netmergepro.model.DetectedNetwork
import com.nextgenfix.netmergepro.model.Ipv4Cidr
import com.nextgenfix.netmergepro.model.NetMergePreferences
import com.nextgenfix.netmergepro.model.NetworkType
import com.nextgenfix.netmergepro.model.PortRangeSpec
import com.nextgenfix.netmergepro.model.SchedulingMode
import com.nextgenfix.netmergepro.model.TrafficCategory
import com.nextgenfix.netmergepro.model.TrafficPriority
import com.nextgenfix.netmergepro.model.TrafficProtocolFilter
import com.nextgenfix.netmergepro.model.TrafficRule
import com.nextgenfix.netmergepro.model.TrafficRulesCodec
import com.nextgenfix.netmergepro.model.TrafficRulesConfig
import com.nextgenfix.netmergepro.networking.ConnectionManager
import com.nextgenfix.netmergepro.networking.ManagedUpstreamCandidate
import com.nextgenfix.netmergepro.networking.NetworkScheduler
import com.nextgenfix.netmergepro.networking.SchedulableNetwork
import com.nextgenfix.netmergepro.networking.TrafficClassifier
import com.nextgenfix.netmergepro.networking.TrafficFlowDescriptor
import com.nextgenfix.netmergepro.networking.TrafficRuleEngine
import com.nextgenfix.netmergepro.vpn.engine.BandwidthLimiter
import com.nextgenfix.netmergepro.vpn.engine.ConnectionHistoryTracker
import com.nextgenfix.netmergepro.vpn.engine.EnginePacketSink
import com.nextgenfix.netmergepro.vpn.engine.PacketCodec
import com.nextgenfix.netmergepro.vpn.engine.SocketProtector
import com.nextgenfix.netmergepro.vpn.engine.TcpFlags
import com.nextgenfix.netmergepro.vpn.engine.TokenBucket
import com.nextgenfix.netmergepro.vpn.engine.UdpForwarder
import com.nextgenfix.netmergepro.vpn.engine.UpstreamBinding
import com.nextgenfix.netmergepro.vpn.engine.UpstreamNetworkProvider
import com.nextgenfix.netmergepro.vpn.engine.VpnForwardingEngine
import com.nextgenfix.netmergepro.vpn.engine.VpnMetricsTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class Phase7TrafficRulesTest {

    @Test
    fun cidrAndPortRangeMatching_handlesValidAndInvalidInputs() {
        val subnet = Ipv4Cidr.parse("192.168.10.0/24")
        assertNotNull(subnet)
        assertTrue(subnet!!.matches(byteArrayOf(192.toByte(), 168.toByte(), 10, 42)))
        assertFalse(subnet.matches(byteArrayOf(192.toByte(), 168.toByte(), 11, 42)))
        assertTrue(subnet.matchesIpString("192.168.10.255"))

        val single = Ipv4Cidr.parse("8.8.8.8")
        assertNotNull(single)
        assertTrue(single!!.matches(byteArrayOf(8, 8, 8, 8)))
        assertFalse(single.matches(byteArrayOf(8, 8, 8, 9)))

        assertNull(Ipv4Cidr.parse("999.1.1.1"))
        assertNull(Ipv4Cidr.parse("10.0.0.0/33"))
        assertNull(Ipv4Cidr.parse("not-an-ip"))

        val range = PortRangeSpec.parse("8000-9000")
        assertNotNull(range)
        assertTrue(range!!.matches(8000))
        assertTrue(range.matches(8500))
        assertTrue(range.matches(9000))
        assertFalse(range.matches(7999))

        val reversed = PortRangeSpec.parse("500-400")
        assertNotNull(reversed)
        assertTrue(reversed!!.matches(450))

        assertNull(PortRangeSpec.parse("0"))
        assertNull(PortRangeSpec.parse("70000"))
        assertNull(PortRangeSpec.parse("80-90-100"))
    }

    @Test
    fun classifier_classifiesByTransportAndPortOnly() {
        assertEquals(TrafficCategory.DNS, TrafficClassifier.classify(isTcp = false, isDns = true, destinationPort = 53))
        assertEquals(TrafficCategory.DNS, TrafficClassifier.classify(isTcp = true, isDns = true, destinationPort = 53))
        assertEquals(TrafficCategory.TCP_WEB, TrafficClassifier.classify(isTcp = true, isDns = false, destinationPort = 443))
        assertEquals(TrafficCategory.TCP_WEB, TrafficClassifier.classify(isTcp = true, isDns = false, destinationPort = 80))
        assertEquals(TrafficCategory.TCP_OTHER, TrafficClassifier.classify(isTcp = true, isDns = false, destinationPort = 8443))
        assertEquals(TrafficCategory.UDP_OTHER, TrafficClassifier.classify(isTcp = false, isDns = false, destinationPort = 19302))
    }

    @Test
    fun ruleEngine_enforcesExplicitPrecedenceAndAutoInheritance() {
        val ruleLow = TrafficRule(
            id = "r2",
            name = "Web Cellular",
            order = 1,
            enabled = true,
            protocol = TrafficProtocolFilter.TCP,
            destinationPortRange = "443",
            networkPreference = AppNetworkPreference.CELLULAR_PREFERRED,
            priority = TrafficPriority.LOW,
            bandwidthLimit = BandwidthLimitSpec(downloadLimitValue = 500, unit = BandwidthLimitUnit.KBPS)
        )
        val ruleHigh = TrafficRule(
            id = "r1",
            name = "Video App Auto Net",
            order = 0,
            enabled = true,
            packageName = "com.example.video",
            protocol = TrafficProtocolFilter.TCP,
            destinationCidr = "10.20.0.0/16",
            destinationPortRange = "400-500",
            networkPreference = AppNetworkPreference.AUTO,
            priority = TrafficPriority.HIGH
        )
        val disabledFirst = TrafficRule(
            id = "r0",
            name = "Disabled",
            order = -1,
            enabled = false,
            networkPreference = AppNetworkPreference.ETHERNET_PREFERRED,
            priority = TrafficPriority.LOW
        )
        val config = TrafficRulesConfig(
            rules = listOf(ruleLow, ruleHigh, disabledFirst),
            appPriorities = mapOf("com.example.chat" to TrafficPriority.HIGH),
            appBandwidthLimits = mapOf(
                "com.example.chat" to BandwidthLimitSpec(uploadLimitValue = 128, unit = BandwidthLimitUnit.KBPS)
            ),
            globalBandwidthLimit = BandwidthLimitSpec(downloadLimitValue = 10, unit = BandwidthLimitUnit.MBPS)
        )
        val appRouting = AppRoutingConfig(
            rules = mapOf(
                "com.example.video" to com.nextgenfix.netmergepro.model.AppRoutingRule(
                    packageName = "com.example.video",
                    networkPreference = AppNetworkPreference.WIFI_PREFERRED
                )
            )
        )
        val engine = TrafficRuleEngine(config)

        // Matches ruleHigh (order 0); AUTO network inherits Phase 6 WIFI_PREFERRED.
        val videoResult = engine.evaluate(
            TrafficFlowDescriptor(
                isTcp = true,
                isDns = false,
                destinationIp = byteArrayOf(10, 20, 1, 5),
                destinationPort = 443,
                packageName = "com.example.video"
            ),
            appRoutingConfig = appRouting
        )
        assertEquals("r1", videoResult.matchedRule?.id)
        assertEquals(AppNetworkPreference.WIFI_PREFERRED, videoResult.networkPreference)
        assertEquals(TrafficPriority.HIGH, videoResult.priority)
        assertEquals(10L * 1024L * 1024L, videoResult.bandwidthLimit.downloadBytesPerSecond())

        // DNS is ALWAYS exempt from bandwidth limits even when global/category caps exist.
        val dnsResult = engine.evaluate(
            TrafficFlowDescriptor(
                isTcp = false,
                isDns = true,
                destinationIp = byteArrayOf(8, 8, 8, 8),
                destinationPort = 53,
                packageName = "com.example.chat"
            ),
            appRoutingConfig = appRouting
        )
        assertTrue(dnsResult.bandwidthLimit.isUnlimited)
        assertEquals(TrafficCategory.DNS, dnsResult.category)
        assertEquals(TrafficPriority.HIGH, dnsResult.priority)

        // No rule matches chat app on port 5222 -> per-app priority and limit apply.
        val chatResult = engine.evaluate(
            TrafficFlowDescriptor(
                isTcp = true,
                isDns = false,
                destinationIp = byteArrayOf(1, 1, 1, 1),
                destinationPort = 5222,
                packageName = "com.example.chat"
            ),
            appRoutingConfig = appRouting
        )
        assertNull(chatResult.matchedRule)
        assertEquals(TrafficPriority.HIGH, chatResult.priority)
        assertEquals(128L * 1024L, chatResult.bandwidthLimit.uploadBytesPerSecond())
    }

    @Test
    fun ruleEngine_concurrentUpdatesAndEvaluationsStayConsistent() {
        val engine = TrafficRuleEngine()
        val failed = AtomicBoolean(false)
        val latch = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(4)

        val writer = executor.submit {
            latch.await()
            for (i in 1..400) {
                engine.updateRules(
                    TrafficRulesConfig(
                        rules = listOf(
                            TrafficRule(
                                id = "rule-$i",
                                name = "Rule $i",
                                order = 0,
                                protocol = TrafficProtocolFilter.TCP,
                                destinationPortRange = "443",
                                priority = if (i % 2 == 0) TrafficPriority.HIGH else TrafficPriority.LOW
                            )
                        )
                    )
                )
            }
        }
        val readers = (1..3).map {
            executor.submit {
                latch.await()
                try {
                    val flow = TrafficFlowDescriptor(true, false, byteArrayOf(8, 8, 4, 4), 443, "com.test")
                    for (j in 1..600) {
                        val res = engine.evaluate(flow)
                        assertNotNull(res.category)
                        assertNotNull(res.priority)
                    }
                } catch (_: Throwable) {
                    failed.set(true)
                }
            }
        }

        latch.countDown()
        writer.get(5, TimeUnit.SECONDS)
        readers.forEach { it.get(5, TimeUnit.SECONDS) }
        executor.shutdownNow()
        assertFalse(failed.get())
    }

    @Test
    fun scheduler_priorityBoostRespectsAntiStarvation() {
        val scheduler = NetworkScheduler()
        val wifi = SchedulableNetwork("wifi-1", NetworkType.WIFI, true, true, priority = 1, weight = 50)
        val cell = SchedulableNetwork("cell-1", NetworkType.MOBILE, true, true, priority = 2, weight = 50)
        val candidates = listOf(wifi, cell)

        // Elevated dispatches pick priority-1 Wi-Fi until ANTI_STARVATION_THRESHOLD is hit.
        repeat(NetworkScheduler.ANTI_STARVATION_THRESHOLD) {
            val (selected, _) = scheduler.selectNetworkWithPriority(
                candidates,
                SchedulingMode.BALANCED,
                preferredNetworkType = null,
                trafficPriority = TrafficPriority.CRITICAL
            )
            assertEquals("wifi-1", selected?.networkId)
        }

        // Next dispatch rotates fairly via BALANCED round-robin so secondary links are not starved.
        val afterThreshold = mutableSetOf<String>()
        repeat(2) {
            val (selected, _) = scheduler.selectNetworkWithPriority(
                candidates,
                SchedulingMode.BALANCED,
                preferredNetworkType = null,
                trafficPriority = TrafficPriority.NORMAL
            )
            if (selected != null) afterThreshold.add(selected.networkId)
        }
        assertEquals(setOf("wifi-1", "cell-1"), afterThreshold)
    }

    @Test
    fun tokenBucketAndLimiter_paceTrafficExemptDnsAndBoundWait() {
        val fakeNanos = AtomicLong(0L)
        val sleptMs = AtomicLong(0L)
        val bucket = TokenBucket(
            bytesPerSecond = 10_000L,
            clockNanos = { fakeNanos.get() },
            sleeperMs = { ms ->
                sleptMs.addAndGet(ms)
                fakeNanos.addAndGet(ms * 1_000_000L)
            },
            maxWaitMsPerAcquire = 250L
        )
        // Consume initial 4096B burst immediately.
        assertEquals(0L, bucket.acquire(4_096))
        // Next 2000B requires ~200ms sleep at 10 KB/s.
        val waited = bucket.acquire(2_000)
        assertTrue("Expected positive pacing delay, got $waited", waited in 150L..250L)

        // Oversized request is bounded by maxWaitMsPerAcquire (never deadlocks).
        val bounded = bucket.acquire(500_000)
        assertTrue("Expected wait <= 250ms, got $bounded", bounded <= 250L)

        // BandwidthLimiter always exempts DNS.
        val limiterSleeps = AtomicLong(0L)
        val limiter = BandwidthLimiter(
            clockNanos = { fakeNanos.get() },
            sleeperMs = { ms -> limiterSleeps.addAndGet(ms) }
        )
        assertEquals(0L, limiter.paceUpload("global", 1_024L, 50_000, isDns = true))
        assertEquals(0L, limiter.paceDownload("global", 1_024L, 50_000, isDns = true))
        assertEquals(0L, limiterSleeps.get())
    }

    @Test
    fun codecs_roundTripAndCapHistoryAt200Entries() {
        val original = TrafficRulesConfig(
            rules = listOf(
                TrafficRule(
                    id = "r-alpha",
                    name = "Game UDP\tRule",
                    order = 0,
                    enabled = true,
                    packageName = "com.example.game",
                    protocol = TrafficProtocolFilter.UDP,
                    destinationCidr = "203.0.113.0/24",
                    destinationPortRange = "7000-7010",
                    networkPreference = AppNetworkPreference.CELLULAR_PREFERRED,
                    priority = TrafficPriority.HIGH,
                    bandwidthLimit = BandwidthLimitSpec(uploadLimitValue = 2, downloadLimitValue = 5, unit = BandwidthLimitUnit.MBPS)
                )
            ),
            categoryPriorities = mapOf(
                TrafficCategory.DNS to TrafficPriority.CRITICAL,
                TrafficCategory.TCP_WEB to TrafficPriority.NORMAL,
                TrafficCategory.TCP_OTHER to TrafficPriority.LOW,
                TrafficCategory.UDP_OTHER to TrafficPriority.HIGH
            ),
            categoryBandwidthLimits = mapOf(
                TrafficCategory.TCP_OTHER to BandwidthLimitSpec(downloadLimitValue = 512, unit = BandwidthLimitUnit.KBPS)
            ),
            appPriorities = mapOf("com.example.call" to TrafficPriority.CRITICAL),
            appBandwidthLimits = mapOf(
                "com.example.dl" to BandwidthLimitSpec(downloadLimitValue = 1024, unit = BandwidthLimitUnit.KBPS)
            ),
            globalBandwidthLimit = BandwidthLimitSpec(uploadLimitValue = 20, unit = BandwidthLimitUnit.MBPS)
        )
        val encoded = TrafficRulesCodec.encode(original)
        val decoded = TrafficRulesCodec.decode(encoded)
        assertEquals(original.normalized(), decoded)

        // Malformed lines ignored gracefully.
        val noisy = ConnectionHistoryCodec.decode("corrupt_line\n\n")
        assertTrue(noisy.isEmpty())

        // Bounded at 200 entries.
        val entries = (1..250).map { i ->
            ConnectionHistoryEntry(
                id = "id-$i",
                startedAtEpochMs = 1_000L + i,
                endedAtEpochMs = 2_000L + i,
                protocol = "TCP",
                destinationEndpoint = "1.1.1.1:443",
                packageName = "com.example.app",
                networkType = NetworkType.WIFI,
                networkId = "wifi-1",
                result = if (i % 2 == 0) ConnectionResult.COMPLETED else ConnectionResult.TIMEOUT,
                failureReason = if (i % 2 == 0) null else "Idle timeout",
                bytesSent = i * 10L,
                bytesReceived = i * 20L,
                priority = TrafficPriority.HIGH,
                appliedRuleName = "Rule $i"
            )
        }
        val historyDecoded = ConnectionHistoryCodec.decode(ConnectionHistoryCodec.encode(entries))
        assertEquals(ConnectionHistoryCodec.MAX_HISTORY_ENTRIES, historyDecoded.size)
        assertEquals("id-1", historyDecoded.first().id)
        assertEquals("id-200", historyDecoded.last().id)
    }

    @Test
    fun historyTracker_retainsNewestBoundedAndClears() {
        val tracker = ConnectionHistoryTracker(maxEntries = 3)
        val callbackSizes = mutableListOf<Int>()
        tracker.addListener { callbackSizes.add(it.size) }

        repeat(5) { idx ->
            tracker.record(
                ConnectionHistoryEntry(
                    id = "s-$idx",
                    startedAtEpochMs = idx * 10L,
                    endedAtEpochMs = idx * 10L + 5L,
                    protocol = "UDP",
                    destinationEndpoint = "8.8.8.8:53",
                    result = ConnectionResult.COMPLETED
                )
            )
        }
        assertEquals(listOf("s-4", "s-3", "s-2"), tracker.snapshot().map { it.id })
        assertEquals(listOf(1, 2, 3, 3, 3), callbackSizes)

        tracker.clear()
        assertTrue(tracker.snapshot().isEmpty())
    }

    @Test
    fun connectionManager_evaluatesRulesAndRoutesNewConnectionsOnly() {
        var prefs = NetMergePreferences(
            wifiEnabled = true,
            mobileEnabled = true,
            schedulingMode = SchedulingMode.BALANCED,
            trafficRulesConfig = TrafficRulesConfig(
                rules = listOf(
                    TrafficRule(
                        id = "cell-rule",
                        name = "Force Cellular for Port 9000",
                        order = 0,
                        enabled = true,
                        protocol = TrafficProtocolFilter.TCP,
                        destinationPortRange = "9000",
                        networkPreference = AppNetworkPreference.CELLULAR_PREFERRED,
                        priority = TrafficPriority.HIGH
                    )
                )
            )
        )
        val wifiCandidate = ManagedUpstreamCandidate(
            detected = DetectedNetwork(
                networkId = "wifi-1",
                networkType = NetworkType.WIFI,
                connectionState = ConnectionState.CONNECTED,
                hasInternetCapability = true,
                isInternetValidated = true,
                isDefaultNetwork = true
            ),
            tcpBinder = {},
            udpBinder = {}
        )
        val cellCandidate = ManagedUpstreamCandidate(
            detected = DetectedNetwork(
                networkId = "cell-1",
                networkType = NetworkType.MOBILE,
                connectionState = ConnectionState.CONNECTED,
                hasInternetCapability = true,
                isInternetValidated = true,
                isDefaultNetwork = false
            ),
            tcpBinder = {},
            udpBinder = {}
        )
        val manager = ConnectionManager(
            candidateSource = { listOf(wifiCandidate, cellCandidate) },
            preferencesProvider = { prefs }
        )

        val eval = manager.evaluateFlow(
            TrafficFlowDescriptor(true, false, byteArrayOf(1, 2, 3, 4), 9000, "com.example.test")
        )
        assertEquals("cell-rule", eval.matchedRule?.id)
        assertEquals(AppNetworkPreference.CELLULAR_PREFERRED, eval.networkPreference)

        val firstBinding = manager.allocateForNewConnection(eval.networkPreference, "com.example.test", eval.priority)
        assertEquals("cell-1", firstBinding?.networkId)

        // Updating rule to prefer Wi-Fi applies to subsequent flows without mutating firstBinding.
        prefs = prefs.copy(
            trafficRulesConfig = TrafficRulesConfig(
                rules = listOf(
                    TrafficRule(
                        id = "wifi-rule",
                        name = "Force Wi-Fi",
                        order = 0,
                        enabled = true,
                        protocol = TrafficProtocolFilter.TCP,
                        destinationPortRange = "9000",
                        networkPreference = AppNetworkPreference.WIFI_PREFERRED,
                        priority = TrafficPriority.CRITICAL
                    )
                )
            )
        )
        val secondEval = manager.evaluateFlow(
            TrafficFlowDescriptor(true, false, byteArrayOf(1, 2, 3, 4), 9000, "com.example.test")
        )
        val secondBinding = manager.allocateForNewConnection(
            secondEval.networkPreference,
            "com.example.test",
            secondEval.priority
        )
        assertEquals("cell-1", firstBinding?.networkId)
        assertEquals("wifi-1", secondBinding?.networkId)
    }

    @Test
    fun forwardingEngine_listsActiveUdpSessionAndClosesSafelyIntoHistory() {
        val history = ConnectionHistoryTracker()
        val metrics = VpnMetricsTracker()
        val fakeSink = object : EnginePacketSink {
            override fun writePacket(packet: ByteArray, length: Int): Boolean = true
        }
        val fakeProtector = object : SocketProtector {
            override fun protect(socket: Socket): Boolean = true
            override fun protect(socket: DatagramSocket): Boolean = true
        }
        val upstreamBinding = UpstreamBinding(
            summary = com.nextgenfix.netmergepro.model.UpstreamNetworkSummary(
                networkId = "wifi-1",
                networkType = NetworkType.WIFI,
                interfaceName = "wlan0",
                ipv4DnsServers = listOf("8.8.8.8"),
                isValidated = true,
                isDefaultNetwork = true
            ),
            tcpBinder = {},
            udpBinder = {}
        )
        val ruleEngine = TrafficRuleEngine(
            TrafficRulesConfig(
                rules = listOf(
                    TrafficRule(
                        id = "udp-rule",
                        name = "Voice UDP",
                        order = 0,
                        protocol = TrafficProtocolFilter.UDP,
                        destinationPortRange = "5060",
                        priority = TrafficPriority.HIGH
                    )
                )
            )
        )
        val provider = object : UpstreamNetworkProvider {
            override fun currentUpstream(): UpstreamBinding = upstreamBinding
            override fun evaluateFlow(flow: TrafficFlowDescriptor) = ruleEngine.evaluate(flow)
        }
        val sentBytes = AtomicInteger(0)
        val fakeUdpSocket = object : DatagramSocket(null as java.net.SocketAddress?) {
            private val closedFlag = AtomicBoolean(false)
            override fun send(p: DatagramPacket) {
                sentBytes.addAndGet(p.length)
            }
            override fun receive(p: DatagramPacket) {
                while (!closedFlag.get()) {
                    try {
                        Thread.sleep(20L)
                    } catch (_: InterruptedException) {
                        throw java.io.IOException("interrupted")
                    }
                }
                throw java.io.IOException("socket closed")
            }
            override fun close() {
                closedFlag.set(true)
            }
            override fun isClosed(): Boolean = closedFlag.get()
            override fun isConnected(): Boolean = false
        }

        val engine = VpnForwardingEngine(
            tunInput = ByteArrayInputStream(ByteArray(0)),
            packetSink = fakeSink,
            socketProtector = fakeProtector,
            upstreamProvider = provider,
            metricsTracker = metrics,
            udpSocketFactory = { fakeUdpSocket },
            historyTracker = history
        )

        val pkt = PacketCodec.buildIpv4UdpPacket(
            srcIp = byteArrayOf(10, 89, 0, 2),
            srcPort = 45000,
            dstIp = byteArrayOf(198.toByte(), 51, 100, 10),
            dstPort = 5060,
            payload = byteArrayOf(1, 2, 3, 4, 5),
            identification = 7
        )!!
        engine.processRawPacket(pkt, pkt.size)

        val active = engine.activeConnections()
        assertEquals(1, active.size)
        val session = active.first()
        assertEquals("UDP", session.protocol)
        assertEquals("198.51.100.10:5060", session.remoteEndpoint)
        assertEquals(TrafficPriority.HIGH, session.priority)
        assertEquals("Voice UDP", session.appliedRuleName)
        assertEquals(5L, session.bytesSent)

        assertTrue(engine.closeSessionById(session.sessionId))
        assertTrue(engine.activeConnections().isEmpty())

        val recorded = history.snapshot()
        assertEquals(1, recorded.size)
        assertEquals(ConnectionResult.CLOSED_BY_USER, recorded.first().result)
        assertEquals("Voice UDP", recorded.first().appliedRuleName)
        assertEquals(5L, recorded.first().bytesSent)

        engine.stop()
    }
}

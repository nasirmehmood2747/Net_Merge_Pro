package com.nextgenfix.netmergepro

import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import com.nextgenfix.netmergepro.analytics.UsageAnalyticsTracker
import com.nextgenfix.netmergepro.model.AppNetworkPreference
import com.nextgenfix.netmergepro.model.ConnectionState
import com.nextgenfix.netmergepro.model.DetectedNetwork
import com.nextgenfix.netmergepro.model.FailoverEvent
import com.nextgenfix.netmergepro.model.FailoverSensitivity
import com.nextgenfix.netmergepro.model.NetMergePreferences
import com.nextgenfix.netmergepro.model.NetworkHealthState
import com.nextgenfix.netmergepro.model.NetworkType
import com.nextgenfix.netmergepro.model.SchedulingMode
import com.nextgenfix.netmergepro.model.UpstreamNetworkSummary
import com.nextgenfix.netmergepro.model.VpnEngineMetrics
import com.nextgenfix.netmergepro.networking.ConnectionManager
import com.nextgenfix.netmergepro.networking.ManagedUpstreamCandidate
import com.nextgenfix.netmergepro.networking.NetworkHealthMonitor
import com.nextgenfix.netmergepro.service.NetMergeTileService
import com.nextgenfix.netmergepro.service.NetworkVpnService
import com.nextgenfix.netmergepro.vpn.engine.DnsPacketHelper
import com.nextgenfix.netmergepro.vpn.engine.EnginePacketSink
import com.nextgenfix.netmergepro.vpn.engine.Ipv4Address
import com.nextgenfix.netmergepro.vpn.engine.PacketCodec
import com.nextgenfix.netmergepro.vpn.engine.PacketParseResult
import com.nextgenfix.netmergepro.vpn.engine.SocketProtector
import com.nextgenfix.netmergepro.vpn.engine.TcpFlags
import com.nextgenfix.netmergepro.vpn.engine.TcpForwarder
import com.nextgenfix.netmergepro.vpn.engine.UdpForwarder
import com.nextgenfix.netmergepro.vpn.engine.UpstreamBinding
import com.nextgenfix.netmergepro.vpn.engine.UpstreamNetworkProvider
import com.nextgenfix.netmergepro.vpn.engine.VpnLog
import com.nextgenfix.netmergepro.vpn.engine.VpnMetricsTracker
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Phase 10 stabilization & regression tests:
 * - Real-device Wi-Fi (158/wlan0) -> Cellular (147/rmnet16) transition with historical DNS rewrite
 * - Unified preferredUpstreamTypeProvider across currentUpstream(), allocateForNewConnection(), orderedEligibleNetworkIds()
 * - Dynamic fallbackDnsProvider updates without recreating ConnectionManager
 * - FailoverSensitivity thresholds (FAST / BALANCED / CONSERVATIVE)
 * - UsageAnalyticsTracker retention pruning and newest-first failover deduplication past 50 events
 * - UdpForwarder.reapExpired() DNS timeout accounting without double-counting
 * - UdpForwarder failed TUN write does not count delivered bytes or DNS responses
 * - TcpForwarder out-of-order FIN and backwards ACK safety
 * - TcpForwarder failed TUN write does not advance serverSeq or count delivered bytes
 * - Manifest security invariants (NetworkVpnService unexported, TileService permission-guarded)
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase10StabilizationTest {

    private val clientIp = byteArrayOf(10, 89, 0, 2)
    private val loopbackIp = byteArrayOf(127, 0, 0, 1)

    @Before
    fun setUp() {
        VpnLog.testSink = null
    }

    @After
    fun tearDown() {
        VpnLog.testSink = null
    }

    @Test
    fun wifiToCellularTransition_rewritesBothPrivateRouterAndPublicWifiDns() {
        val wifi = DetectedNetwork(
            networkId = "158",
            networkType = NetworkType.WIFI,
            connectionState = ConnectionState.CONNECTED,
            interfaceName = "wlan0",
            isAvailable = true,
            hasInternetCapability = true,
            isInternetValidated = true,
            isDefaultNetwork = true,
            dnsServers = listOf("192.168.0.1", "203.0.113.5")
        )
        val cellular = DetectedNetwork(
            networkId = "147",
            networkType = NetworkType.MOBILE,
            connectionState = ConnectionState.CONNECTED,
            interfaceName = "rmnet16",
            isAvailable = true,
            hasInternetCapability = true,
            isInternetValidated = true,
            isDefaultNetwork = false,
            dnsServers = listOf("172.20.10.2")
        )

        var active = listOf(wifi, cellular)
        val manager = ConnectionManager(
            candidateSource = {
                active.map { ManagedUpstreamCandidate(it, tcpBinder = {}, udpBinder = {}) }
            },
            preferencesProvider = {
                NetMergePreferences(schedulingMode = SchedulingMode.WIFI_FIRST)
            }
        )

        // Initially Wi-Fi is active; records historical Wi-Fi DNS servers (both private and public ISP).
        val initial = manager.currentUpstream()
        assertNotNull(initial)
        assertEquals("158", initial!!.networkId)

        // Now Wi-Fi disconnects completely (no longer in active candidates).
        active = listOf(cellular.copy(isDefaultNetwork = true))
        manager.onNetworkLost("158", closedSessions = 0)

        val switched = manager.currentUpstream()
        assertNotNull(switched)
        assertEquals("147", switched!!.networkId)

        // Cached TUN DNS queries targeting either old Wi-Fi router (192.168.0.1) or old public ISP DNS (203.0.113.5)
        // must both be rewritten to Cellular's DNS (172.20.10.2).
        val rewrittenPrivate = ConnectionManager.resolveDnsTargetForBinding(
            Ipv4Address.parse("192.168.0.1")!!,
            switched
        )
        val rewrittenPublic = ConnectionManager.resolveDnsTargetForBinding(
            Ipv4Address.parse("203.0.113.5")!!,
            switched
        )
        assertEquals("172.20.10.2", Ipv4Address.format(rewrittenPrivate))
        assertEquals("172.20.10.2", Ipv4Address.format(rewrittenPublic))
    }

    @Test
    fun wifiToCellularWithEmptyIpv4Dns_rewritesStaleWifiDnsToFallbackDns() {
        val wifi = DetectedNetwork(
            networkId = "158",
            networkType = NetworkType.WIFI,
            connectionState = ConnectionState.CONNECTED,
            interfaceName = "wlan0",
            isAvailable = true,
            hasInternetCapability = true,
            isInternetValidated = true,
            isDefaultNetwork = true,
            dnsServers = listOf("192.168.0.1")
        )
        val cellularNoIpv4Dns = DetectedNetwork(
            networkId = "147",
            networkType = NetworkType.MOBILE,
            connectionState = ConnectionState.CONNECTED,
            interfaceName = "rmnet16",
            isAvailable = true,
            hasInternetCapability = true,
            isInternetValidated = true,
            isDefaultNetwork = true,
            dnsServers = listOf("2001:4860:4860::8888") // IPv6 only
        )

        var active = listOf(wifi)
        var customFallback = listOf("9.9.9.9", "1.1.1.1")
        val manager = ConnectionManager(
            candidateSource = {
                active.map { ManagedUpstreamCandidate(it, tcpBinder = {}, udpBinder = {}) }
            },
            preferencesProvider = { NetMergePreferences() },
            fallbackDnsProvider = { customFallback }
        )

        assertEquals("158", manager.currentUpstream()?.networkId)

        active = listOf(cellularNoIpv4Dns)
        manager.onNetworkLost("158")

        val binding1 = manager.currentUpstream()!!
        assertEquals("147", binding1.networkId)
        assertTrue(binding1.summary.usingFallbackDns)
        assertEquals(
            "9.9.9.9",
            Ipv4Address.format(
                ConnectionManager.resolveDnsTargetForBinding(Ipv4Address.parse("192.168.0.1")!!, binding1)
            )
        )

        // Updating dynamic fallback DNS applies to subsequent bindings without recreating ConnectionManager.
        customFallback = listOf("1.1.1.1", "8.8.8.8")
        val binding2 = manager.currentUpstream()!!
        assertEquals(listOf("1.1.1.1", "8.8.8.8"), binding2.summary.ipv4DnsServers)
        assertEquals(
            "1.1.1.1",
            Ipv4Address.format(
                ConnectionManager.resolveDnsTargetForBinding(Ipv4Address.parse("192.168.0.1")!!, binding2)
            )
        )
    }

    @Test
    fun preferredUpstreamTypeProvider_isConsistentAndFallsBackWhenUnavailable() {
        val wifi = DetectedNetwork(
            networkId = "wifi-1",
            networkType = NetworkType.WIFI,
            connectionState = ConnectionState.CONNECTED,
            interfaceName = "wlan0",
            isAvailable = true,
            hasInternetCapability = true,
            isInternetValidated = true,
            isDefaultNetwork = true
        )
        val mobile = DetectedNetwork(
            networkId = "mob-1",
            networkType = NetworkType.MOBILE,
            connectionState = ConnectionState.CONNECTED,
            interfaceName = "rmnet0",
            isAvailable = true,
            hasInternetCapability = true,
            isInternetValidated = true,
            isDefaultNetwork = false
        )

        var preferredType: NetworkType? = NetworkType.MOBILE
        var candidates = listOf(wifi, mobile)
        val manager = ConnectionManager(
            candidateSource = { candidates.map { ManagedUpstreamCandidate(it, {}, {}) } },
            preferencesProvider = { NetMergePreferences(schedulingMode = SchedulingMode.WIFI_FIRST) },
            preferredUpstreamTypeProvider = { preferredType }
        )

        assertEquals("mob-1", manager.currentUpstream()?.networkId)
        assertEquals("mob-1", manager.allocateForNewConnection(AppNetworkPreference.AUTO, "com.example.app")?.networkId)
        assertEquals(listOf("mob-1", "wifi-1"), manager.orderedEligibleNetworkIds())

        // Mark preferred cellular unavailable -> gracefully falls back to Wi-Fi.
        candidates = listOf(wifi)
        manager.onNetworkLost("mob-1")
        assertEquals("wifi-1", manager.currentUpstream()?.networkId)
        assertEquals("wifi-1", manager.allocateForNewConnection(AppNetworkPreference.AUTO, "com.example.app")?.networkId)
        assertEquals(listOf("wifi-1"), manager.orderedEligibleNetworkIds())
    }

    @Test
    fun failoverSensitivity_adjustsHealthMonitorThresholds() {
        fun tripsAfterFailures(sensitivity: FailoverSensitivity): Int {
            val monitor = NetworkHealthMonitor(clockMs = { 10_000L })
            monitor.updateSensitivity(sensitivity)
            val net = DetectedNetwork(
                networkId = "wifi-1",
                networkType = NetworkType.WIFI,
                connectionState = ConnectionState.CONNECTED,
                interfaceName = "wlan0",
                isAvailable = true,
                hasInternetCapability = true,
                isInternetValidated = true,
                isDefaultNetwork = true
            )
            monitor.onNetworkCapabilitiesUpdated(net)
            for (i in 1..10) {
                monitor.recordConnectFailure("wifi-1", NetworkType.WIFI, "timeout")
                if (!monitor.isHealthy("wifi-1")) return i
            }
            return -1
        }

        assertEquals(2, tripsAfterFailures(FailoverSensitivity.FAST))
        assertEquals(3, tripsAfterFailures(FailoverSensitivity.BALANCED))
        assertEquals(5, tripsAfterFailures(FailoverSensitivity.CONSERVATIVE))
    }

    @Test
    fun analyticsTracker_prunesByRetentionDaysAndDeduplicatesNewestFirstFailovers() {
        val msPerDay = 86_400_000L
        val now = AtomicLong(100L * msPerDay)
        val tracker = UsageAnalyticsTracker(clockMs = { now.get() })
        tracker.setRetentionDays(7)

        val oldTime = now.get() - 8L * msPerDay
        val recentTime = now.get() - 2L * msPerDay
        val seedSnap = com.nextgenfix.netmergepro.model.UsageAnalyticsSnapshot(
            hourlyBuckets = listOf(
                com.nextgenfix.netmergepro.model.HourlyUsageBucket(oldTime, NetworkType.WIFI, bytesReceived = 500L),
                com.nextgenfix.netmergepro.model.HourlyUsageBucket(recentTime, NetworkType.MOBILE, bytesReceived = 900L)
            ),
            sessions = listOf(
                com.nextgenfix.netmergepro.model.SessionAnalyticsRecord("old-s", oldTime, oldTime + 1000L, 1000L),
                com.nextgenfix.netmergepro.model.SessionAnalyticsRecord("new-s", recentTime, recentTime + 1000L, 1000L)
            )
        )
        tracker.seed(seedSnap)
        assertEquals(1, tracker.snapshot.value.hourlyBuckets.size)
        assertEquals(NetworkType.MOBILE, tracker.snapshot.value.hourlyBuckets.first().networkType)
        assertEquals(1, tracker.snapshot.value.sessions.size)
        assertEquals("new-s", tracker.snapshot.value.sessions.first().sessionId)

        // Feed 50-element newest-first failover list twice, then slide window by adding a newer event.
        val initialEvents = (50 downTo 1).map { i ->
            FailoverEvent(
                timestampEpochMs = now.get() - (100 - i) * 1000L,
                networkId = "wifi-1",
                networkType = NetworkType.WIFI,
                fromState = NetworkHealthState.HEALTHY,
                toState = NetworkHealthState.UNHEALTHY,
                reason = "ev-$i"
            )
        }
        tracker.onMetricsSnapshot(VpnEngineMetrics(failoverEvents = initialEvents))
        val afterFirst = tracker.snapshot.value.reliabilityByType.first { it.networkType == NetworkType.WIFI }.failoverEvents
        assertEquals(50L, afterFirst)

        // Re-emitting same 50 events must not double-count.
        tracker.onMetricsSnapshot(VpnEngineMetrics(failoverEvents = initialEvents))
        assertEquals(50L, tracker.snapshot.value.reliabilityByType.first { it.networkType == NetworkType.WIFI }.failoverEvents)

        // Slide ring buffer (still size 50!) with 1 new MOBILE event at index 0.
        val slidEvents = listOf(
            FailoverEvent(
                timestampEpochMs = now.get() + 5000L,
                networkId = "mob-1",
                networkType = NetworkType.MOBILE,
                fromState = NetworkHealthState.HEALTHY,
                toState = NetworkHealthState.UNHEALTHY,
                reason = "ev-51"
            )
        ) + initialEvents.dropLast(1)
        tracker.onMetricsSnapshot(VpnEngineMetrics(failoverEvents = slidEvents))
        assertEquals(50L, tracker.snapshot.value.reliabilityByType.first { it.networkType == NetworkType.WIFI }.failoverEvents)
        assertEquals(1L, tracker.snapshot.value.reliabilityByType.first { it.networkType == NetworkType.MOBILE }.failoverEvents)
    }

    @Test
    fun udpReapExpired_recordsDnsTimeoutOnceWithoutDoubleCounting() {
        val fakeClock = AtomicLong(1_000L)
        val dnsTimeoutsOnProvider = AtomicInteger(0)
        val metrics = VpnMetricsTracker()

        // Use a local silent UDP socket so receiveLoop never gets a reply.
        val silentServer = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        val forwarder = UdpForwarder(
            packetSink = object : EnginePacketSink {
                override fun writePacket(packet: ByteArray, length: Int): Boolean = true
            },
            socketProtector = object : SocketProtector {
                override fun protect(socket: Socket): Boolean = true
                override fun protect(socket: DatagramSocket): Boolean = true
            },
            upstreamProvider = object : UpstreamNetworkProvider {
                override fun currentUpstream() = UpstreamBinding(
                    summary = UpstreamNetworkSummary("net-1", NetworkType.MOBILE, "rmnet16"),
                    tcpBinder = {},
                    udpBinder = {}
                )

                override fun onDnsTimeout(networkId: String) {
                    dnsTimeoutsOnProvider.incrementAndGet()
                }
            },
            metrics = metrics,
            dnsIdleTimeoutMs = 5_000L,
            clockMs = { fakeClock.get() },
            dnsPortPredicate = { it == silentServer.localPort }
        )

        val dnsQuery = DnsPacketHelper.buildDiagnosticDnsQuery(transactionId = 0x4321)
        val packet = PacketCodec.buildIpv4UdpPacket(
            srcIp = clientIp,
            srcPort = 51001,
            dstIp = loopbackIp,
            dstPort = silentServer.localPort,
            payload = dnsQuery
        )!!
        val parsed = PacketCodec.classifyAndParse(packet, packet.size) as PacketParseResult.Ipv4
        val udp = PacketCodec.parseUdp(parsed.packet)!!

        forwarder.handlePacket(parsed.packet, udp)
        assertEquals(1, forwarder.activeSessionCount())

        // Advance past dnsIdleTimeoutMs and invoke reapExpired() twice.
        fakeClock.set(7_000L)
        forwarder.reapExpired()
        forwarder.reapExpired()
        Thread.sleep(100L)

        assertEquals(0, forwarder.activeSessionCount())
        assertEquals(1L, metrics.snapshot().dnsTimeouts)
        assertEquals(1, dnsTimeoutsOnProvider.get())

        forwarder.closeAll()
        silentServer.close()
    }

    @Test
    fun udpFailedTunWrite_doesNotCountDeliveredBytesOrDnsResponses() {
        val server = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        val serverThread = Thread {
            val buf = ByteArray(512)
            val req = DatagramPacket(buf, buf.size)
            try {
                server.receive(req)
                val resp = req.data.copyOfRange(req.offset, req.offset + req.length)
                resp[2] = (resp[2].toInt() or 0x80).toByte() // QR = response
                server.send(DatagramPacket(resp, resp.size, req.address, req.port))
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; start() }

        val dropLatch = CountDownLatch(1)
        val metrics = VpnMetricsTracker()
        val providerResponses = AtomicInteger(0)
        val providerBytes = AtomicInteger(0)

        val forwarder = UdpForwarder(
            packetSink = object : EnginePacketSink {
                override fun writePacket(packet: ByteArray, length: Int): Boolean {
                    dropLatch.countDown()
                    return false // simulate TUN write failure
                }
            },
            socketProtector = object : SocketProtector {
                override fun protect(socket: Socket): Boolean = true
                override fun protect(socket: DatagramSocket): Boolean = true
            },
            upstreamProvider = object : UpstreamNetworkProvider {
                override fun currentUpstream() = UpstreamBinding(
                    summary = UpstreamNetworkSummary("net-1", NetworkType.WIFI, "wlan0"),
                    tcpBinder = {},
                    udpBinder = {}
                )

                override fun onResponseReceived(networkId: String) {
                    providerResponses.incrementAndGet()
                }

                override fun onNetworkBytesReceived(networkId: String, byteCount: Int) {
                    providerBytes.addAndGet(byteCount)
                }
            },
            metrics = metrics,
            dnsPortPredicate = { it == server.localPort }
        )

        val dnsQuery = DnsPacketHelper.buildDiagnosticDnsQuery(transactionId = 0x1122)
        val packet = PacketCodec.buildIpv4UdpPacket(
            srcIp = clientIp,
            srcPort = 51002,
            dstIp = loopbackIp,
            dstPort = server.localPort,
            payload = dnsQuery
        )!!
        val parsed = PacketCodec.classifyAndParse(packet, packet.size) as PacketParseResult.Ipv4
        val udp = PacketCodec.parseUdp(parsed.packet)!!

        forwarder.handlePacket(parsed.packet, udp)
        assertTrue(dropLatch.await(3, TimeUnit.SECONDS))
        Thread.sleep(100L)

        val snap = metrics.snapshot()
        assertEquals(0L, snap.dnsResponsesReceived)
        assertEquals(0L, snap.upstreamResponsesReceived)
        assertEquals(0, providerResponses.get())
        assertEquals(0, providerBytes.get())
        assertTrue(snap.packetsDropped >= 1L)

        forwarder.closeAll()
        server.close()
        serverThread.join(1000L)
    }

    @Test
    fun tcpForwarder_ignoresBackwardsAckAndOutOfOrderFin() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val receivedBytes = ByteArrayOutputStream()
        val serverFinished = CountDownLatch(1)
        val serverThread = Thread {
            try {
                server.accept().use { s ->
                    val input = s.getInputStream()
                    val buf = ByteArray(256)
                    val n = input.read(buf)
                    if (n > 0) receivedBytes.write(buf, 0, n)
                    // Echo data back so client receives payload and handshake proceeds.
                    s.getOutputStream().write("reply".toByteArray())
                    s.getOutputStream().flush()
                    Thread.sleep(200L)
                    serverFinished.countDown()
                }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; start() }

        val synAckLatch = CountDownLatch(1)
        val serverSeqRef = AtomicLong(0L)
        val acksReceived = CopyOnWriteArrayList<Long>()
        val metrics = VpnMetricsTracker()

        val forwarder = TcpForwarder(
            packetSink = object : EnginePacketSink {
                override fun writePacket(packet: ByteArray, length: Int): Boolean {
                    val parsed = PacketCodec.classifyAndParse(packet, length) as? PacketParseResult.Ipv4 ?: return true
                    val tcp = PacketCodec.parseTcp(parsed.packet) ?: return true
                    if (tcp.isSyn && tcp.isAck) {
                        serverSeqRef.set(tcp.sequenceNumber)
                        synAckLatch.countDown()
                    } else if (tcp.isAck) {
                        acksReceived.add(tcp.acknowledgmentNumber)
                    }
                    return true
                }
            },
            socketProtector = object : SocketProtector {
                override fun protect(socket: Socket): Boolean = true
                override fun protect(socket: DatagramSocket): Boolean = true
            },
            upstreamProvider = object : UpstreamNetworkProvider {
                override fun currentUpstream() = UpstreamBinding(
                    summary = UpstreamNetworkSummary("net-1", NetworkType.WIFI, "wlan0"),
                    tcpBinder = {},
                    udpBinder = {}
                )
            },
            metrics = metrics
        )

        fun sendTcp(seq: Long, ack: Long, flags: Int, payload: ByteArray = ByteArray(0)) {
            val raw = PacketCodec.buildIpv4TcpPacket(
                srcIp = clientIp,
                srcPort = 52001,
                dstIp = loopbackIp,
                dstPort = server.localPort,
                sequenceNumber = seq,
                acknowledgmentNumber = ack,
                flags = flags,
                payload = payload,
                mssOption = if ((flags and TcpFlags.SYN) != 0) 1460 else null
            )!!
            val parsed = PacketCodec.classifyAndParse(raw, raw.size) as PacketParseResult.Ipv4
            val tcp = PacketCodec.parseTcp(parsed.packet)!!
            forwarder.handlePacket(parsed.packet, tcp)
        }

        // 1. Handshake
        sendTcp(seq = 100L, ack = 0L, flags = TcpFlags.SYN)
        assertTrue(synAckLatch.await(3, TimeUnit.SECONDS))
        val initialServerSeq = serverSeqRef.get()
        sendTcp(seq = 101L, ack = initialServerSeq + 1L, flags = TcpFlags.ACK)

        // 2. Out-of-order FIN at seq=110 (expected 101) MUST NOT advance clientNextSeq or shut down output.
        sendTcp(seq = 110L, ack = initialServerSeq + 1L, flags = TcpFlags.FIN or TcpFlags.ACK)
        // 3. Backwards ACK (older than serverAcked) must not break active session.
        sendTcp(seq = 101L, ack = initialServerSeq - 50L, flags = TcpFlags.ACK)

        // 4. Send valid data at seq=101 — upstream must still be open to receive it.
        val payload = "hi".toByteArray()
        sendTcp(seq = 101L, ack = initialServerSeq + 1L, flags = TcpFlags.PSH or TcpFlags.ACK, payload = payload)

        assertTrue(serverFinished.await(3, TimeUnit.SECONDS))
        assertEquals("hi", receivedBytes.toString(Charsets.UTF_8.name()))
        // Verify the out-of-order FIN did not advance ackNum past 101; only valid payload advanced it to 103.
        assertTrue(acksReceived.contains(101L))
        assertTrue(acksReceived.contains(103L))
        assertFalse(acksReceived.contains(111L))

        forwarder.closeAll()
        server.close()
        serverThread.join(1000L)
    }

    @Test
    fun tcpFailedTunWrite_doesNotCountDeliveredBytes() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val serverThread = Thread {
            try {
                server.accept().use { s ->
                    s.getOutputStream().write("downstream-bytes".toByteArray())
                    s.getOutputStream().flush()
                    Thread.sleep(150L)
                }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; start() }

        val rstLatch = CountDownLatch(1)
        val synAckLatch = CountDownLatch(1)
        val metrics = VpnMetricsTracker()
        val providerBytes = AtomicInteger(0)

        val forwarder = TcpForwarder(
            packetSink = object : EnginePacketSink {
                override fun writePacket(packet: ByteArray, length: Int): Boolean {
                    val parsed = PacketCodec.classifyAndParse(packet, length) as? PacketParseResult.Ipv4 ?: return false
                    val tcp = PacketCodec.parseTcp(parsed.packet) ?: return false
                    if (tcp.isSyn && tcp.isAck) {
                        synAckLatch.countDown()
                        return true
                    }
                    if (tcp.payloadLength > 0) {
                        return false // fail downstream data write
                    }
                    if (tcp.isRst) {
                        rstLatch.countDown()
                    }
                    return true
                }
            },
            socketProtector = object : SocketProtector {
                override fun protect(socket: Socket): Boolean = true
                override fun protect(socket: DatagramSocket): Boolean = true
            },
            upstreamProvider = object : UpstreamNetworkProvider {
                override fun currentUpstream() = UpstreamBinding(
                    summary = UpstreamNetworkSummary("net-1", NetworkType.WIFI, "wlan0"),
                    tcpBinder = {},
                    udpBinder = {}
                )

                override fun onNetworkBytesReceived(networkId: String, byteCount: Int) {
                    providerBytes.addAndGet(byteCount)
                }
            },
            metrics = metrics
        )

        val synRaw = PacketCodec.buildIpv4TcpPacket(
            clientIp, 52002, loopbackIp, server.localPort, 200L, 0L, TcpFlags.SYN, mssOption = 1460
        )!!
        val parsedSyn = PacketCodec.classifyAndParse(synRaw, synRaw.size) as PacketParseResult.Ipv4
        forwarder.handlePacket(parsedSyn.packet, PacketCodec.parseTcp(parsedSyn.packet)!!)

        assertTrue(synAckLatch.await(3, TimeUnit.SECONDS))
        assertTrue(rstLatch.await(3, TimeUnit.SECONDS))

        assertEquals(0, providerBytes.get())
        assertEquals(0L, metrics.snapshot().upstreamResponsesReceived)
        assertTrue(metrics.snapshot().packetsDropped >= 1L)

        forwarder.closeAll()
        server.close()
        serverThread.join(1000L)
    }

    @Test
    fun manifestSecurityInvariants_holdForVpnAndTileServices() {
        val ctx = ApplicationProvider.getApplicationContext<NetMergeProApplication>()
        val pm = ctx.packageManager
        val pkgInfo = pm.getPackageInfo(ctx.packageName, PackageManager.GET_SERVICES)
        val services = pkgInfo.services.orEmpty().associateBy { it.name }

        val vpnService = services[NetworkVpnService::class.java.name]
        assertNotNull(vpnService)
        assertFalse("NetworkVpnService must not be exported", vpnService!!.exported)
        assertEquals("android.permission.BIND_VPN_SERVICE", vpnService.permission)

        val tileService = services[NetMergeTileService::class.java.name]
        assertNotNull(tileService)
        assertTrue("NetMergeTileService must be exported for Quick Settings", tileService!!.exported)
        assertEquals("android.permission.BIND_QUICK_SETTINGS_TILE", tileService.permission)
    }
}

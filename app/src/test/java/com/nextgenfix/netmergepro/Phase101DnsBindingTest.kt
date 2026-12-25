package com.nextgenfix.netmergepro

import com.nextgenfix.netmergepro.model.AppNetworkPreference
import com.nextgenfix.netmergepro.model.ConnectionState
import com.nextgenfix.netmergepro.model.DetectedNetwork
import com.nextgenfix.netmergepro.model.NetMergePreferences
import com.nextgenfix.netmergepro.model.NetworkHealthState
import com.nextgenfix.netmergepro.model.NetworkType
import com.nextgenfix.netmergepro.model.SchedulingMode
import com.nextgenfix.netmergepro.model.TrafficPriority
import com.nextgenfix.netmergepro.model.UpstreamNetworkSummary
import com.nextgenfix.netmergepro.networking.ConnectionManager
import com.nextgenfix.netmergepro.networking.ManagedUpstreamCandidate
import com.nextgenfix.netmergepro.networking.NetworkHealthMonitor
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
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

/**
 * Phase 10.1 regression tests for real-device December 24 Logcat findings:
 * - ENONET during UDP/TCP socket binding retries on an alternate eligible network
 * - Network disappearing between selection and bind marks it UNHEALTHY immediately
 * - DNS server replacement after Wi-Fi (235/wlan0/192.168.0.1) loss to Cellular
 * - Cellular-only IPv6 DNS honest IPv4 fallback
 * - Wi-Fi recovery restores Wi-Fi without disrupting active sessions or health state
 * - DNS TX ID validation drops mismatched replies and retry deduplication avoids inflating dnsQ
 * - Single transient DNS timeout does not flip HEALTHY -> DEGRADED; reapExpired cleans up cleanly
 * - TCP port 853 treated as ordinary TCP (no rewrite, no health-score poisoning on private-IP probe)
 * - Stable upstream ordering under BALANCED round-robin scheduling
 */
class Phase101DnsBindingTest {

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

    private fun wifiNet(
        id: String = "235",
        dns: List<String> = listOf("192.168.0.1"),
        isDefault: Boolean = true
    ) = DetectedNetwork(
        networkId = id,
        networkType = NetworkType.WIFI,
        connectionState = ConnectionState.CONNECTED,
        interfaceName = "wlan0",
        isAvailable = true,
        hasInternetCapability = true,
        isInternetValidated = true,
        isDefaultNetwork = isDefault,
        dnsServers = dns
    )

    private fun cellularNet(
        id: String = "147",
        dns: List<String> = listOf("172.20.10.2"),
        isDefault: Boolean = false
    ) = DetectedNetwork(
        networkId = id,
        networkType = NetworkType.MOBILE,
        connectionState = ConnectionState.CONNECTED,
        interfaceName = "rmnet16",
        isAvailable = true,
        hasInternetCapability = true,
        isInternetValidated = true,
        isDefaultNetwork = isDefault,
        dnsServers = dns
    )

    @Test
    fun udpBindEnonet_retriesOnAlternateHealthyNetworkAndRewritesDns() {
        val dnsServer = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        val replyLatch = CountDownLatch(1)
        val serverThread = Thread {
            val buf = ByteArray(512)
            val req = DatagramPacket(buf, buf.size)
            try {
                dnsServer.receive(req)
                val resp = req.data.copyOfRange(req.offset, req.offset + req.length)
                resp[2] = (resp[2].toInt() or 0x80).toByte()
                dnsServer.send(DatagramPacket(resp, resp.size, req.address, req.port))
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; start() }

        val wifi = wifiNet(id = "235", dns = listOf("192.168.0.1"))
        val cellular = cellularNet(id = "147", dns = listOf("127.0.0.1"))
        val manager = ConnectionManager(
            candidateSource = {
                listOf(
                    ManagedUpstreamCandidate(
                        detected = wifi,
                        tcpBinder = { throw IOException("Binding socket to network 235 failed: ENONET") },
                        udpBinder = { throw IOException("Binding socket to network 235 failed: ENONET") }
                    ),
                    ManagedUpstreamCandidate(
                        detected = cellular,
                        tcpBinder = {},
                        udpBinder = {}
                    )
                )
            },
            preferencesProvider = { NetMergePreferences(schedulingMode = SchedulingMode.WIFI_FIRST) }
        )

        val metrics = VpnMetricsTracker()
        val forwarder = UdpForwarder(
            packetSink = object : EnginePacketSink {
                override fun writePacket(packet: ByteArray, length: Int): Boolean {
                    replyLatch.countDown()
                    return true
                }
            },
            socketProtector = object : SocketProtector {
                override fun protect(socket: Socket) = true
                override fun protect(socket: DatagramSocket) = true
            },
            upstreamProvider = manager,
            metrics = metrics,
            dnsPortPredicate = { it == dnsServer.localPort }
        )

        // Query targets Wi-Fi router IP 192.168.0.1; ENONET on 235 must retry on 147 and rewrite to 127.0.0.1.
        val dnsQuery = DnsPacketHelper.buildDiagnosticDnsQuery(transactionId = 0x2468)
        val packet = PacketCodec.buildIpv4UdpPacket(
            srcIp = clientIp,
            srcPort = 54001,
            dstIp = Ipv4Address.parse("192.168.0.1")!!,
            dstPort = dnsServer.localPort,
            payload = dnsQuery
        )!!
        val parsed = PacketCodec.classifyAndParse(packet, packet.size) as PacketParseResult.Ipv4
        val udp = PacketCodec.parseUdp(parsed.packet)!!

        forwarder.handlePacket(parsed.packet, udp)

        assertTrue("Expected DNS reply after ENONET failover to cellular", replyLatch.await(3, TimeUnit.SECONDS))
        assertEquals(NetworkHealthState.UNHEALTHY, manager.healthMonitor.snapshot("235")?.state)
        assertEquals(1L, metrics.snapshot().bindFailures)
        assertEquals(1L, metrics.snapshot().dnsQueriesSent)
        assertEquals(1L, metrics.snapshot().dnsResponsesReceived)

        forwarder.closeAll()
        dnsServer.close()
        serverThread.join(1000L)
    }

    @Test
    fun networkLostBetweenSelectionAndBind_isExcludedAndMarkedUnhealthyImmediately() {
        val wifi = wifiNet(id = "235")
        val cellular = cellularNet(id = "147")
        val usableMap = mutableMapOf("235" to true, "147" to true)

        val manager = ConnectionManager(
            candidateSource = { listOf(ManagedUpstreamCandidate(wifi, {}, {}), ManagedUpstreamCandidate(cellular, {}, {})) },
            preferencesProvider = { NetMergePreferences(schedulingMode = SchedulingMode.WIFI_FIRST) },
            isNetworkStillUsable = { usableMap[it] == true }
        )

        assertEquals("235", manager.currentUpstream()?.networkId)

        // Simulate OS handle vanishing before bindSocket completes.
        usableMap["235"] = false
        assertEquals("147", manager.currentUpstream()?.networkId)

        // Explicit stale ENONET report marks 235 UNHEALTHY immediately (1 failure, not 3).
        manager.markNetworkUnavailable("235", "Binding socket to network 235 failed: ENONET")
        assertEquals(NetworkHealthState.UNHEALTHY, manager.healthMonitor.snapshot("235")?.state)
        assertFalse(manager.healthMonitor.isHealthy("235"))
    }

    @Test
    fun dnsReplacementAfterWifiLoss_andCellularIpv6OnlyFallback() {
        val wifi = wifiNet(id = "235", dns = listOf("192.168.0.1"))
        val cellularIpv6Only = cellularNet(id = "147", dns = listOf("2001:4860:4860::8888"), isDefault = true)

        var active = listOf(wifi)
        val manager = ConnectionManager(
            candidateSource = { active.map { ManagedUpstreamCandidate(it, {}, {}) } },
            preferencesProvider = { NetMergePreferences() },
            fallbackIpv4Dns = listOf("8.8.8.8", "1.1.1.1")
        )

        assertEquals("235", manager.currentUpstream()?.networkId)

        active = listOf(cellularIpv6Only)
        manager.onNetworkLost("235")

        val binding = manager.currentUpstream()!!
        assertEquals("147", binding.networkId)
        assertTrue(binding.summary.usingFallbackDns)
        assertEquals(listOf("8.8.8.8", "1.1.1.1"), binding.summary.ipv4DnsServers)
        assertEquals(
            "8.8.8.8",
            Ipv4Address.format(
                ConnectionManager.resolveDnsTargetForBinding(Ipv4Address.parse("192.168.0.1")!!, binding)
            )
        )
    }

    @Test
    fun wifiRecovery_restoresOrderWithoutDisruptingHealthySessions() {
        val wifi = wifiNet(id = "235", isDefault = true)
        val cellular = cellularNet(id = "147", isDefault = false)
        var active = listOf(wifi, cellular)
        val unhealthyEvents = CopyOnWriteArrayList<String>()

        val manager = ConnectionManager(
            candidateSource = { active.map { ManagedUpstreamCandidate(it, {}, {}) } },
            preferencesProvider = { NetMergePreferences(schedulingMode = SchedulingMode.WIFI_FIRST) }
        )
        manager.healthMonitor.addUnhealthyListener { netId, _, _ -> unhealthyEvents.add(netId) }

        assertEquals(listOf("235", "147"), manager.orderedEligibleNetworkIds())

        // Wi-Fi drops -> Cellular takes over cleanly.
        active = listOf(cellular.copy(isDefaultNetwork = true))
        manager.onNetworkLost("235")
        assertEquals(listOf("147"), manager.orderedEligibleNetworkIds())
        assertEquals("147", manager.currentUpstream()?.networkId)

        // Wi-Fi recovers -> Cellular stays healthy; Wi-Fi returns to primary order.
        active = listOf(wifi, cellular)
        assertEquals(listOf("235", "147"), manager.orderedEligibleNetworkIds())
        assertTrue("Cellular must remain healthy during Wi-Fi recovery", manager.healthMonitor.isHealthy("147"))
        assertFalse("Cellular must not receive unhealthy event on Wi-Fi recovery", "147" in unhealthyEvents)
    }

    @Test
    fun dnsTxIdValidation_dropsMismatchAndDeduplicatesRetryQueryCount() {
        val server = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        val packetCount = AtomicInteger(0)
        val serverThread = Thread {
            val buf = ByteArray(512)
            val req = DatagramPacket(buf, buf.size)
            try {
                // First query arrives: send wrong TX ID first, then wait for retry.
                server.receive(req)
                packetCount.incrementAndGet()
                val wrong = req.data.copyOfRange(req.offset, req.offset + req.length)
                wrong[0] = 0x7F
                wrong[1] = 0x7F
                wrong[2] = (wrong[2].toInt() or 0x80).toByte()
                server.send(DatagramPacket(wrong, wrong.size, req.address, req.port))

                // Retry arrives: send matching TX ID.
                server.receive(req)
                packetCount.incrementAndGet()
                val ok = req.data.copyOfRange(req.offset, req.offset + req.length)
                ok[2] = (ok[2].toInt() or 0x80).toByte()
                server.send(DatagramPacket(ok, ok.size, req.address, req.port))
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; start() }

        val validReplyLatch = CountDownLatch(1)
        val metrics = VpnMetricsTracker()
        val forwarder = UdpForwarder(
            packetSink = object : EnginePacketSink {
                override fun writePacket(packet: ByteArray, length: Int): Boolean {
                    validReplyLatch.countDown()
                    return true
                }
            },
            socketProtector = object : SocketProtector {
                override fun protect(socket: Socket) = true
                override fun protect(socket: DatagramSocket) = true
            },
            upstreamProvider = object : UpstreamNetworkProvider {
                override fun currentUpstream() = UpstreamBinding(
                    summary = UpstreamNetworkSummary("235", NetworkType.WIFI, "wlan0"),
                    tcpBinder = {},
                    udpBinder = {}
                )
            },
            metrics = metrics,
            dnsPortPredicate = { it == server.localPort }
        )

        val query = DnsPacketHelper.buildDiagnosticDnsQuery(transactionId = 0x3344)
        val pkt = PacketCodec.buildIpv4UdpPacket(clientIp, 54002, loopbackIp, server.localPort, query)!!
        val parsed = PacketCodec.classifyAndParse(pkt, pkt.size) as PacketParseResult.Ipv4
        val udp = PacketCodec.parseUdp(parsed.packet)!!

        forwarder.handlePacket(parsed.packet, udp)
        Thread.sleep(100L)
        // Retransmit the exact same DNS query TX ID.
        forwarder.handlePacket(parsed.packet, udp)

        assertTrue(validReplyLatch.await(3, TimeUnit.SECONDS))
        Thread.sleep(80L)
        val snap = metrics.snapshot()
        assertEquals(2, packetCount.get())
        assertEquals("Retried DNS TX ID must not inflate dnsQueriesSent", 1L, snap.dnsQueriesSent)
        assertEquals(1L, snap.dnsResponsesReceived)
        assertTrue("Mismatched TX ID reply must be dropped", snap.packetsDropped >= 1L)

        forwarder.closeAll()
        server.close()
        serverThread.join(1000L)
    }

    @Test
    fun singleTransientDnsTimeout_doesNotFlipNetworkDegradedOrUnhealthy() {
        val monitor = NetworkHealthMonitor(clockMs = { 10_000L })
        monitor.onNetworkCapabilitiesUpdated(wifiNet())

        monitor.recordDnsTimeout("235", NetworkType.WIFI)
        assertEquals(NetworkHealthState.HEALTHY, monitor.snapshot("235")?.state)
        assertTrue(monitor.isHealthy("235"))

        monitor.recordDnsTimeout("235", NetworkType.WIFI)
        assertEquals(NetworkHealthState.DEGRADED, monitor.snapshot("235")?.state)
        assertTrue(monitor.isHealthy("235"))

        monitor.recordDnsTimeout("235", NetworkType.WIFI)
        assertEquals(NetworkHealthState.UNHEALTHY, monitor.snapshot("235")?.state)
        assertFalse(monitor.isHealthy("235"))
    }

    @Test
    fun tcpPort853_isTreatedAsOrdinaryTcpAndPrivateProbeDoesNotPoisonHealth() {
        assertFalse("Port 853 must not be classified as plain DNS port 53", DnsPacketHelper.isDnsPort(853))
        assertTrue(DnsPacketHelper.isDnsPort(53))

        val failedCalls = AtomicInteger(0)
        val rstLatch = CountDownLatch(1)
        val metrics = VpnMetricsTracker()

        val forwarder = TcpForwarder(
            packetSink = object : EnginePacketSink {
                override fun writePacket(packet: ByteArray, length: Int): Boolean {
                    val parsed = PacketCodec.classifyAndParse(packet, length) as? PacketParseResult.Ipv4 ?: return true
                    val tcp = PacketCodec.parseTcp(parsed.packet) ?: return true
                    if (tcp.isRst) rstLatch.countDown()
                    return true
                }
            },
            socketProtector = object : SocketProtector {
                override fun protect(socket: Socket) = true
                override fun protect(socket: DatagramSocket) = true
            },
            upstreamProvider = object : UpstreamNetworkProvider {
                override fun currentUpstream() = UpstreamBinding(
                    summary = UpstreamNetworkSummary("235", NetworkType.WIFI, "wlan0", listOf("192.168.0.1")),
                    tcpBinder = {},
                    udpBinder = {}
                )

                override fun onConnectionFailed(networkId: String, reason: String) {
                    failedCalls.incrementAndGet()
                }
            },
            metrics = metrics,
            connectTimeoutMs = 200,
            socketFactory = {
                object : Socket() {
                    override fun connect(endpoint: java.net.SocketAddress?, timeout: Int) {
                        throw IOException("Connection refused")
                    }
                }
            }
        )

        val synRaw = PacketCodec.buildIpv4TcpPacket(
            clientIp, 55001, Ipv4Address.parse("192.168.0.1")!!, 853, 100L, 0L, TcpFlags.SYN, mssOption = 1460
        )!!
        val parsed = PacketCodec.classifyAndParse(synRaw, synRaw.size) as PacketParseResult.Ipv4
        forwarder.handlePacket(parsed.packet, PacketCodec.parseTcp(parsed.packet)!!)

        assertTrue(rstLatch.await(3, TimeUnit.SECONDS))
        assertEquals("Private 192.168.0.1:853 DoT probe must not poison upstream health", 0, failedCalls.get())
        assertTrue(metrics.snapshot().engineErrors >= 1L)

        forwarder.closeAll()
    }

    @Test
    fun tcpBindEnonet_retriesOnAlternateHealthyNetwork() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val serverThread = Thread {
            try {
                server.accept().use { s ->
                    s.getOutputStream().write("ok".toByteArray())
                    s.getOutputStream().flush()
                }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; start() }

        val wifi = wifiNet(id = "235")
        val cellular = cellularNet(id = "147")
        val manager = ConnectionManager(
            candidateSource = {
                listOf(
                    ManagedUpstreamCandidate(
                        wifi,
                        tcpBinder = { throw IOException("Binding socket to network 235 failed: ENONET") },
                        udpBinder = { throw IOException("Binding socket to network 235 failed: ENONET") }
                    ),
                    ManagedUpstreamCandidate(cellular, tcpBinder = {}, udpBinder = {})
                )
            },
            preferencesProvider = { NetMergePreferences(schedulingMode = SchedulingMode.WIFI_FIRST) }
        )

        val synAckLatch = CountDownLatch(1)
        val metrics = VpnMetricsTracker()
        val forwarder = TcpForwarder(
            packetSink = object : EnginePacketSink {
                override fun writePacket(packet: ByteArray, length: Int): Boolean {
                    val parsed = PacketCodec.classifyAndParse(packet, length) as? PacketParseResult.Ipv4 ?: return true
                    val tcp = PacketCodec.parseTcp(parsed.packet) ?: return true
                    if (tcp.isSyn && tcp.isAck) synAckLatch.countDown()
                    return true
                }
            },
            socketProtector = object : SocketProtector {
                override fun protect(socket: Socket) = true
                override fun protect(socket: DatagramSocket) = true
            },
            upstreamProvider = manager,
            metrics = metrics
        )

        val synRaw = PacketCodec.buildIpv4TcpPacket(
            clientIp, 55002, loopbackIp, server.localPort, 300L, 0L, TcpFlags.SYN, mssOption = 1460
        )!!
        val parsed = PacketCodec.classifyAndParse(synRaw, synRaw.size) as PacketParseResult.Ipv4
        forwarder.handlePacket(parsed.packet, PacketCodec.parseTcp(parsed.packet)!!)

        assertTrue("Expected TCP SYN+ACK after ENONET failover to cellular", synAckLatch.await(3, TimeUnit.SECONDS))
        assertEquals(NetworkHealthState.UNHEALTHY, manager.healthMonitor.snapshot("235")?.state)
        assertEquals(1L, metrics.snapshot().bindFailures)

        forwarder.closeAll()
        server.close()
        serverThread.join(1000L)
    }

    @Test
    fun balancedRoundRobin_doesNotFlipStableUnderlyingOrder() {
        val wifi = wifiNet(id = "235", isDefault = true)
        val cellular = cellularNet(id = "147", isDefault = false)
        val manager = ConnectionManager(
            candidateSource = {
                listOf(ManagedUpstreamCandidate(wifi, {}, {}), ManagedUpstreamCandidate(cellular, {}, {}))
            },
            preferencesProvider = { NetMergePreferences(schedulingMode = SchedulingMode.BALANCED) }
        )

        val initialOrder = manager.orderedEligibleNetworkIds()
        assertEquals(listOf("235", "147"), initialOrder)

        val assignedIds = (1..6).mapNotNull {
            manager.allocateForNewConnection(AppNetworkPreference.AUTO, "com.example.app", TrafficPriority.NORMAL)?.networkId
        }
        // Connections alternate across both links...
        assertTrue(assignedIds.contains("235"))
        assertTrue(assignedIds.contains("147"))
        // ...while setUnderlyingNetworks() ordering remains rock-solid stable.
        assertEquals(initialOrder, manager.orderedEligibleNetworkIds())
        assertEquals("235", manager.currentUpstream()?.networkId)
    }
}

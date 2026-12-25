package com.nextgenfix.netmergepro

import com.nextgenfix.netmergepro.model.ConnectionState
import com.nextgenfix.netmergepro.model.DetectedNetwork
import com.nextgenfix.netmergepro.model.NetMergePreferences
import com.nextgenfix.netmergepro.model.NetworkHealthState
import com.nextgenfix.netmergepro.model.NetworkType
import com.nextgenfix.netmergepro.model.SchedulingMode
import com.nextgenfix.netmergepro.networking.ConnectionManager
import com.nextgenfix.netmergepro.networking.ManagedUpstreamCandidate
import com.nextgenfix.netmergepro.networking.NetworkClassifier
import com.nextgenfix.netmergepro.networking.NetworkHealthMonitor
import com.nextgenfix.netmergepro.networking.NetworkScheduler
import com.nextgenfix.netmergepro.networking.SchedulableNetwork
import com.nextgenfix.netmergepro.vpn.engine.EnginePacketSink
import com.nextgenfix.netmergepro.vpn.engine.Ipv4Address
import com.nextgenfix.netmergepro.vpn.engine.PacketCodec
import com.nextgenfix.netmergepro.vpn.engine.PerNetworkTrafficTracker
import com.nextgenfix.netmergepro.vpn.engine.SocketProtector
import com.nextgenfix.netmergepro.vpn.engine.TcpFlags
import com.nextgenfix.netmergepro.vpn.engine.VpnForwardingEngine
import com.nextgenfix.netmergepro.vpn.engine.VpnMetricsTracker
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class Phase5LoadBalancingTest {

    private val clientIp = byteArrayOf(10, 89, 0, 2)
    private val loopbackIp = byteArrayOf(127, 0, 0, 1)

    private fun detected(
        id: String,
        type: NetworkType,
        iface: String,
        dns: List<String> = emptyList(),
        hasInternet: Boolean = true,
        validated: Boolean = true,
        isVpn: Boolean = false,
        isAvailable: Boolean = true,
        isDefault: Boolean = false
    ): DetectedNetwork = DetectedNetwork(
        networkId = id,
        networkType = type,
        connectionState = NetworkClassifier.resolveConnectionState(hasInternet, validated),
        hasInternetCapability = hasInternet,
        isInternetValidated = validated,
        isDefaultNetwork = isDefault,
        interfaceName = iface,
        dnsServers = dns,
        isVpn = isVpn,
        isAvailable = isAvailable
    )

    private fun schedulable(
        id: String,
        type: NetworkType,
        weight: Int = 50,
        priority: Int = 1,
        participating: Boolean = true,
        healthy: Boolean = true,
        validated: Boolean = true,
        hasInternet: Boolean = true,
        isVpn: Boolean = false,
        isAvailable: Boolean = true,
        isDefault: Boolean = false
    ): SchedulableNetwork = SchedulableNetwork(
        networkId = id,
        networkType = type,
        hasInternetCapability = hasInternet,
        isInternetValidated = validated,
        isVpn = isVpn,
        isAvailable = isAvailable,
        isParticipating = participating,
        isHealthy = healthy,
        isDefaultNetwork = isDefault,
        weight = weight,
        priority = priority
    )

    // 1. VPN exclusion (including propagated Wi-Fi / Cellular / Ethernet flags)
    @Test
    fun vpnNetworksAreAlwaysExcluded_inClassifierSchedulerAndConnectionManager() {
        assertNull(NetworkClassifier.classifyTransportFlags(hasWifi = true, hasCellular = false, hasEthernet = false, isVpn = true))
        assertNull(NetworkClassifier.classifyTransportFlags(hasWifi = false, hasCellular = true, hasEthernet = false, isVpn = true))
        assertNull(NetworkClassifier.classifyTransportFlags(hasWifi = false, hasCellular = false, hasEthernet = true, isVpn = true))
        assertNull(NetworkClassifier.classifyTransportFlags(hasWifi = true, hasCellular = true, hasEthernet = true, isVpn = true))

        assertFalse(schedulable("vpn-1", NetworkType.WIFI, isVpn = true).isEligible())

        val wifi = detected("wifi-1", NetworkType.WIFI, "wlan0", dns = listOf("192.168.1.1"))
        val vpnLike = detected("tun-1", NetworkType.MOBILE, "tun0", isVpn = false)
        val cm = ConnectionManager(
            candidateSource = {
                listOf(
                    ManagedUpstreamCandidate(wifi, {}, {}),
                    ManagedUpstreamCandidate(vpnLike, {}, {})
                )
            },
            preferencesProvider = { NetMergePreferences(schedulingMode = SchedulingMode.BALANCED) },
            vpnCapabilityGuard = { id -> id == "tun-1" }
        )

        val allocations = (1..6).mapNotNull { cm.allocateForNewConnection()?.networkId }
        assertEquals(6, allocations.size)
        assertTrue(allocations.all { it == "wifi-1" })
        assertEquals(listOf("wifi-1"), cm.allBindings().map { it.networkId })
    }

    // 2. Multi-network discovery and classification preserving DNS metadata
    @Test
    fun multiNetworkDiscovery_classifiesTransportsAndPreservesDnsServers() {
        assertEquals(NetworkType.WIFI, NetworkClassifier.classifyTransportFlags(true, false, false, false))
        assertEquals(NetworkType.MOBILE, NetworkClassifier.classifyTransportFlags(false, true, false, false))
        assertEquals(NetworkType.ETHERNET, NetworkClassifier.classifyTransportFlags(false, false, true, false))

        val statuses = NetworkClassifier.aggregateInterfaceStatuses(
            listOf(
                detected("wifi-1", NetworkType.WIFI, "wlan0", dns = listOf("192.168.1.1"), isDefault = true),
                detected("cell-1", NetworkType.MOBILE, "rmnet0", dns = listOf("10.10.0.1")),
                detected("eth-1", NetworkType.ETHERNET, "eth0", dns = listOf("192.168.50.1"))
            )
        )
        assertEquals(3, statuses.size)
        assertEquals(listOf("192.168.1.1"), statuses.first { it.type == NetworkType.WIFI }.dnsServers)
        assertEquals(listOf("10.10.0.1"), statuses.first { it.type == NetworkType.MOBILE }.dnsServers)
        assertEquals(listOf("192.168.50.1"), statuses.first { it.type == NetworkType.ETHERNET }.dnsServers)
        assertTrue(statuses.all { it.connectionState == ConnectionState.CONNECTED })
        // Never fabricate live speeds when idle.
        assertTrue(statuses.all { it.downloadBps == null && it.uploadBps == null && it.sharePercentage == null })
    }

    // 3. Priority scheduling
    @Test
    fun priorityScheduling_picksLowestPriorityNumber_respectingToggleAndHealth() {
        val scheduler = NetworkScheduler()
        val eth = schedulable("eth-1", NetworkType.ETHERNET, priority = 0)
        val wifi = schedulable("wifi-1", NetworkType.WIFI, priority = 1)
        val cell = schedulable("cell-1", NetworkType.MOBILE, priority = 2)

        assertEquals("eth-1", scheduler.selectNetwork(listOf(cell, wifi, eth), SchedulingMode.PRIORITY)?.networkId)

        // Disabled Ethernet falls through to Wi-Fi.
        assertEquals(
            "wifi-1",
            scheduler.selectNetwork(listOf(cell, wifi, eth.copy(isParticipating = false)), SchedulingMode.PRIORITY)?.networkId
        )

        // Unhealthy Wi-Fi + disabled Ethernet falls through to Cellular.
        assertEquals(
            "cell-1",
            scheduler.selectNetwork(
                listOf(cell, wifi.copy(isHealthy = false), eth.copy(isParticipating = false)),
                SchedulingMode.PRIORITY
            )?.networkId
        )
    }

    // 4. Smooth weighted round-robin scheduling (exact proportional distribution)
    @Test
    fun weightedScheduling_distributesExactlyAccordingToWeights() {
        val scheduler = NetworkScheduler()
        val candidates = listOf(
            schedulable("wifi-1", NetworkType.WIFI, weight = 60),
            schedulable("cell-1", NetworkType.MOBILE, weight = 30),
            schedulable("eth-1", NetworkType.ETHERNET, weight = 10)
        )

        val counts = mutableMapOf<String, Int>()
        repeat(100) {
            val selected = scheduler.selectNetwork(candidates, SchedulingMode.WEIGHTED)!!
            counts[selected.networkId] = (counts[selected.networkId] ?: 0) + 1
        }

        assertEquals(60, counts["wifi-1"])
        assertEquals(30, counts["cell-1"])
        assertEquals(10, counts["eth-1"])
    }

    // 5. Balanced round-robin scheduling
    @Test
    fun balancedScheduling_distributesEvenlyAcrossAllHealthyNetworks() {
        val scheduler = NetworkScheduler()
        val candidates = listOf(
            schedulable("wifi-1", NetworkType.WIFI),
            schedulable("cell-1", NetworkType.MOBILE),
            schedulable("eth-1", NetworkType.ETHERNET)
        )

        val counts = mutableMapOf<String, Int>()
        repeat(9) {
            val selected = scheduler.selectNetwork(candidates, SchedulingMode.BALANCED)!!
            counts[selected.networkId] = (counts[selected.networkId] ?: 0) + 1
        }

        assertEquals(3, counts["wifi-1"])
        assertEquals(3, counts["cell-1"])
        assertEquals(3, counts["eth-1"])
    }

    // 6. WIFI_FIRST and CELLULAR_FIRST modes with automatic fallback
    @Test
    fun preferredModes_fallBackAutomaticallyWhenPreferredIsUnavailableOrUnhealthy() {
        val scheduler = NetworkScheduler()
        val wifi = schedulable("wifi-1", NetworkType.WIFI, priority = 1)
        val cell = schedulable("cell-1", NetworkType.MOBILE, priority = 2)
        val eth = schedulable("eth-1", NetworkType.ETHERNET, priority = 0)

        assertEquals("wifi-1", scheduler.selectNetwork(listOf(cell, wifi, eth), SchedulingMode.WIFI_FIRST)?.networkId)
        assertEquals("eth-1", scheduler.selectNetwork(listOf(cell, wifi.copy(isHealthy = false), eth), SchedulingMode.WIFI_FIRST)?.networkId)

        assertEquals("cell-1", scheduler.selectNetwork(listOf(cell, wifi, eth), SchedulingMode.CELLULAR_FIRST)?.networkId)
        assertEquals(
            "eth-1",
            scheduler.selectNetwork(listOf(cell.copy(isParticipating = false), wifi, eth), SchedulingMode.CELLULAR_FIRST)?.networkId
        )
    }

    // 7. Health monitoring, failover events, and automatic recovery
    @Test
    fun healthMonitor_handlesFailuresCapabilitiesCooldownAndRecovery() {
        val now = AtomicLong(1_000L)
        val unhealthyCallbacks = CopyOnWriteArrayList<Triple<String, String, Boolean>>()
        val monitor = NetworkHealthMonitor(
            connectFailureThreshold = 3,
            dnsTimeoutThreshold = 3,
            responseFailureThreshold = 4,
            unhealthyCooldownMs = 15_000L,
            clockMs = { now.get() }
        )
        monitor.addUnhealthyListener { netId, reason, closeSessions ->
            unhealthyCallbacks.add(Triple(netId, reason, closeSessions))
        }

        val wifiOk = detected("wifi-1", NetworkType.WIFI, "wlan0")
        monitor.onNetworkCapabilitiesUpdated(wifiOk)
        assertTrue(monitor.isHealthy("wifi-1"))

        // Connect failures: 1 -> DEGRADED, 3 -> UNHEALTHY (closeSessions = false).
        monitor.recordConnectFailure("wifi-1", NetworkType.WIFI, "timeout")
        assertEquals(NetworkHealthState.DEGRADED, monitor.snapshot("wifi-1")?.state)
        assertTrue(monitor.isHealthy("wifi-1"))
        monitor.recordConnectFailure("wifi-1", NetworkType.WIFI, "timeout")
        monitor.recordConnectFailure("wifi-1", NetworkType.WIFI, "timeout")
        assertEquals(NetworkHealthState.UNHEALTHY, monitor.snapshot("wifi-1")?.state)
        assertFalse(monitor.isHealthy("wifi-1"))
        assertEquals(false, unhealthyCallbacks.last().third)

        // Cooldown recovery after 15s.
        now.addAndGet(15_000L)
        assertTrue(monitor.isHealthy("wifi-1"))
        assertEquals(NetworkHealthState.HEALTHY, monitor.snapshot("wifi-1")?.state)

        // DNS timeouts -> UNHEALTHY, then success recovery.
        repeat(3) { monitor.recordDnsTimeout("wifi-1", NetworkType.WIFI) }
        assertFalse(monitor.isHealthy("wifi-1"))
        monitor.recordResponseReceived("wifi-1", NetworkType.WIFI)
        assertTrue(monitor.isHealthy("wifi-1"))

        // Response failures -> UNHEALTHY; a bare TCP connect does not prove responses work.
        repeat(4) { monitor.recordResponseFailure("wifi-1", NetworkType.WIFI, "eof") }
        assertFalse(monitor.isHealthy("wifi-1"))
        monitor.recordConnectSuccess("wifi-1", NetworkType.WIFI)
        assertFalse(monitor.isHealthy("wifi-1"))
        monitor.recordResponseReceived("wifi-1", NetworkType.WIFI)
        assertTrue(monitor.isHealthy("wifi-1"))

        // Loss of VALIDATED -> UNHEALTHY without closing active sessions.
        monitor.onNetworkCapabilitiesUpdated(wifiOk.copy(isInternetValidated = false))
        assertFalse(monitor.isHealthy("wifi-1"))
        assertEquals(false, unhealthyCallbacks.last().third)

        // Restoring VALIDATED brings it right back.
        monitor.onNetworkCapabilitiesUpdated(wifiOk)
        assertTrue(monitor.isHealthy("wifi-1"))

        // Loss of INTERNET -> UNHEALTHY and requests closing stale sessions.
        monitor.onNetworkCapabilitiesUpdated(wifiOk.copy(hasInternetCapability = false))
        assertFalse(monitor.isHealthy("wifi-1"))
        assertEquals(true, unhealthyCallbacks.last().third)

        assertTrue(monitor.failoverEvents().isNotEmpty())
        assertEquals("wifi-1", monitor.failoverEvents().first().networkId)
    }

    // 8. Socket protection ordering and rejection (no connect, no silent fallback)
    @Test
    fun rejectedProtect_closesSocket_recordsFailureOnAssignedNetwork_andNeverFallsBack() {
        val events = CopyOnWriteArrayList<String>()
        val wifi = detected("wifi-1", NetworkType.WIFI, "wlan0", dns = listOf("192.168.1.1"))
        val cell = detected("cell-1", NetworkType.MOBILE, "rmnet0", dns = listOf("10.10.0.1"))
        val cm = ConnectionManager(
            candidateSource = {
                listOf(
                    ManagedUpstreamCandidate(
                        wifi,
                        tcpBinder = { events.add("bind_tcp_wifi") },
                        udpBinder = { events.add("bind_udp_wifi") }
                    ),
                    ManagedUpstreamCandidate(
                        cell,
                        tcpBinder = { events.add("bind_tcp_cell") },
                        udpBinder = { events.add("bind_udp_cell") }
                    )
                )
            },
            preferencesProvider = { NetMergePreferences(schedulingMode = SchedulingMode.PRIORITY, wifiPriority = 0, mobilePriority = 1) }
        )

        val protector = object : SocketProtector {
            override fun protect(socket: Socket): Boolean {
                events.add("protect_tcp")
                return false
            }
            override fun protect(socket: DatagramSocket): Boolean {
                events.add("protect_udp")
                return false
            }
        }
        val tracker = VpnMetricsTracker()
        val engine = VpnForwardingEngine(
            tunInput = ByteArrayInputStream(ByteArray(0)),
            packetSink = object : EnginePacketSink {
                override fun writePacket(packet: ByteArray, length: Int) = true
            },
            socketProtector = protector,
            upstreamProvider = cm,
            metricsTracker = tracker
        )

        val udpPacket = PacketCodec.buildIpv4UdpPacket(clientIp, 52001, loopbackIp, 5353, "hi".toByteArray())!!
        engine.processRawPacket(udpPacket, udpPacket.size)

        // Never binds on either network after protect() returns false.
        assertEquals(listOf("protect_udp"), events)
        assertEquals(1L, tracker.snapshot().protectFailures)
        val wifiStats = cm.perNetworkStatsSnapshot().first { it.networkId == "wifi-1" }
        val cellStats = cm.perNetworkStatsSnapshot().first { it.networkId == "cell-1" }
        assertEquals(1L, wifiStats.failedConnections)
        assertEquals(0L, cellStats.failedConnections)
        assertEquals(0L, cellStats.successfulConnections)
        engine.stop()
    }

    // 9. Network-specific socket binding for separate TCP and UDP connections
    @Test
    fun separateUdpAndTcpConnections_bindToDistinctAssignedNetworks() {
        val udpEcho = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        val tcpServer = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val serverPool = Executors.newCachedThreadPool()
        val udpDone = CountDownLatch(2)
        val tcpDone = CountDownLatch(2)

        serverPool.execute {
            repeat(2) {
                try {
                    val buf = ByteArray(256)
                    val pkt = DatagramPacket(buf, buf.size)
                    udpEcho.receive(pkt)
                    udpEcho.send(DatagramPacket(pkt.data, pkt.length, pkt.address, pkt.port))
                    udpDone.countDown()
                } catch (_: Exception) {
                }
            }
        }
        serverPool.execute {
            repeat(2) {
                try {
                    val accepted = tcpServer.accept()
                    accepted.close()
                    tcpDone.countDown()
                } catch (_: Exception) {
                }
            }
        }

        val bindLog = CopyOnWriteArrayList<String>()
        val protectOrder = CopyOnWriteArrayList<String>()
        val wifi = detected("wifi-1", NetworkType.WIFI, "wlan0", dns = listOf("192.168.1.1"))
        val cell = detected("cell-1", NetworkType.MOBILE, "rmnet0", dns = listOf("10.10.0.1"))
        val cm = ConnectionManager(
            candidateSource = {
                listOf(
                    ManagedUpstreamCandidate(
                        wifi,
                        tcpBinder = { bindLog.add("tcp:wifi-1"); protectOrder.add("bind_tcp") },
                        udpBinder = { bindLog.add("udp:wifi-1"); protectOrder.add("bind_udp") }
                    ),
                    ManagedUpstreamCandidate(
                        cell,
                        tcpBinder = { bindLog.add("tcp:cell-1"); protectOrder.add("bind_tcp") },
                        udpBinder = { bindLog.add("udp:cell-1"); protectOrder.add("bind_udp") }
                    )
                )
            },
            preferencesProvider = { NetMergePreferences(schedulingMode = SchedulingMode.BALANCED) }
        )
        val protector = object : SocketProtector {
            override fun protect(socket: Socket): Boolean {
                protectOrder.add("protect_tcp")
                return true
            }
            override fun protect(socket: DatagramSocket): Boolean {
                protectOrder.add("protect_udp")
                return true
            }
        }
        val engine = VpnForwardingEngine(
            tunInput = ByteArrayInputStream(ByteArray(0)),
            packetSink = object : EnginePacketSink {
                override fun writePacket(packet: ByteArray, length: Int) = true
            },
            socketProtector = protector,
            upstreamProvider = cm,
            metricsTracker = VpnMetricsTracker()
        )

        val u1 = PacketCodec.buildIpv4UdpPacket(clientIp, 53001, loopbackIp, udpEcho.localPort, "u1".toByteArray())!!
        val u2 = PacketCodec.buildIpv4UdpPacket(clientIp, 53002, loopbackIp, udpEcho.localPort, "u2".toByteArray())!!
        engine.processRawPacket(u1, u1.size)
        engine.processRawPacket(u2, u2.size)
        assertTrue("Expected 2 UDP echoes", udpDone.await(3, TimeUnit.SECONDS))

        val t1 = PacketCodec.buildIpv4TcpPacket(clientIp, 54001, loopbackIp, tcpServer.localPort, 100L, 0L, TcpFlags.SYN)!!
        val t2 = PacketCodec.buildIpv4TcpPacket(clientIp, 54002, loopbackIp, tcpServer.localPort, 200L, 0L, TcpFlags.SYN)!!
        engine.processRawPacket(t1, t1.size)
        engine.processRawPacket(t2, t2.size)
        assertTrue("Expected 2 TCP accepts", tcpDone.await(3, TimeUnit.SECONDS))

        assertTrue(bindLog.contains("udp:wifi-1"))
        assertTrue(bindLog.contains("udp:cell-1"))
        assertTrue(bindLog.contains("tcp:wifi-1"))
        assertTrue(bindLog.contains("tcp:cell-1"))

        // Verify protect always precedes bind.
        assertEquals("protect_udp", protectOrder[0])
        assertEquals("bind_udp", protectOrder[1])

        engine.stop()
        udpEcho.close()
        tcpServer.close()
        serverPool.shutdownNow()
    }

    // 10. DNS network consistency
    @Test
    fun dnsConsistency_rewritesTunVirtualOtherNetworkAndUnownedPrivateDns() {
        val wifi = detected("wifi-1", NetworkType.WIFI, "wlan0", dns = listOf("192.168.1.1"))
        val cell = detected("cell-1", NetworkType.MOBILE, "rmnet0", dns = listOf("10.10.0.1"))
        val cm = ConnectionManager(
            candidateSource = {
                listOf(
                    ManagedUpstreamCandidate(wifi, {}, {}),
                    ManagedUpstreamCandidate(cell, {}, {})
                )
            },
            preferencesProvider = { NetMergePreferences(schedulingMode = SchedulingMode.CELLULAR_FIRST) }
        )

        val cellBinding = cm.allocateForNewConnection()!!
        assertEquals("cell-1", cellBinding.networkId)

        // Virtual TUN DNS -> assigned network's DNS.
        assertArrayEquals(
            Ipv4Address.parse("10.10.0.1"),
            ConnectionManager.resolveDnsTargetForBinding(Ipv4Address.parse("10.89.0.1")!!, cellBinding)
        )
        // Other network's unique DNS -> assigned network's DNS.
        assertArrayEquals(
            Ipv4Address.parse("10.10.0.1"),
            ConnectionManager.resolveDnsTargetForBinding(Ipv4Address.parse("192.168.1.1")!!, cellBinding)
        )
        // Unowned CGNAT private DNS -> assigned network's DNS.
        assertArrayEquals(
            Ipv4Address.parse("10.10.0.1"),
            ConnectionManager.resolveDnsTargetForBinding(Ipv4Address.parse("100.64.0.1")!!, cellBinding)
        )
        // Public DNS not owned exclusively by another network stays preserved.
        assertArrayEquals(
            Ipv4Address.parse("8.8.8.8"),
            ConnectionManager.resolveDnsTargetForBinding(Ipv4Address.parse("8.8.8.8")!!, cellBinding)
        )
    }

    // 11. Targeted session cleanup on network loss
    @Test
    fun onUpstreamNetworkLost_closesOnlySessionsOnLostNetwork() {
        val udpEcho = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        val wifi = detected("wifi-1", NetworkType.WIFI, "wlan0", dns = listOf("192.168.1.1"))
        val cell = detected("cell-1", NetworkType.MOBILE, "rmnet0", dns = listOf("10.10.0.1"))
        val cm = ConnectionManager(
            candidateSource = {
                listOf(
                    ManagedUpstreamCandidate(wifi, {}, {}),
                    ManagedUpstreamCandidate(cell, {}, {})
                )
            },
            preferencesProvider = { NetMergePreferences(schedulingMode = SchedulingMode.BALANCED) }
        )
        val tracker = VpnMetricsTracker()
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
            metricsTracker = tracker
        )

        val u1 = PacketCodec.buildIpv4UdpPacket(clientIp, 55001, loopbackIp, udpEcho.localPort, "a".toByteArray())!!
        val u2 = PacketCodec.buildIpv4UdpPacket(clientIp, 55002, loopbackIp, udpEcho.localPort, "b".toByteArray())!!
        engine.processRawPacket(u1, u1.size)
        engine.processRawPacket(u2, u2.size)
        assertEquals(2, tracker.snapshot().activeUdpSessions)

        engine.onUpstreamNetworkLost("wifi-1")
        assertEquals(1, tracker.snapshot().activeUdpSessions)
        val event = cm.failoverEventsSnapshot().firstOrNull { it.networkId == "wifi-1" }
        assertNotNull(event)
        assertEquals(1, event?.closedSessions)

        engine.stop()
        udpEcho.close()
    }

    // 12. Real per-network traffic accounting and exact sum consistency
    @Test
    fun trafficTracker_keepsCombinedTotalsEqualToPerNetworkSums_andNullUtilizationWhenZero() {
        val now = AtomicLong(10_000L)
        val tracker = PerNetworkTrafficTracker(rateWindowMs = 2_000L, clockMs = { now.get() })
        tracker.ensureNetwork("wifi-1", NetworkType.WIFI, "wlan0", isValidated = true)
        tracker.ensureNetwork("cell-1", NetworkType.MOBILE, "rmnet0", isValidated = true)

        val idle = tracker.snapshot()
        assertTrue(idle.all { it.utilizationPercentage == null && it.uploadBps == 0L && it.downloadBps == 0L })

        tracker.recordBytesSent("wifi-1", NetworkType.WIFI, 300)
        tracker.recordBytesReceived("wifi-1", NetworkType.WIFI, 700)
        tracker.recordConnectionSucceeded("wifi-1", NetworkType.WIFI)
        tracker.onTcpSessionOpened("wifi-1", NetworkType.WIFI)

        tracker.recordBytesSent("cell-1", NetworkType.MOBILE, 100)
        tracker.recordBytesReceived("cell-1", NetworkType.MOBILE, 900)
        tracker.recordConnectionFailed("cell-1", NetworkType.MOBILE)
        tracker.onUdpSessionOpened("cell-1", NetworkType.MOBILE)

        val stats = tracker.snapshot()
        val wifi = stats.first { it.networkId == "wifi-1" }
        val cell = stats.first { it.networkId == "cell-1" }
        assertEquals(50f, wifi.utilizationPercentage!!, 0.01f)
        assertEquals(50f, cell.utilizationPercentage!!, 0.01f)
        assertEquals(1, wifi.activeConnections)
        assertEquals(1, cell.activeConnections)

        val metricsTracker = VpnMetricsTracker()
        metricsTracker.updateMultiNetworkTelemetry(SchedulingMode.WEIGHTED, stats, emptyList())
        val snap = metricsTracker.snapshot()
        assertEquals(stats.sumOf { it.successfulConnections }, snap.totalSuccessfulConnections)
        assertEquals(stats.sumOf { it.failedConnections }, snap.totalFailedConnections)
        assertEquals(stats.sumOf { it.uploadBps }, snap.totalUploadBps)
        assertEquals(stats.sumOf { it.downloadBps }, snap.totalDownloadBps)
        assertEquals(stats.sumOf { it.bytesSent }, 400L)
        assertEquals(stats.sumOf { it.bytesReceived }, 1600L)
    }

    // 13. Concurrent connection scheduling
    @Test
    fun concurrentScheduling_isThreadSafeAndDeterministicInTotalCount() {
        val wifi = detected("wifi-1", NetworkType.WIFI, "wlan0", dns = listOf("192.168.1.1"))
        val cell = detected("cell-1", NetworkType.MOBILE, "rmnet0", dns = listOf("10.10.0.1"))
        val eth = detected("eth-1", NetworkType.ETHERNET, "eth0", dns = listOf("192.168.50.1"))
        val cm = ConnectionManager(
            candidateSource = {
                listOf(
                    ManagedUpstreamCandidate(wifi, {}, {}),
                    ManagedUpstreamCandidate(cell, {}, {}),
                    ManagedUpstreamCandidate(eth, {}, {})
                )
            },
            preferencesProvider = { NetMergePreferences(schedulingMode = SchedulingMode.BALANCED) }
        )

        val threads = 6
        val perThread = 50
        val pool = Executors.newFixedThreadPool(threads)
        val latch = CountDownLatch(threads)
        val counts = ConcurrentHashMap<String, AtomicInteger>()
        val errors = CopyOnWriteArrayList<Throwable>()

        repeat(threads) {
            pool.execute {
                try {
                    repeat(perThread) {
                        val binding = cm.allocateForNewConnection()
                        assertNotNull(binding)
                        counts.computeIfAbsent(binding!!.networkId) { AtomicInteger(0) }.incrementAndGet()
                    }
                } catch (t: Throwable) {
                    errors.add(t)
                } finally {
                    latch.countDown()
                }
            }
        }

        assertTrue(latch.await(5, TimeUnit.SECONDS))
        pool.shutdownNow()
        assertTrue("Unexpected concurrency errors: $errors", errors.isEmpty())
        val total = counts.values.sumOf { it.get() }
        assertEquals(threads * perThread, total)
        assertEquals(100, counts["wifi-1"]?.get())
        assertEquals(100, counts["cell-1"]?.get())
        assertEquals(100, counts["eth-1"]?.get())
    }
}

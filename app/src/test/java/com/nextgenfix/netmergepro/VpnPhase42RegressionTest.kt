package com.nextgenfix.netmergepro

import com.nextgenfix.netmergepro.model.DiagnosticStatus
import com.nextgenfix.netmergepro.model.NetworkType
import com.nextgenfix.netmergepro.model.UpstreamNetworkSummary
import com.nextgenfix.netmergepro.vpn.engine.DnsPacketHelper
import com.nextgenfix.netmergepro.vpn.engine.EnginePacketSink
import com.nextgenfix.netmergepro.vpn.engine.PacketCodec
import com.nextgenfix.netmergepro.vpn.engine.PacketParseResult
import com.nextgenfix.netmergepro.vpn.engine.SocketProtector
import com.nextgenfix.netmergepro.vpn.engine.TcpFlags
import com.nextgenfix.netmergepro.vpn.engine.TcpForwarder
import com.nextgenfix.netmergepro.vpn.engine.UdpForwarder
import com.nextgenfix.netmergepro.vpn.engine.UpstreamBinding
import com.nextgenfix.netmergepro.vpn.engine.UpstreamDiagnosticsRunner
import com.nextgenfix.netmergepro.vpn.engine.UpstreamNetworkProvider
import com.nextgenfix.netmergepro.vpn.engine.VpnForwardingEngine
import com.nextgenfix.netmergepro.vpn.engine.VpnLog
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
import java.net.ServerSocket
import java.net.Socket
import java.nio.channels.DatagramChannel
import java.nio.channels.SocketChannel
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Phase 4.2 regression tests verifying:
 * - Default NIO SocketChannel / DatagramChannel sockets have channels initialized before protect()
 * - Invalid (pre-closed) sockets are rejected before protect()/bindSocket()
 * - DNS TX ID matching drops mismatched replies and gates dnsResponsesReceived on TUN write success
 * - DNS timeouts are counted separately from receive errors
 * - Duplicate TCP SYNs in CONNECTING / SYN_RECEIVED never spawn duplicate sockets
 * - RateLimiter bounds keys and suppresses intermediate floods
 * - Independent configured vs fallback DNS probes in UpstreamDiagnosticsRunner
 */
class VpnPhase42RegressionTest {

    private val clientIp = byteArrayOf(10, 89, 0, 2)
    private val loopbackIp = byteArrayOf(127, 0, 0, 1)

    @Test
    fun defaultNioSockets_haveChannelInitializedBeforeProtectAndBind() {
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

        val protectedSocketHadChannel = AtomicReference<Boolean>(false)
        val events = CopyOnWriteArrayList<String>()
        val synAckLatch = CountDownLatch(1)
        val tracker = VpnMetricsTracker()

        val engine = VpnForwardingEngine(
            tunInput = ByteArrayInputStream(ByteArray(0)),
            packetSink = object : EnginePacketSink {
                override fun writePacket(packet: ByteArray, length: Int): Boolean {
                    val parsed = PacketCodec.classifyAndParse(packet, length)
                    if (parsed is PacketParseResult.Ipv4) {
                        val tcp = PacketCodec.parseTcp(parsed.packet)
                        if (tcp != null && tcp.isSyn && tcp.isAck) synAckLatch.countDown()
                    }
                    return true
                }
            },
            socketProtector = object : SocketProtector {
                override fun protect(socket: Socket): Boolean {
                    protectedSocketHadChannel.set(socket.channel != null && !socket.isClosed && !socket.isConnected)
                    events.add("protect_tcp")
                    return true
                }

                override fun protect(socket: DatagramSocket): Boolean {
                    events.add("protect_udp")
                    return true
                }
            },
            upstreamProvider = object : UpstreamNetworkProvider {
                override fun currentUpstream() = UpstreamBinding(
                    summary = UpstreamNetworkSummary("net-1", NetworkType.WIFI, "wlan0"),
                    tcpBinder = { events.add("bind_tcp") },
                    udpBinder = { events.add("bind_udp") }
                )
            },
            metricsTracker = tracker
        )

        val syn = PacketCodec.buildIpv4TcpPacket(
            clientIp, 48100, loopbackIp, server.localPort, 500L, 0L, TcpFlags.SYN, mssOption = 1460
        )!!
        engine.processRawPacket(syn, syn.size)

        assertTrue("Expected SYN+ACK using default NIO SocketChannel factory", synAckLatch.await(3, TimeUnit.SECONDS))
        assertEquals(true, protectedSocketHadChannel.get())
        assertEquals(listOf("protect_tcp", "bind_tcp"), events)
        assertEquals(1L, tracker.snapshot().upstreamConnectionsEstablished)

        engine.stop()
        server.close()
        serverThread.join(1000)
    }

    @Test
    fun forwarders_rejectPreClosedSocketBeforeProtectAndBind() {
        val protectCalls = AtomicInteger(0)
        val bindCalls = AtomicInteger(0)
        val tracker = VpnMetricsTracker()

        val upstream = object : UpstreamNetworkProvider {
            override fun currentUpstream() = UpstreamBinding(
                summary = UpstreamNetworkSummary("net-1", NetworkType.WIFI, "wlan0"),
                tcpBinder = { bindCalls.incrementAndGet() },
                udpBinder = { bindCalls.incrementAndGet() }
            )
        }
        val protector = object : SocketProtector {
            override fun protect(socket: Socket): Boolean {
                protectCalls.incrementAndGet()
                return true
            }

            override fun protect(socket: DatagramSocket): Boolean {
                protectCalls.incrementAndGet()
                return true
            }
        }
        val sink = object : EnginePacketSink {
            override fun writePacket(packet: ByteArray, length: Int) = true
        }

        val tcpForwarder = TcpForwarder(
            packetSink = sink,
            socketProtector = protector,
            upstreamProvider = upstream,
            metrics = tracker,
            socketFactory = { SocketChannel.open().socket().also { it.close() } }
        )
        val udpForwarder = UdpForwarder(
            packetSink = sink,
            socketProtector = protector,
            upstreamProvider = upstream,
            metrics = tracker,
            socketFactory = { DatagramChannel.open().socket().also { it.close() } }
        )

        val synRaw = PacketCodec.buildIpv4TcpPacket(clientIp, 48200, loopbackIp, 443, 1L, 0L, TcpFlags.SYN)!!
        val synIp = (PacketCodec.classifyAndParse(synRaw, synRaw.size) as PacketParseResult.Ipv4).packet
        tcpForwarder.handlePacket(synIp, PacketCodec.parseTcp(synIp)!!)

        val udpRaw = PacketCodec.buildIpv4UdpPacket(clientIp, 48201, loopbackIp, 5353, byteArrayOf(1, 2, 3))!!
        val udpIp = (PacketCodec.classifyAndParse(udpRaw, udpRaw.size) as PacketParseResult.Ipv4).packet
        udpForwarder.handlePacket(udpIp, PacketCodec.parseUdp(udpIp, verifyChecksum = false)!!)

        Thread.sleep(200)
        assertEquals(0, protectCalls.get())
        assertEquals(0, bindCalls.get())
        assertEquals(2L, tracker.snapshot().protectFailures)

        tcpForwarder.closeAll()
        udpForwarder.closeAll()
    }

    @Test
    fun udpForwarder_matchesDnsTxId_dropsMismatch_andRecordsDeliveryOnlyOnTunWriteSuccess() {
        val dnsServer = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        val serverThread = Thread {
            try {
                val buf = ByteArray(1024)
                val req = DatagramPacket(buf, buf.size)
                dnsServer.receive(req)

                // Send a mismatched TX ID reply first (must be dropped).
                val badResp = req.data.copyOf(req.length)
                badResp[0] = (badResp[0].toInt() xor 0xFF).toByte()
                badResp[2] = (badResp[2].toInt() or 0x80).toByte()
                dnsServer.send(DatagramPacket(badResp, badResp.size, req.address, req.port))

                // Send the real matching TX ID reply second.
                val goodResp = req.data.copyOf(req.length)
                goodResp[2] = (goodResp[2].toInt() or 0x80).toByte()
                goodResp[3] = 0x80.toByte()
                goodResp[6] = 0x00
                goodResp[7] = 0x01
                dnsServer.send(DatagramPacket(goodResp, goodResp.size, req.address, req.port))
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; start() }

        val deliveredLatch = CountDownLatch(1)
        val tracker = VpnMetricsTracker()
        val engine = VpnForwardingEngine(
            tunInput = ByteArrayInputStream(ByteArray(0)),
            packetSink = object : EnginePacketSink {
                override fun writePacket(packet: ByteArray, length: Int): Boolean {
                    deliveredLatch.countDown()
                    return true
                }
            },
            socketProtector = object : SocketProtector {
                override fun protect(socket: Socket) = true
                override fun protect(socket: DatagramSocket) = true
            },
            upstreamProvider = object : UpstreamNetworkProvider {
                override fun currentUpstream() = UpstreamBinding(
                    summary = UpstreamNetworkSummary("net-wifi", NetworkType.WIFI, "wlan0"),
                    tcpBinder = {},
                    udpBinder = {}
                )
            },
            metricsTracker = tracker,
            dnsPortPredicate = { it == dnsServer.localPort }
        )

        val query = DnsPacketHelper.buildDiagnosticDnsQuery(transactionId = 0x1234)
        val outbound = PacketCodec.buildIpv4UdpPacket(clientIp, 53010, loopbackIp, dnsServer.localPort, query)!!
        engine.processRawPacket(outbound, outbound.size)

        assertTrue("Expected matched DNS reply", deliveredLatch.await(3, TimeUnit.SECONDS))
        Thread.sleep(150)

        val snap = tracker.snapshot()
        assertEquals(1L, snap.dnsQueriesSent)
        assertEquals(1L, snap.dnsResponsesReceived)
        assertEquals(1L, snap.packetsDropped) // Mismatched TX ID reply dropped.

        engine.stop()
        dnsServer.close()
        serverThread.join(1000)
    }

    @Test
    fun udpForwarder_countsDnsTimeoutSeparatelyWhenNoReplyArrives() {
        val silentSocket = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        val fakeClock = AtomicLong(1_000L)
        val tracker = VpnMetricsTracker()

        val forwarder = UdpForwarder(
            packetSink = object : EnginePacketSink {
                override fun writePacket(packet: ByteArray, length: Int) = true
            },
            socketProtector = object : SocketProtector {
                override fun protect(socket: Socket) = true
                override fun protect(socket: DatagramSocket) = true
            },
            upstreamProvider = object : UpstreamNetworkProvider {
                override fun currentUpstream() = UpstreamBinding(
                    summary = UpstreamNetworkSummary("net-wifi", NetworkType.WIFI, "wlan0"),
                    tcpBinder = {},
                    udpBinder = {}
                )
            },
            metrics = tracker,
            dnsIdleTimeoutMs = 100L,
            clockMs = { fakeClock.get() },
            dnsPortPredicate = { it == silentSocket.localPort }
        )

        val query = DnsPacketHelper.buildDiagnosticDnsQuery(transactionId = 0x4321)
        val raw = PacketCodec.buildIpv4UdpPacket(clientIp, 53020, loopbackIp, silentSocket.localPort, query)!!
        val ipv4 = (PacketCodec.classifyAndParse(raw, raw.size) as PacketParseResult.Ipv4).packet
        forwarder.handlePacket(ipv4, PacketCodec.parseUdp(ipv4, verifyChecksum = false)!!)

        // Advance clock past DNS idle timeout so the first poll timeout triggers recordDnsTimeout().
        fakeClock.addAndGet(500L)
        val deadline = System.currentTimeMillis() + 4_000L
        while (tracker.snapshot().dnsTimeouts == 0L && System.currentTimeMillis() < deadline) {
            Thread.sleep(50L)
        }

        val snap = tracker.snapshot()
        assertEquals(1L, snap.dnsQueriesSent)
        assertEquals(0L, snap.dnsResponsesReceived)
        assertEquals(1L, snap.dnsTimeouts)
        assertEquals(0L, snap.dnsReceiveErrors)

        forwarder.closeAll()
        silentSocket.close()
    }

    @Test
    fun tcpForwarder_retransmitsSynAckOnDuplicateSynWithoutCreatingSecondSocket() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val serverDone = CountDownLatch(1)
        val serverThread = Thread {
            try {
                server.accept().use { serverDone.await(3, TimeUnit.SECONDS) }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; start() }

        val socketCreateCount = AtomicInteger(0)
        val synAckCount = AtomicInteger(0)
        val synAckLatch = CountDownLatch(2)
        val firstSynAckLatch = CountDownLatch(1)
        val synAckSeqs = CopyOnWriteArrayList<Long>()
        val tracker = VpnMetricsTracker()

        val engine = VpnForwardingEngine(
            tunInput = ByteArrayInputStream(ByteArray(0)),
            packetSink = object : EnginePacketSink {
                override fun writePacket(packet: ByteArray, length: Int): Boolean {
                    val parsed = PacketCodec.classifyAndParse(packet, length)
                    if (parsed is PacketParseResult.Ipv4) {
                        val tcp = PacketCodec.parseTcp(parsed.packet)
                        if (tcp != null && tcp.isSyn && tcp.isAck) {
                            synAckSeqs.add(tcp.sequenceNumber)
                            synAckCount.incrementAndGet()
                            firstSynAckLatch.countDown()
                            synAckLatch.countDown()
                        }
                    }
                    return true
                }
            },
            socketProtector = object : SocketProtector {
                override fun protect(socket: Socket) = true
                override fun protect(socket: DatagramSocket) = true
            },
            upstreamProvider = object : UpstreamNetworkProvider {
                override fun currentUpstream() = UpstreamBinding(
                    summary = UpstreamNetworkSummary("net-wifi", NetworkType.WIFI, "wlan0"),
                    tcpBinder = {},
                    udpBinder = {}
                )
            },
            metricsTracker = tracker,
            tcpSocketFactory = {
                socketCreateCount.incrementAndGet()
                SocketChannel.open().socket()
            }
        )

        val syn = PacketCodec.buildIpv4TcpPacket(
            clientIp, 48300, loopbackIp, server.localPort, 7000L, 0L, TcpFlags.SYN, mssOption = 1460
        )!!
        engine.processRawPacket(syn, syn.size)
        assertTrue("Expected initial SYN+ACK", firstSynAckLatch.await(3, TimeUnit.SECONDS))

        // Send duplicate SYN while in SYN_RECEIVED.
        engine.processRawPacket(syn, syn.size)
        assertTrue("Expected retransmitted SYN+ACK", synAckLatch.await(3, TimeUnit.SECONDS))

        assertEquals(1, socketCreateCount.get())
        assertEquals(2, synAckCount.get())
        assertEquals(synAckSeqs[0], synAckSeqs[1])
        assertEquals(1L, tracker.snapshot().duplicateTcpSyns)

        serverDone.countDown()
        engine.stop()
        server.close()
        serverThread.join(1000)
    }

    @Test
    fun rateLimiter_logsInitialBurstSuppressesFloodAndBoundsKeys() {
        val limiter = VpnLog.RateLimiter(initialBurst = 2L, everyN = 5L, maxKeys = 3)
        assertEquals(1L, limiter.recordAndShouldLog("k1"))
        assertEquals(2L, limiter.recordAndShouldLog("k1"))
        assertEquals(0L, limiter.recordAndShouldLog("k1"))
        assertEquals(0L, limiter.recordAndShouldLog("k1"))
        assertEquals(5L, limiter.recordAndShouldLog("k1"))

        // Inserting more keys than maxKeys evicts LRU safely without throwing.
        assertEquals(1L, limiter.recordAndShouldLog("k2"))
        assertEquals(1L, limiter.recordAndShouldLog("k3"))
        assertEquals(1L, limiter.recordAndShouldLog("k4"))
        assertEquals(1L, limiter.recordAndShouldLog("k1")) // Evicted, restarted at 1.
    }

    @Test
    fun upstreamDiagnosticsRunner_probesConfiguredAndFallbackDnsIndependently() {
        val fallbackDns = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        val deadDnsPort = DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val tcpServer = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))

        val dnsThread = Thread {
            try {
                val buf = ByteArray(1024)
                val req = DatagramPacket(buf, buf.size)
                fallbackDns.receive(req)
                val resp = req.data.copyOf(req.length)
                resp[2] = (resp[2].toInt() or 0x80).toByte()
                resp[3] = 0x80.toByte()
                resp[6] = 0x00
                resp[7] = 0x01
                fallbackDns.send(DatagramPacket(resp, resp.size, req.address, req.port))
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; start() }
        val tcpThread = Thread {
            try {
                tcpServer.accept().use {}
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; start() }

        try {
            val report = UpstreamDiagnosticsRunner.run(
                upstreamProvider = object : UpstreamNetworkProvider {
                    override fun currentUpstream() = UpstreamBinding(
                        summary = UpstreamNetworkSummary(
                            networkId = "net-1",
                            networkType = NetworkType.WIFI,
                            interfaceName = "wlan0",
                            ipv4DnsServers = listOf("127.0.0.1"),
                            isValidated = true,
                            isDefaultNetwork = true
                        ),
                        tcpBinder = {},
                        udpBinder = {}
                    )
                },
                dnsTargetIpOverride = "127.0.0.1",
                dnsTargetPortOverride = deadDnsPort,
                dnsFallbackIpOverride = "127.0.0.1",
                dnsFallbackPortOverride = fallbackDns.localPort,
                tcpTargetIpOverride = "127.0.0.1",
                tcpTargetPortOverride = tcpServer.localPort
            )
            val byId = report.checks.associateBy { it.id }
            assertNotNull(byId["udp_dns"])
            assertNotNull(byId["udp_dns_fallback"])
            assertEquals(DiagnosticStatus.PASS, byId["udp_dns_fallback"]?.status)
            assertEquals(DiagnosticStatus.PASS, byId["tcp_connect"]?.status)
        } finally {
            fallbackDns.close()
            tcpServer.close()
            dnsThread.join(1000)
            tcpThread.join(1000)
        }
    }
}

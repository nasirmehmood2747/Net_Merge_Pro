package com.nextgenfix.netmergepro

import com.nextgenfix.netmergepro.model.DiagnosticStatus
import com.nextgenfix.netmergepro.model.NetworkType
import com.nextgenfix.netmergepro.model.UpstreamNetworkSummary
import com.nextgenfix.netmergepro.vpn.engine.DnsPacketHelper
import com.nextgenfix.netmergepro.vpn.engine.EnginePacketSink
import com.nextgenfix.netmergepro.vpn.engine.PacketCodec
import com.nextgenfix.netmergepro.vpn.engine.PacketParseResult
import com.nextgenfix.netmergepro.vpn.engine.SocketProtector
import com.nextgenfix.netmergepro.vpn.engine.StreamPacketSink
import com.nextgenfix.netmergepro.vpn.engine.TcpFlags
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
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Regression tests verifying every Phase 4 VPN forwarding bug fix:
 * - Unconnected UDP sockets receive replies from anycast/multi-homed endpoints
 * - Explicit routable DNS destination is preserved (not overridden by unreachable router DNS)
 * - Separate protectFailures, bindFailures, checksumErrors, parseErrors, tunWriteErrors counters
 * - TCP early data sent during CONNECTING is queued without dropping/desyncing clientNextSeq
 * - Failed TUN writes retry once and reset with RST instead of advancing serverSeq
 * - VpnLog safely logs structured metadata on JVM via testSink
 * - UpstreamDiagnosticsRunner verifies upstream bind, DNS, and TCP cleanly without default route
 */
class VpnDiagnosticsRegressionTest {

    private val clientIp = byteArrayOf(10, 89, 0, 2)
    private val loopbackIp = byteArrayOf(127, 0, 0, 1)

    @Test
    fun udpForwarder_usesUnconnectedSocket_preservesExplicitDns_andCountsDnsResponses() {
        val dnsServer = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        val dnsPort = dnsServer.localPort
        val serverThread = Thread {
            try {
                val buf = ByteArray(1024)
                val req = DatagramPacket(buf, buf.size)
                dnsServer.receive(req)
                // Build a valid DNS response header (QR=1, ANCOUNT=1) echoing the TX ID.
                val resp = req.data.copyOf(req.length)
                resp[2] = (resp[2].toInt() or 0x80).toByte()
                resp[3] = 0x80.toByte()
                resp[6] = 0x00
                resp[7] = 0x01
                dnsServer.send(DatagramPacket(resp, resp.size, req.address, req.port))
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; start() }

        val createdSocketRef = AtomicReference<DatagramSocket>()
        val responseLatch = CountDownLatch(1)
        val tracker = VpnMetricsTracker()

        // Configure an unreachable dummy upstream DNS (192.0.2.1); explicit dst 127.0.0.1 MUST be preserved.
        val engine = VpnForwardingEngine(
            tunInput = ByteArrayInputStream(ByteArray(0)),
            packetSink = object : EnginePacketSink {
                override fun writePacket(packet: ByteArray, length: Int): Boolean {
                    responseLatch.countDown()
                    return true
                }
            },
            socketProtector = object : SocketProtector {
                override fun protect(socket: Socket) = true
                override fun protect(socket: DatagramSocket) = true
            },
            upstreamProvider = object : UpstreamNetworkProvider {
                override fun currentUpstream() = UpstreamBinding(
                    summary = UpstreamNetworkSummary(
                        networkId = "net-wifi",
                        networkType = NetworkType.WIFI,
                        interfaceName = "wlan0",
                        ipv4DnsServers = listOf("192.0.2.1"),
                        isValidated = true,
                        isDefaultNetwork = true
                    ),
                    tcpBinder = {},
                    udpBinder = {}
                )
            },
            metricsTracker = tracker,
            udpSocketFactory = {
                DatagramSocket().also { createdSocketRef.set(it) }
            }
        )

        val query = DnsPacketHelper.buildDiagnosticDnsQuery()
        val outbound = PacketCodec.buildIpv4UdpPacket(clientIp, 53001, loopbackIp, dnsPort, query)!!
        engine.processRawPacket(outbound, outbound.size)

        assertTrue("Expected DNS response", responseLatch.await(3, TimeUnit.SECONDS))
        assertNotNull(createdSocketRef.get())
        assertFalse(
            "UDP socket must stay unconnected so anycast/multi-homed replies are not filtered",
            createdSocketRef.get().isConnected
        )

        val snap = tracker.snapshot()
        assertEquals(1L, snap.upstreamConnectionsEstablished)
        assertEquals(1L, snap.upstreamResponsesReceived)

        engine.stop()
        dnsServer.close()
        serverThread.join(1000)
    }

    @Test
    fun udpForwarder_recordsBindFailureSeparatelyFromProtectFailure() {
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
            upstreamProvider = object : UpstreamNetworkProvider {
                override fun currentUpstream() = UpstreamBinding(
                    summary = UpstreamNetworkSummary("net-1", NetworkType.WIFI),
                    tcpBinder = {},
                    udpBinder = { throw IOException("bind ENONET") }
                )
            },
            metricsTracker = tracker
        )

        val packet = PacketCodec.buildIpv4UdpPacket(
            clientIp, 54000, loopbackIp, 12345, "hi".toByteArray()
        )!!
        engine.processRawPacket(packet, packet.size)

        val snap = tracker.snapshot()
        assertEquals(0L, snap.protectFailures)
        assertEquals(1L, snap.bindFailures)
        assertEquals(1L, snap.engineErrors)
        assertEquals(1L, snap.packetsDropped)
        assertTrue(snap.lastError!!.contains("ENONET"))
        engine.stop()
    }

    @Test
    fun udpForwarder_recordsProtectFailureSeparately() {
        val tracker = VpnMetricsTracker()
        val engine = VpnForwardingEngine(
            tunInput = ByteArrayInputStream(ByteArray(0)),
            packetSink = object : EnginePacketSink {
                override fun writePacket(packet: ByteArray, length: Int) = true
            },
            socketProtector = object : SocketProtector {
                override fun protect(socket: Socket) = false
                override fun protect(socket: DatagramSocket) = false
            },
            upstreamProvider = object : UpstreamNetworkProvider {
                override fun currentUpstream() = UpstreamBinding(
                    summary = UpstreamNetworkSummary("net-1", NetworkType.WIFI),
                    tcpBinder = {},
                    udpBinder = {}
                )
            },
            metricsTracker = tracker
        )

        val packet = PacketCodec.buildIpv4UdpPacket(
            clientIp, 54001, loopbackIp, 12345, "hi".toByteArray()
        )!!
        engine.processRawPacket(packet, packet.size)

        val snap = tracker.snapshot()
        assertEquals(1L, snap.protectFailures)
        assertEquals(0L, snap.bindFailures)
        assertEquals(1L, snap.engineErrors)
        engine.stop()
    }

    @Test
    fun tcpForwarder_queuesEarlyDataBeforeConnectAndForwardsToServer() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val serverPort = server.localPort
        val receivedLatch = CountDownLatch(1)
        val received = AtomicReference<String>()

        val serverThread = Thread {
            try {
                server.accept().use { s ->
                    val buf = ByteArray(256)
                    val n = s.getInputStream().read(buf)
                    if (n > 0) {
                        received.set(String(buf, 0, n))
                        receivedLatch.countDown()
                    }
                }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; start() }

        val synAckLatch = CountDownLatch(1)
        val tracker = VpnMetricsTracker()
        val engine = VpnForwardingEngine(
            tunInput = ByteArrayInputStream(ByteArray(0)),
            packetSink = object : EnginePacketSink {
                override fun writePacket(packet: ByteArray, length: Int): Boolean {
                    val parsed = PacketCodec.classifyAndParse(packet, length)
                    if (parsed is PacketParseResult.Ipv4) {
                        val tcp = PacketCodec.parseTcp(parsed.packet)
                        if (tcp != null && tcp.isSyn && tcp.isAck) {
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
            metricsTracker = tracker
        )

        val syn = PacketCodec.buildIpv4TcpPacket(
            clientIp, 46000, loopbackIp, serverPort, 1000L, 0L, TcpFlags.SYN, mssOption = 1460
        )!!
        engine.processRawPacket(syn, syn.size)

        // Immediately send data BEFORE waiting for SYN+ACK to simulate early data in CONNECTING state.
        val earlyData = PacketCodec.buildIpv4TcpPacket(
            clientIp, 46000, loopbackIp, serverPort, 1001L, 0L,
            TcpFlags.PSH or TcpFlags.ACK, payload = "early-payload".toByteArray()
        )!!
        engine.processRawPacket(earlyData, earlyData.size)

        assertTrue("Expected SYN+ACK", synAckLatch.await(3, TimeUnit.SECONDS))
        assertTrue("Expected early queued TCP payload to arrive upstream", receivedLatch.await(3, TimeUnit.SECONDS))
        assertEquals("early-payload", received.get())

        engine.stop()
        server.close()
        serverThread.join(1000)
    }

    @Test
    fun tcpForwarder_resetsSessionWhenTunWriteFailsTwice() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val serverPort = server.localPort
        val serverDone = CountDownLatch(1)

        val serverThread = Thread {
            try {
                server.accept().use { s ->
                    s.getOutputStream().write("downstream-data".toByteArray())
                    s.getOutputStream().flush()
                    serverDone.await(3, TimeUnit.SECONDS)
                }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; start() }

        val dataWriteAttempts = AtomicInteger(0)
        val rstReceivedLatch = CountDownLatch(1)
        val tracker = VpnMetricsTracker()

        val engine = VpnForwardingEngine(
            tunInput = ByteArrayInputStream(ByteArray(0)),
            packetSink = object : EnginePacketSink {
                override fun writePacket(packet: ByteArray, length: Int): Boolean {
                    val parsed = PacketCodec.classifyAndParse(packet, length)
                    if (parsed is PacketParseResult.Ipv4) {
                        val tcp = PacketCodec.parseTcp(parsed.packet)
                        if (tcp != null) {
                            if (tcp.payloadLength > 0) {
                                dataWriteAttempts.incrementAndGet()
                                return false // Fail both TUN write attempts.
                            }
                            if (tcp.isRst) {
                                rstReceivedLatch.countDown()
                            }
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
            metricsTracker = tracker
        )

        val syn = PacketCodec.buildIpv4TcpPacket(
            clientIp, 47000, loopbackIp, serverPort, 2000L, 0L, TcpFlags.SYN, mssOption = 1460
        )!!
        engine.processRawPacket(syn, syn.size)

        assertTrue("Expected RST after repeated TUN write failure", rstReceivedLatch.await(3, TimeUnit.SECONDS))
        assertEquals(2, dataWriteAttempts.get())
        assertEquals(0, engine.tcpForwarder.activeSessionCount())
        assertTrue(tracker.snapshot().packetsDropped >= 1L)

        serverDone.countDown()
        engine.stop()
        server.close()
        serverThread.join(1000)
    }

    @Test
    fun streamPacketSink_tracksPacketsWrittenAndWriteErrors() {
        val tracker = VpnMetricsTracker()
        val okOut = ByteArrayOutputStream()
        val okSink = StreamPacketSink(okOut, tracker)
        val sample = byteArrayOf(1, 2, 3, 4)
        assertTrue(okSink.writePacket(sample, sample.size))
        assertEquals(1L, tracker.snapshot().packetsWrittenToTun)
        assertEquals(0L, tracker.snapshot().tunWriteErrors)

        val failingSink = StreamPacketSink(
            object : OutputStream() {
                override fun write(b: Int) {
                    throw IOException("EBADF")
                }
            },
            tracker
        )
        assertFalse(failingSink.writePacket(sample, sample.size))
        assertEquals(1L, tracker.snapshot().tunWriteErrors)
        assertEquals(1L, tracker.snapshot().engineErrors)
        assertTrue(tracker.snapshot().lastError!!.contains("EBADF"))
    }

    @Test
    fun engine_separatesChecksumErrorsAndParseErrors() {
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
            upstreamProvider = object : UpstreamNetworkProvider {
                override fun currentUpstream() = null
            },
            metricsTracker = tracker
        )

        // Build valid IPv4/UDP packet, then corrupt IP header checksum.
        val corrupted = PacketCodec.buildIpv4UdpPacket(clientIp, 50000, loopbackIp, 53, byteArrayOf(1, 2, 3))!!
        corrupted[10] = (corrupted[10].toInt() xor 0xFF).toByte()
        engine.processRawPacket(corrupted, corrupted.size)

        // Truncated invalid packet -> parse error.
        engine.processRawPacket(byteArrayOf(0x45, 0x00, 0x00), 3)

        val snap = tracker.snapshot()
        assertEquals(1L, snap.checksumErrors)
        assertEquals(1L, snap.parseErrors)
        assertEquals(2L, snap.packetsDropped)
    }

    @Test
    fun vpnLog_recordsStructuredMessagesWithoutThrowingOnJvm() {
        val captured = CopyOnWriteArrayList<String>()
        VpnLog.testSink = { level, msg -> captured.add("$level:$msg") }
        try {
            VpnLog.i("info-check")
            VpnLog.w("warn-check")
            VpnLog.e("err-check", IOException("boom"))
            VpnLog.d("dbg-check")
        } finally {
            VpnLog.testSink = null
        }
        assertEquals(4, captured.size)
        assertTrue(captured.any { it.startsWith("E:err-check") && it.contains("IOException: boom") })
    }

    @Test
    fun upstreamDiagnosticsRunner_passesAgainstLocalLoopbackAndReportsFailures() {
        val dnsServer = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        val tcpServer = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val dnsThread = Thread {
            try {
                val buf = ByteArray(1024)
                val req = DatagramPacket(buf, buf.size)
                dnsServer.receive(req)
                val resp = req.data.copyOf(req.length)
                resp[2] = (resp[2].toInt() or 0x80).toByte()
                resp[3] = 0x80.toByte()
                resp[6] = 0x00
                resp[7] = 0x01
                dnsServer.send(DatagramPacket(resp, resp.size, req.address, req.port))
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; start() }
        val tcpThread = Thread {
            try {
                tcpServer.accept().use { }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; start() }

        try {
            val report = UpstreamDiagnosticsRunner.run(
                upstreamProvider = object : UpstreamNetworkProvider {
                    override fun currentUpstream() = UpstreamBinding(
                        summary = UpstreamNetworkSummary(
                            networkId = "net-ok",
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
                tcpTargetIpOverride = "127.0.0.1",
                tcpTargetPortOverride = tcpServer.localPort,
                dnsTargetIpOverride = "127.0.0.1",
                dnsTargetPortOverride = dnsServer.localPort,
                dnsFallbackIpOverride = "127.0.0.1",
                dnsFallbackPortOverride = dnsServer.localPort
            )
            val byId = report.checks.associateBy { it.id }
            assertEquals(DiagnosticStatus.PASS, byId["upstream"]?.status)
            assertEquals(DiagnosticStatus.PASS, byId["dns_config"]?.status)
            assertEquals(DiagnosticStatus.PASS, byId["udp_dns"]?.status)
            assertEquals(DiagnosticStatus.PASS, byId["tcp_connect"]?.status)
            assertEquals(DiagnosticStatus.SKIPPED, byId["vpn_context"]?.status)

            // Verify null upstream reports FAIL honestly.
            val noUpstreamReport = UpstreamDiagnosticsRunner.run(
                upstreamProvider = object : UpstreamNetworkProvider {
                    override fun currentUpstream() = null
                }
            )
            assertEquals(DiagnosticStatus.FAIL, noUpstreamReport.checks.first().status)

            // Verify bind failures report FAIL honestly.
            val bindFailReport = UpstreamDiagnosticsRunner.run(
                upstreamProvider = object : UpstreamNetworkProvider {
                    override fun currentUpstream() = UpstreamBinding(
                        summary = UpstreamNetworkSummary("net-bad", NetworkType.MOBILE),
                        tcpBinder = { throw IOException("tcp bind denied") },
                        udpBinder = { throw IOException("udp bind denied") }
                    )
                },
                tcpTargetIpOverride = "127.0.0.1",
                tcpTargetPortOverride = tcpServer.localPort,
                dnsTargetIpOverride = "127.0.0.1",
                dnsTargetPortOverride = dnsServer.localPort,
                dnsFallbackIpOverride = "127.0.0.1",
                dnsFallbackPortOverride = dnsServer.localPort
            )
            val badById = bindFailReport.checks.associateBy { it.id }
            assertEquals(DiagnosticStatus.FAIL, badById["udp_dns"]?.status)
            assertEquals(DiagnosticStatus.FAIL, badById["tcp_connect"]?.status)
            assertEquals(DiagnosticStatus.WARN, badById["dns_config"]?.status)
        } finally {
            dnsServer.close()
            tcpServer.close()
            dnsThread.join(1000)
            tcpThread.join(1000)
        }
    }
}

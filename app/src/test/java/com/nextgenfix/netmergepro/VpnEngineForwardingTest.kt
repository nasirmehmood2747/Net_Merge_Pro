package com.nextgenfix.netmergepro

import com.nextgenfix.netmergepro.model.NetworkType
import com.nextgenfix.netmergepro.model.UpstreamNetworkSummary
import com.nextgenfix.netmergepro.vpn.engine.EnginePacketSink
import com.nextgenfix.netmergepro.vpn.engine.PacketCodec
import com.nextgenfix.netmergepro.vpn.engine.PacketParseResult
import com.nextgenfix.netmergepro.vpn.engine.SocketProtector
import com.nextgenfix.netmergepro.vpn.engine.TcpFlags
import com.nextgenfix.netmergepro.vpn.engine.UpstreamBinding
import com.nextgenfix.netmergepro.vpn.engine.UpstreamNetworkProvider
import com.nextgenfix.netmergepro.vpn.engine.VpnForwardingEngine
import com.nextgenfix.netmergepro.vpn.engine.VpnMetricsTracker
import org.junit.Assert.assertArrayEquals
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class VpnEngineForwardingTest {

    private val clientIp = byteArrayOf(10, 89, 0, 2)
    private val loopbackIp = byteArrayOf(127, 0, 0, 1)

    @Test
    fun udpForwarder_protectsAndBindsBeforeConnect_andForwardsEchoResponse() {
        val echoServer = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        val echoPort = echoServer.localPort
        val serverThread = Thread {
            try {
                val buf = ByteArray(1024)
                val req = DatagramPacket(buf, buf.size)
                echoServer.receive(req)
                val reply = DatagramPacket(req.data, req.length, req.address, req.port)
                echoServer.send(reply)
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; start() }

        val events = CopyOnWriteArrayList<String>()
        val responseLatch = CountDownLatch(1)
        val capturedPackets = CopyOnWriteArrayList<ByteArray>()

        val sink = object : EnginePacketSink {
            override fun writePacket(packet: ByteArray, length: Int): Boolean {
                capturedPackets.add(packet.copyOf(length))
                responseLatch.countDown()
                return true
            }
        }
        val protector = object : SocketProtector {
            override fun protect(socket: Socket): Boolean {
                events.add("protect_tcp")
                return true
            }
            override fun protect(socket: DatagramSocket): Boolean {
                events.add("protect_udp")
                return true
            }
        }
        val summary = UpstreamNetworkSummary(
            networkId = "net-1",
            networkType = NetworkType.WIFI,
            interfaceName = "wlan0",
            ipv4DnsServers = emptyList(),
            isValidated = true,
            isDefaultNetwork = true
        )
        val binding = UpstreamBinding(
            summary = summary,
            tcpBinder = { events.add("bind_tcp") },
            udpBinder = { events.add("bind_udp") }
        )
        val upstreamProvider = object : UpstreamNetworkProvider {
            override fun currentUpstream() = binding
        }

        val tracker = VpnMetricsTracker()
        val engine = VpnForwardingEngine(
            tunInput = ByteArrayInputStream(ByteArray(0)),
            packetSink = sink,
            socketProtector = protector,
            upstreamProvider = upstreamProvider,
            metricsTracker = tracker
        )

        val payload = "udp-echo-test".toByteArray()
        val outbound = PacketCodec.buildIpv4UdpPacket(
            srcIp = clientIp,
            srcPort = 51000,
            dstIp = loopbackIp,
            dstPort = echoPort,
            payload = payload
        )!!

        engine.processRawPacket(outbound, outbound.size)

        assertTrue("Expected UDP echo response within 3s", responseLatch.await(3, TimeUnit.SECONDS))
        assertEquals(listOf("protect_udp", "bind_udp"), events)

        val responseRaw = capturedPackets.first()
        val parsed = PacketCodec.classifyAndParse(responseRaw, responseRaw.size, verifyChecksum = true)
        val ipv4 = (parsed as PacketParseResult.Ipv4).packet
        val udp = PacketCodec.parseUdp(ipv4, verifyChecksum = true)!!
        assertEquals(echoPort, udp.sourcePort)
        assertEquals(51000, udp.destinationPort)
        assertArrayEquals(
            payload,
            ipv4.rawBytes.copyOfRange(udp.payloadOffset, udp.payloadOffset + udp.payloadLength)
        )

        val metrics = tracker.snapshot()
        assertEquals(1L, metrics.packetsReceived)
        assertEquals(1L, metrics.tunPacketsReceived)
        assertEquals(1L, metrics.ipv4PacketsReceived)
        assertEquals(1L, metrics.udpPacketsReceived)
        assertEquals(1L, metrics.packetsAccepted)
        assertEquals(1L, metrics.upstreamConnectionsEstablished)
        assertEquals(1L, metrics.upstreamResponsesReceived)
        assertEquals(2L, metrics.packetsForwarded) // 1 outbound + 1 inbound response
        assertTrue(metrics.bytesReceived > 0L)
        assertTrue(metrics.bytesTransmitted > 0L)

        // Losing the upstream network cleanly closes active UDP sessions.
        engine.onUpstreamNetworkLost("net-1")
        assertEquals(0, engine.udpForwarder.activeSessionCount())

        engine.stop()
        echoServer.close()
        serverThread.join(1000)
    }

    @Test
    fun udpForwarder_rejectsAndDropsWhenProtectFails() {
        val droppedEvents = CopyOnWriteArrayList<String>()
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
                    tcpBinder = { droppedEvents.add("bind_tcp_should_not_run") },
                    udpBinder = { droppedEvents.add("bind_udp_should_not_run") }
                )
            },
            metricsTracker = tracker
        )

        val dnsQuery = byteArrayOf(0x11, 0x22, 0x01, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0)
        val packet = PacketCodec.buildIpv4UdpPacket(clientIp, 52000, loopbackIp, 53, dnsQuery)!!
        engine.processRawPacket(packet, packet.size)

        assertTrue("bindSocket must NEVER run if protect() fails", droppedEvents.isEmpty())
        assertEquals(0L, tracker.snapshot().dnsRequestCount)
        assertEquals(0L, tracker.snapshot().dnsQueriesSent)
        assertEquals(1L, tracker.snapshot().protectFailures)
        assertEquals(1L, tracker.snapshot().packetsDropped)
        assertEquals(1L, tracker.snapshot().engineErrors)
        assertEquals(0, engine.udpForwarder.activeSessionCount())

        engine.stop()
    }

    @Test
    fun tcpForwarder_completesHandshakeForwardsDataAndRespectsNetworkLoss() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val serverPort = server.localPort
        val receivedOnServer = AtomicReference<String>()
        val serverDone = CountDownLatch(1)

        val serverThread = Thread {
            try {
                server.accept().use { accepted ->
                    val buf = ByteArray(1024)
                    val read = accepted.getInputStream().read(buf)
                    if (read > 0) {
                        receivedOnServer.set(String(buf, 0, read))
                        accepted.getOutputStream().write("world".toByteArray())
                        accepted.getOutputStream().flush()
                    }
                    serverDone.await(3, TimeUnit.SECONDS)
                }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; start() }

        val events = CopyOnWriteArrayList<String>()
        val synAckLatch = CountDownLatch(1)
        val dataLatch = CountDownLatch(1)
        val serverSeqRef = AtomicReference<Long>(0L)
        val clientPackets = CopyOnWriteArrayList<ByteArray>()

        val sink = object : EnginePacketSink {
            override fun writePacket(packet: ByteArray, length: Int): Boolean {
                val copy = packet.copyOf(length)
                clientPackets.add(copy)
                val parsed = PacketCodec.classifyAndParse(copy, copy.size, verifyChecksum = true)
                if (parsed is PacketParseResult.Ipv4) {
                    val tcp = PacketCodec.parseTcp(parsed.packet)
                    if (tcp != null) {
                        if (tcp.isSyn && tcp.isAck) {
                            serverSeqRef.set(tcp.sequenceNumber)
                            synAckLatch.countDown()
                        } else if (tcp.payloadLength > 0) {
                            dataLatch.countDown()
                        }
                    }
                }
                return true
            }
        }

        val tracker = VpnMetricsTracker()
        val engine = VpnForwardingEngine(
            tunInput = ByteArrayInputStream(ByteArray(0)),
            packetSink = sink,
            socketProtector = object : SocketProtector {
                override fun protect(socket: Socket): Boolean {
                    events.add("protect_tcp")
                    return true
                }
                override fun protect(socket: DatagramSocket) = true
            },
            upstreamProvider = object : UpstreamNetworkProvider {
                override fun currentUpstream() = UpstreamBinding(
                    summary = UpstreamNetworkSummary("net-eth", NetworkType.ETHERNET, "eth0"),
                    tcpBinder = { events.add("bind_tcp") },
                    udpBinder = {}
                )
            },
            metricsTracker = tracker
        )

        val syn = PacketCodec.buildIpv4TcpPacket(
            srcIp = clientIp,
            srcPort = 45000,
            dstIp = loopbackIp,
            dstPort = serverPort,
            sequenceNumber = 100L,
            acknowledgmentNumber = 0L,
            flags = TcpFlags.SYN,
            mssOption = 1460
        )!!
        engine.processRawPacket(syn, syn.size)
        assertTrue("Expected SYN+ACK", synAckLatch.await(3, TimeUnit.SECONDS))
        assertEquals(listOf("protect_tcp", "bind_tcp"), events)

        val ack = PacketCodec.buildIpv4TcpPacket(
            srcIp = clientIp,
            srcPort = 45000,
            dstIp = loopbackIp,
            dstPort = serverPort,
            sequenceNumber = 101L,
            acknowledgmentNumber = serverSeqRef.get() + 1L,
            flags = TcpFlags.ACK
        )!!
        engine.processRawPacket(ack, ack.size)

        val data = PacketCodec.buildIpv4TcpPacket(
            srcIp = clientIp,
            srcPort = 45000,
            dstIp = loopbackIp,
            dstPort = serverPort,
            sequenceNumber = 101L,
            acknowledgmentNumber = serverSeqRef.get() + 1L,
            flags = TcpFlags.PSH or TcpFlags.ACK,
            payload = "hello".toByteArray()
        )!!
        engine.processRawPacket(data, data.size)
        assertTrue("Expected echoed TCP payload", dataLatch.await(3, TimeUnit.SECONDS))
        assertEquals("hello", receivedOnServer.get())

        val hasWorld = clientPackets.any { raw ->
            val ipv4 = (PacketCodec.classifyAndParse(raw, raw.size) as? PacketParseResult.Ipv4)?.packet
                ?: return@any false
            val tcp = PacketCodec.parseTcp(ipv4) ?: return@any false
            tcp.payloadLength == 5 &&
                String(ipv4.rawBytes, tcp.payloadOffset, tcp.payloadLength) == "world"
        }
        assertTrue("Expected 'world' response from upstream TCP server", hasWorld)

        // Losing upstream closes session cleanly.
        engine.onUpstreamNetworkLost("net-eth")
        assertEquals(0, engine.tcpForwarder.activeSessionCount())

        serverDone.countDown()
        engine.stop()
        server.close()
        serverThread.join(1000)
    }

    @Test
    fun engine_dropsIpv6AndUnsupportedProtocols_andFailsStartWithoutUpstream() {
        val tracker = VpnMetricsTracker()
        val noUpstreamEngine = VpnForwardingEngine(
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

        assertTrue(noUpstreamEngine.start().isFailure)
        assertFalse(tracker.snapshot().isRunning)

        // Verify IPv6 header is honestly dropped & counted.
        val ipv6 = ByteArray(40)
        ipv6[0] = 0x60
        noUpstreamEngine.processRawPacket(ipv6, ipv6.size)
        assertEquals(1L, tracker.snapshot().ipv6PacketsDropped)
        assertEquals(1L, tracker.snapshot().packetsDropped)

        // Malformed packet dropped.
        noUpstreamEngine.processRawPacket(byteArrayOf(0x45, 0x00), 2)
        assertEquals(2L, tracker.snapshot().packetsDropped)
        assertNotNull(tracker.snapshot())
    }
}

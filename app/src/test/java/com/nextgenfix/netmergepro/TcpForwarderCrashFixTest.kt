package com.nextgenfix.netmergepro

import com.nextgenfix.netmergepro.model.NetworkType
import com.nextgenfix.netmergepro.model.UpstreamNetworkSummary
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.nio.channels.IllegalBlockingModeException
import java.nio.channels.SocketChannel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Regression tests for the physical-device TcpForwarder IllegalBlockingModeException crash:
 * - Pre-configured non-blocking SocketChannel performs full-duplex connect/write/read without
 *   wrapping in Channels.newOutputStream() / SocketAdaptor streams.
 * - Plain blocking java.net.Socket (channel == null) continues working under BLOCKING_SOCKET path.
 * - Concurrent non-blocking TCP sessions preserve payload integrity without duplication or loss.
 * - Mid-write peer closure tears down cleanly without crashing worker threads.
 * - Unexpected runtime exceptions (including IllegalBlockingModeException) inside a single TCP or
 *   UDP worker are isolated, logged with metadata, recorded in metrics, and never break other
 *   concurrent sessions.
 */
class TcpForwarderCrashFixTest {

    private val clientIp = byteArrayOf(10, 89, 0, 2)
    private val loopbackIp = byteArrayOf(127, 0, 0, 1)
    private val capturedLogs = CopyOnWriteArrayList<Pair<String, String>>()

    @Before
    fun setUp() {
        capturedLogs.clear()
        VpnLog.testSink = { level, message -> capturedLogs.add(level to message) }
    }

    @After
    fun tearDown() {
        VpnLog.testSink = null
    }

    @Test
    fun nonBlockingSocketChannel_connectsWritesMultipleChunksAndReadsEchoWithoutIllegalBlockingMode() {
        val echoServer = startEchoServer()
        val tracker = VpnMetricsTracker()
        val lifecycle = CopyOnWriteArrayList<String>()
        val channelPresentAtProtect = AtomicReference(false)
        val synAckLatch = CountDownLatch(1)
        val rstSeen = AtomicReference(false)
        val received = ByteArrayOutputStream()
        val chunks = listOf(
            "first-chunk-0123456789|".toByteArray(),
            "second-chunk-abcdefghi|".toByteArray(),
            "third-chunk-END".toByteArray()
        )
        val expected = chunks.fold(ByteArray(0)) { acc, next -> acc + next }
        val allEchoedLatch = CountDownLatch(1)
        val sinkLock = Any()

        val forwarder = TcpForwarder(
            packetSink = object : EnginePacketSink {
                override fun writePacket(packet: ByteArray, length: Int): Boolean {
                    val parsed = PacketCodec.classifyAndParse(packet, length) as? PacketParseResult.Ipv4 ?: return true
                    val tcp = PacketCodec.parseTcp(parsed.packet) ?: return true
                    if (tcp.isSyn && tcp.isAck) synAckLatch.countDown()
                    if (tcp.isRst) rstSeen.set(true)
                    if (tcp.payloadLength > 0) {
                        synchronized(sinkLock) {
                            received.write(parsed.packet.rawBytes, tcp.payloadOffset, tcp.payloadLength)
                            if (received.size() >= expected.size) {
                                allEchoedLatch.countDown()
                            }
                        }
                    }
                    return true
                }
            },
            socketProtector = object : SocketProtector {
                override fun protect(socket: Socket): Boolean {
                    channelPresentAtProtect.set(socket.channel != null && !socket.isClosed && !socket.isConnected)
                    lifecycle.add("protect")
                    return true
                }

                override fun protect(socket: DatagramSocket) = true
            },
            upstreamProvider = singleUpstream("net-wifi", NetworkType.WIFI) {
                lifecycle.add("bind")
            },
            metrics = tracker,
            socketFactory = {
                SocketChannel.open().also { it.configureBlocking(false) }.socket()
            }
        )

        try {
            val clientPort = 49100
            var clientSeq = 1000L
            sendTcp(forwarder, clientPort, echoServer.port, clientSeq, 0L, TcpFlags.SYN, mssOption = 1400)
            clientSeq += 1L

            assertTrue("Expected SYN+ACK for non-blocking SocketChannel", synAckLatch.await(3, TimeUnit.SECONDS))
            assertTrue("Expected channel != null at protect()", channelPresentAtProtect.get())
            assertEquals(listOf("protect", "bind"), lifecycle)

            // Complete handshake ACK
            sendTcp(forwarder, clientPort, echoServer.port, clientSeq, 0L, TcpFlags.ACK)

            for (chunk in chunks) {
                sendTcp(forwarder, clientPort, echoServer.port, clientSeq, 0L, TcpFlags.PSH or TcpFlags.ACK, payload = chunk)
                clientSeq += chunk.size.toLong()
            }

            assertTrue("Expected all echoed bytes from non-blocking SocketChannel", allEchoedLatch.await(4, TimeUnit.SECONDS))
            assertArrayEquals(expected, received.toByteArray())
            assertEquals(false, rstSeen.get())
            assertEquals(0L, tracker.snapshot().engineErrors)
            assertTrue(
                "Unexpected IllegalBlockingModeException in logs: $capturedLogs",
                capturedLogs.none { it.second.contains("IllegalBlockingModeException") }
            )
        } finally {
            forwarder.closeAll()
            echoServer.close()
        }
    }

    @Test
    fun plainBlockingSocket_withoutChannel_completesEchoRoundTrip() {
        val echoServer = startEchoServer()
        val tracker = VpnMetricsTracker()
        val synAckLatch = CountDownLatch(1)
        val received = ByteArrayOutputStream()
        val payload = "plain-blocking-socket-echo-test".toByteArray()
        val echoLatch = CountDownLatch(1)
        val sinkLock = Any()

        val forwarder = TcpForwarder(
            packetSink = object : EnginePacketSink {
                override fun writePacket(packet: ByteArray, length: Int): Boolean {
                    val parsed = PacketCodec.classifyAndParse(packet, length) as? PacketParseResult.Ipv4 ?: return true
                    val tcp = PacketCodec.parseTcp(parsed.packet) ?: return true
                    if (tcp.isSyn && tcp.isAck) synAckLatch.countDown()
                    if (tcp.payloadLength > 0) {
                        synchronized(sinkLock) {
                            received.write(parsed.packet.rawBytes, tcp.payloadOffset, tcp.payloadLength)
                            if (received.size() >= payload.size) echoLatch.countDown()
                        }
                    }
                    return true
                }
            },
            socketProtector = noopProtector(),
            upstreamProvider = singleUpstream("net-eth", NetworkType.ETHERNET),
            metrics = tracker,
            socketFactory = { Socket() } // channel == null -> BLOCKING_SOCKET path
        )

        try {
            val clientPort = 49150
            sendTcp(forwarder, clientPort, echoServer.port, 500L, 0L, TcpFlags.SYN, mssOption = 1400)
            assertTrue("Expected SYN+ACK for plain blocking socket", synAckLatch.await(3, TimeUnit.SECONDS))
            sendTcp(forwarder, clientPort, echoServer.port, 501L, 0L, TcpFlags.ACK)
            sendTcp(forwarder, clientPort, echoServer.port, 501L, 0L, TcpFlags.PSH or TcpFlags.ACK, payload = payload)

            assertTrue("Expected echoed payload on plain blocking socket", echoLatch.await(4, TimeUnit.SECONDS))
            assertArrayEquals(payload, received.toByteArray())
            assertEquals(0L, tracker.snapshot().engineErrors)
        } finally {
            forwarder.closeAll()
            echoServer.close()
        }
    }

    @Test
    fun concurrentTcpSessions_nonBlockingChannels_transferWithoutCorruptionOrDuplication() {
        val echoServer = startEchoServer()
        val tracker = VpnMetricsTracker()
        val sessionCount = 6
        val synAckLatches = ConcurrentHashMap<Int, CountDownLatch>()
        val echoLatches = ConcurrentHashMap<Int, CountDownLatch>()
        val receivedByPort = ConcurrentHashMap<Int, ByteArrayOutputStream>()
        val expectedByPort = ConcurrentHashMap<Int, ByteArray>()

        val basePort = 49200
        for (i in 0 until sessionCount) {
            val port = basePort + i
            synAckLatches[port] = CountDownLatch(1)
            echoLatches[port] = CountDownLatch(1)
            receivedByPort[port] = ByteArrayOutputStream()
            val marker = "session-$i-${"X".repeat(120 + i * 37)}-end".toByteArray()
            expectedByPort[port] = marker + marker
        }

        val forwarder = TcpForwarder(
            packetSink = object : EnginePacketSink {
                override fun writePacket(packet: ByteArray, length: Int): Boolean {
                    val parsed = PacketCodec.classifyAndParse(packet, length) as? PacketParseResult.Ipv4 ?: return true
                    val tcp = PacketCodec.parseTcp(parsed.packet) ?: return true
                    val port = tcp.destinationPort
                    if (tcp.isSyn && tcp.isAck) synAckLatches[port]?.countDown()
                    if (tcp.payloadLength > 0) {
                        val out = receivedByPort[port] ?: return true
                        val expectedLen = expectedByPort[port]?.size ?: return true
                        synchronized(out) {
                            out.write(parsed.packet.rawBytes, tcp.payloadOffset, tcp.payloadLength)
                            if (out.size() >= expectedLen) echoLatches[port]?.countDown()
                        }
                    }
                    return true
                }
            },
            socketProtector = noopProtector(),
            upstreamProvider = singleUpstream("net-wifi", NetworkType.WIFI),
            metrics = tracker,
            socketFactory = { SocketChannel.open().also { it.configureBlocking(false) }.socket() }
        )

        val senders = Executors.newFixedThreadPool(sessionCount)
        try {
            for (i in 0 until sessionCount) {
                val port = basePort + i
                senders.execute {
                    val full = expectedByPort.getValue(port)
                    val mid = full.size / 2
                    val part1 = full.copyOfRange(0, mid)
                    val part2 = full.copyOfRange(mid, full.size)
                    var seq = 2000L + i * 100L
                    sendTcp(forwarder, port, echoServer.port, seq, 0L, TcpFlags.SYN, mssOption = 1400)
                    seq += 1L
                    if (synAckLatches.getValue(port).await(4, TimeUnit.SECONDS)) {
                        sendTcp(forwarder, port, echoServer.port, seq, 0L, TcpFlags.ACK)
                        sendTcp(forwarder, port, echoServer.port, seq, 0L, TcpFlags.PSH or TcpFlags.ACK, payload = part1)
                        seq += part1.size.toLong()
                        sendTcp(forwarder, port, echoServer.port, seq, 0L, TcpFlags.PSH or TcpFlags.ACK, payload = part2)
                    }
                }
            }

            for (i in 0 until sessionCount) {
                val port = basePort + i
                assertTrue("Session $port did not echo full payload", echoLatches.getValue(port).await(6, TimeUnit.SECONDS))
                assertArrayEquals(
                    "Payload mismatch for session $port",
                    expectedByPort.getValue(port),
                    receivedByPort.getValue(port).toByteArray()
                )
            }
            assertEquals(0L, tracker.snapshot().engineErrors)
        } finally {
            senders.shutdownNow()
            forwarder.closeAll()
            echoServer.close()
        }
    }

    @Test
    fun upstreamCloseDuringActiveWrites_terminatesCleanlyWithoutWorkerCrash() {
        val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val serverAccepted = CountDownLatch(1)
        val serverThread = Thread {
            try {
                server.accept().use { accepted ->
                    serverAccepted.countDown()
                    // Close immediately after accept to provoke peer teardown during client writes.
                    accepted.setSoLinger(true, 0)
                }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; start() }

        val tracker = VpnMetricsTracker()
        val synAckLatch = CountDownLatch(1)
        val closedLatch = CountDownLatch(1)

        val forwarder = TcpForwarder(
            packetSink = object : EnginePacketSink {
                override fun writePacket(packet: ByteArray, length: Int): Boolean {
                    val parsed = PacketCodec.classifyAndParse(packet, length) as? PacketParseResult.Ipv4 ?: return true
                    val tcp = PacketCodec.parseTcp(parsed.packet) ?: return true
                    if (tcp.isSyn && tcp.isAck) synAckLatch.countDown()
                    if (tcp.isFin || tcp.isRst) closedLatch.countDown()
                    return true
                }
            },
            socketProtector = noopProtector(),
            upstreamProvider = singleUpstream("net-cell", NetworkType.MOBILE),
            metrics = tracker,
            socketFactory = { SocketChannel.open().also { it.configureBlocking(false) }.socket() }
        )

        try {
            val clientPort = 49300
            var seq = 3000L
            sendTcp(forwarder, clientPort, server.localPort, seq, 0L, TcpFlags.SYN, mssOption = 1400)
            seq += 1L
            assertTrue("Expected SYN+ACK", synAckLatch.await(3, TimeUnit.SECONDS))
            assertTrue("Expected server accept", serverAccepted.await(3, TimeUnit.SECONDS))

            sendTcp(forwarder, clientPort, server.localPort, seq, 0L, TcpFlags.ACK)
            repeat(5) { idx ->
                val data = ByteArray(1024) { (idx + it).toByte() }
                sendTcp(forwarder, clientPort, server.localPort, seq, 0L, TcpFlags.PSH or TcpFlags.ACK, payload = data)
                seq += data.size.toLong()
            }

            assertTrue("Expected FIN or RST after peer closed", closedLatch.await(4, TimeUnit.SECONDS))
            assertTrue(
                "IllegalBlockingModeException must never occur on peer close: $capturedLogs",
                capturedLogs.none { it.second.contains("IllegalBlockingModeException") }
            )
        } finally {
            forwarder.closeAll()
            server.close()
            serverThread.join(1000)
        }
    }

    @Test
    fun workerFailureIsolation_illegalBlockingModeInOneSession_doesNotAffectHealthySession() {
        val echoServer = startEchoServer()
        val tracker = VpnMetricsTracker()
        val badPort = 49401
        val goodPort = 49402
        val badSynAck = CountDownLatch(1)
        val badRst = CountDownLatch(1)
        val goodSynAck = CountDownLatch(1)
        val goodEcho = CountDownLatch(1)
        val goodReceived = ByteArrayOutputStream()
        val goodPayload = "healthy-concurrent-session-survives-worker-exception".toByteArray()
        val factoryCalls = AtomicInteger(0)

        val forwarder = TcpForwarder(
            packetSink = object : EnginePacketSink {
                override fun writePacket(packet: ByteArray, length: Int): Boolean {
                    val parsed = PacketCodec.classifyAndParse(packet, length) as? PacketParseResult.Ipv4 ?: return true
                    val tcp = PacketCodec.parseTcp(parsed.packet) ?: return true
                    when (tcp.destinationPort) {
                        badPort -> {
                            if (tcp.isSyn && tcp.isAck) badSynAck.countDown()
                            if (tcp.isRst) badRst.countDown()
                        }
                        goodPort -> {
                            if (tcp.isSyn && tcp.isAck) goodSynAck.countDown()
                            if (tcp.payloadLength > 0) {
                                synchronized(goodReceived) {
                                    goodReceived.write(parsed.packet.rawBytes, tcp.payloadOffset, tcp.payloadLength)
                                    if (goodReceived.size() >= goodPayload.size) goodEcho.countDown()
                                }
                            }
                        }
                    }
                    return true
                }
            },
            socketProtector = noopProtector(),
            upstreamProvider = singleUpstream("net-wifi", NetworkType.WIFI),
            metrics = tracker,
            socketFactory = {
                if (factoryCalls.getAndIncrement() == 0) {
                    // Simulate a throwing write worker (e.g., IllegalBlockingModeException inside Channels.writeFully).
                    object : Socket() {
                        private val closedFlag = AtomicReference(false)
                        override fun connect(endpoint: SocketAddress?, timeout: Int) = Unit
                        override fun isConnected(): Boolean = false
                        override fun isClosed(): Boolean = closedFlag.get()
                        override fun close() { closedFlag.set(true) }
                        override fun getInputStream(): InputStream = object : InputStream() {
                            override fun read(): Int {
                                Thread.sleep(200)
                                return -1
                            }
                        }
                        override fun getOutputStream(): OutputStream = object : OutputStream() {
                            override fun write(b: Int) {
                                throw IllegalBlockingModeException()
                            }
                            override fun write(b: ByteArray, off: Int, len: Int) {
                                throw IllegalBlockingModeException()
                            }
                        }
                    }
                } else {
                    SocketChannel.open().also { it.configureBlocking(false) }.socket()
                }
            }
        )

        try {
            sendTcp(forwarder, badPort, echoServer.port, 4000L, 0L, TcpFlags.SYN, mssOption = 1400)
            assertTrue("Expected SYN+ACK for failing session", badSynAck.await(3, TimeUnit.SECONDS))

            sendTcp(forwarder, goodPort, echoServer.port, 5000L, 0L, TcpFlags.SYN, mssOption = 1400)
            assertTrue("Expected SYN+ACK for healthy session", goodSynAck.await(3, TimeUnit.SECONDS))

            // Trigger IllegalBlockingModeException in session 1 writer thread
            sendTcp(forwarder, badPort, echoServer.port, 4001L, 0L, TcpFlags.PSH or TcpFlags.ACK, payload = "boom".toByteArray())
            // Meanwhile session 2 transfers normally
            sendTcp(forwarder, goodPort, echoServer.port, 5001L, 0L, TcpFlags.PSH or TcpFlags.ACK, payload = goodPayload)

            assertTrue("Failing session should send RST on worker exception", badRst.await(4, TimeUnit.SECONDS))
            assertTrue("Healthy concurrent session should complete echo uninterrupted", goodEcho.await(4, TimeUnit.SECONDS))
            assertArrayEquals(goodPayload, goodReceived.toByteArray())

            assertTrue("Expected engineErrors >= 1", tracker.snapshot().engineErrors >= 1L)
            val isolatedLog = capturedLogs.firstOrNull { (level, msg) ->
                level == "E" &&
                    msg.contains("TCP worker failure isolated") &&
                    msg.contains("id=tcp-") &&
                    msg.contains("dst=127.0.0.1:${echoServer.port}") &&
                    msg.contains("netId=net-wifi") &&
                    msg.contains("IllegalBlockingModeException")
            }
            assertTrue("Expected structured isolated worker error log, got: $capturedLogs", isolatedLog != null)
        } finally {
            forwarder.closeAll()
            echoServer.close()
        }
    }

    @Test
    fun udpForwarder_workerFailureIsolated_onUnexpectedRuntimeException() {
        val tracker = VpnMetricsTracker()
        val udpForwarder = UdpForwarder(
            packetSink = object : EnginePacketSink {
                override fun writePacket(packet: ByteArray, length: Int) = true
            },
            socketProtector = noopProtector(),
            upstreamProvider = singleUpstream("net-wifi", NetworkType.WIFI),
            metrics = tracker,
            socketFactory = {
                object : DatagramSocket() {
                    override fun send(p: DatagramPacket?) = Unit
                    override fun receive(p: DatagramPacket?) {
                        throw IllegalBlockingModeException()
                    }
                }
            }
        )

        try {
            val raw = PacketCodec.buildIpv4UdpPacket(clientIp, 53500, loopbackIp, 5353, byteArrayOf(1, 2, 3, 4))!!
            val ipv4 = (PacketCodec.classifyAndParse(raw, raw.size) as PacketParseResult.Ipv4).packet
            udpForwarder.handlePacket(ipv4, PacketCodec.parseUdp(ipv4, verifyChecksum = false)!!)

            val deadline = System.currentTimeMillis() + 3000L
            while (System.currentTimeMillis() < deadline && tracker.snapshot().engineErrors == 0L) {
                Thread.sleep(25L)
            }
            assertTrue("Expected UDP worker failure to increment engineErrors", tracker.snapshot().engineErrors >= 1L)
            val isolatedLog = capturedLogs.firstOrNull { (level, msg) ->
                level == "E" &&
                    msg.contains("UDP worker failure isolated") &&
                    msg.contains("id=udp-") &&
                    msg.contains("netId=net-wifi") &&
                    msg.contains("IllegalBlockingModeException")
            }
            assertTrue("Expected structured UDP worker isolation log, got: $capturedLogs", isolatedLog != null)
            assertEquals(0, udpForwarder.activeSessionCount())
        } finally {
            udpForwarder.closeAll()
        }
    }

    private fun sendTcp(
        forwarder: TcpForwarder,
        clientPort: Int,
        serverPort: Int,
        seq: Long,
        ack: Long,
        flags: Int,
        payload: ByteArray = ByteArray(0),
        mssOption: Int? = null
    ) {
        val raw = PacketCodec.buildIpv4TcpPacket(
            srcIp = clientIp,
            srcPort = clientPort,
            dstIp = loopbackIp,
            dstPort = serverPort,
            sequenceNumber = seq,
            acknowledgmentNumber = ack,
            flags = flags,
            windowSize = 65535,
            mssOption = mssOption,
            payload = payload,
            payloadOffset = 0,
            payloadLength = payload.size
        )!!
        val ipv4 = (PacketCodec.classifyAndParse(raw, raw.size) as PacketParseResult.Ipv4).packet
        forwarder.handlePacket(ipv4, PacketCodec.parseTcp(ipv4)!!)
    }

    private fun noopProtector() = object : SocketProtector {
        override fun protect(socket: Socket) = true
        override fun protect(socket: DatagramSocket) = true
    }

    private fun singleUpstream(
        networkId: String,
        networkType: NetworkType,
        onBindTcp: () -> Unit = {}
    ) = object : UpstreamNetworkProvider {
        override fun currentUpstream() = UpstreamBinding(
            summary = UpstreamNetworkSummary(networkId, networkType, "test0"),
            tcpBinder = { onBindTcp() },
            udpBinder = {}
        )
    }

    private class EchoServer(val serverSocket: ServerSocket) {
        val port: Int get() = serverSocket.localPort
        private val pool = Executors.newCachedThreadPool { r ->
            Thread(r, "test-echo-server").apply { isDaemon = true }
        }
        @Volatile
        private var running = true

        init {
            pool.execute {
                while (running) {
                    try {
                        val client = serverSocket.accept()
                        pool.execute {
                            client.use { s ->
                                val input = s.getInputStream()
                                val output = s.getOutputStream()
                                val buf = ByteArray(4096)
                                while (running) {
                                    val n = input.read(buf)
                                    if (n <= 0) break
                                    output.write(buf, 0, n)
                                    output.flush()
                                }
                            }
                        }
                    } catch (_: Exception) {
                        if (running) break
                    }
                }
            }
        }

        fun close() {
            running = false
            try {
                serverSocket.close()
            } catch (_: Exception) {
            }
            pool.shutdownNow()
        }
    }

    private fun startEchoServer(): EchoServer {
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
        return EchoServer(ss)
    }
}

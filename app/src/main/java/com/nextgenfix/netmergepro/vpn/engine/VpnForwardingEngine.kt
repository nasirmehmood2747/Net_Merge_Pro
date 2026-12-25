package com.nextgenfix.netmergepro.vpn.engine

import com.nextgenfix.netmergepro.model.ActiveConnectionInfo
import com.nextgenfix.netmergepro.model.UpstreamNetworkSummary
import com.nextgenfix.netmergepro.model.VpnEngineMetrics
import kotlinx.coroutines.flow.StateFlow
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramSocket
import java.net.Socket
import java.nio.channels.DatagramChannel
import java.nio.channels.SocketChannel
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Thread-safe TUN packet writer backed by an [OutputStream] with diagnostic counters and logging.
 */
class StreamPacketSink(
    private val outputStream: OutputStream,
    private val metrics: VpnMetricsTracker
) : EnginePacketSink {
    private val writeLock = Any()

    override fun writePacket(packet: ByteArray, length: Int): Boolean {
        if (length <= 0 || length > packet.size) return false
        return synchronized(writeLock) {
            try {
                outputStream.write(packet, 0, length)
                outputStream.flush()
                metrics.recordPacketWrittenToTun()
                true
            } catch (ex: IOException) {
                VpnLog.e("TUN write failed (${length}B)", ex)
                metrics.recordTunWriteError("TUN write failed: ${ex.javaClass.simpleName}: ${ex.message ?: ""}".trim())
                false
            }
        }
    }
}

/**
 * Phase 4 real IPv4 TUN packet-processing and forwarding engine with full packet-path diagnostics.
 */
class VpnForwardingEngine(
    private val tunInput: InputStream,
    private val packetSink: EnginePacketSink,
    private val socketProtector: SocketProtector,
    private val upstreamProvider: UpstreamNetworkProvider,
    private val metricsTracker: VpnMetricsTracker = VpnMetricsTracker(),
    private val mtu: Int = PacketCodec.DEFAULT_MTU,
    private val tcpSocketFactory: () -> Socket = { SocketChannel.open().socket() },
    private val udpSocketFactory: () -> DatagramSocket = { DatagramChannel.open().socket() },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val onFatalReadError: ((String) -> Unit)? = null,
    private val dnsPortPredicate: (Int) -> Boolean = DnsPacketHelper::isDnsPort,
    private val uidResolver: ConnectionUidResolver? = null,
    private val perAppTrafficTracker: PerAppTrafficTracker? = if (uidResolver != null) PerAppTrafficTracker() else null,
    private val bandwidthLimiter: BandwidthLimiter = BandwidthLimiter(),
    val historyTracker: ConnectionHistoryTracker = ConnectionHistoryTracker(),
    private val onActiveConnectionsUpdated: ((List<ActiveConnectionInfo>) -> Unit)? = null
) : VpnForwardingEngineContract {

    override val metrics: StateFlow<VpnEngineMetrics> = metricsTracker.metrics

    private val running = AtomicBoolean(false)
    private val droppedLogCount = AtomicLong(0L)
    private val dropLimiter = VpnLog.RateLimiter(initialBurst = 10L, everyN = 50L, maxKeys = 128)
    private var readerThread: Thread? = null
    private var reaperScheduler: ScheduledExecutorService? = null

    internal val udpForwarder = UdpForwarder(
        packetSink = packetSink,
        socketProtector = socketProtector,
        upstreamProvider = upstreamProvider,
        metrics = metricsTracker,
        mtu = mtu,
        socketFactory = udpSocketFactory,
        clockMs = clockMs,
        dnsPortPredicate = dnsPortPredicate,
        uidResolver = uidResolver,
        perAppTrafficTracker = perAppTrafficTracker,
        bandwidthLimiter = bandwidthLimiter,
        historyTracker = historyTracker
    )

    internal val tcpForwarder = TcpForwarder(
        packetSink = packetSink,
        socketProtector = socketProtector,
        upstreamProvider = upstreamProvider,
        metrics = metricsTracker,
        mtu = mtu,
        socketFactory = tcpSocketFactory,
        clockMs = clockMs,
        uidResolver = uidResolver,
        perAppTrafficTracker = perAppTrafficTracker,
        bandwidthLimiter = bandwidthLimiter,
        historyTracker = historyTracker
    )

    override fun start(): Result<Unit> {
        val initialUpstream = upstreamProvider.currentUpstream()
            ?: run {
                VpnLog.e("Engine start aborted: no active upstream network available")
                return Result.failure(IllegalStateException("No active upstream network available."))
            }

        if (!running.compareAndSet(false, true)) {
            VpnLog.w("Engine start ignored: already running")
            return Result.success(Unit)
        }

        droppedLogCount.set(0L)
        dropLimiter.clear()
        perAppTrafficTracker?.reset()
        metricsTracker.reset(selected = initialUpstream.summary)
        metricsTracker.setRunning(true)
        VpnLog.i(
            "Engine starting | mtu=$mtu upstream=${initialUpstream.summary.networkType} " +
                "iface=${initialUpstream.summary.interfaceName ?: initialUpstream.networkId} " +
                "dns=${initialUpstream.summary.ipv4DnsServers} fallbackDns=${initialUpstream.summary.usingFallbackDns}"
        )

        val scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "nmp-session-reaper").apply { isDaemon = true }
        }
        reaperScheduler = scheduler
        scheduler.scheduleAtFixedRate(
            {
                try {
                    udpForwarder.reapExpired()
                    tcpForwarder.reapExpired()
                    syncMultiNetworkTelemetry()
                } catch (_: RuntimeException) {
                    // Never kill reaper thread on unexpected runtime issue.
                }
            },
            TELEMETRY_SYNC_INTERVAL_SECONDS,
            TELEMETRY_SYNC_INTERVAL_SECONDS,
            TimeUnit.SECONDS
        )

        val thread = Thread({ runTunReadLoop() }, "nmp-tun-reader").apply {
            isDaemon = true
        }
        readerThread = thread
        thread.start()
        return Result.success(Unit)
    }

    private fun runTunReadLoop() {
        val buffer = ByteArray(mtu + READ_BUFFER_HEADROOM)
        VpnLog.i("TUN read loop entered (blocking mode, buffer=${buffer.size}B)")
        try {
            while (running.get()) {
                val length = tunInput.read(buffer)
                if (length < 0) {
                    VpnLog.i("TUN read loop received EOF")
                    break
                }
                if (length == 0) {
                    continue
                }
                processRawPacket(buffer, length)
            }
        } catch (ex: IOException) {
            if (running.get()) {
                val msg = "TUN read stopped: ${ex.javaClass.simpleName}: ${ex.message ?: ""}".trim()
                VpnLog.e(msg, ex)
                metricsTracker.recordTunReadError(msg)
                onFatalReadError?.invoke(msg)
            } else {
                VpnLog.i("TUN read loop closed during shutdown")
            }
        } finally {
            metricsTracker.setRunning(false)
            val snap = metricsTracker.snapshot()
            VpnLog.i(
                "TUN read loop exited | rx=${snap.tunPacketsReceived} ipv4=${snap.ipv4PacketsReceived} " +
                    "tcp=${snap.tcpPacketsReceived} udp=${snap.udpPacketsReceived} " +
                    "fwd=${snap.packetsForwarded} tunOut=${snap.packetsWrittenToTun} " +
                    "drop=${snap.packetsDropped} dnsQ=${snap.dnsQueriesSent} dnsR=${snap.dnsResponsesReceived}"
            )
        }
    }

    /**
     * Classifies, validates, and dispatches a single raw IP packet read from the TUN interface.
     * Exposed internally for deterministic JVM unit testing.
     */
    internal fun processRawPacket(buffer: ByteArray, length: Int) {
        metricsTracker.recordPacketReceived(length)
        val snapCount = metricsTracker.snapshot().tunPacketsReceived
        when (val parsed = PacketCodec.classifyAndParse(buffer, length, maxMtu = mtu, verifyChecksum = true)) {
            is PacketParseResult.Invalid -> {
                if (parsed.reason.contains("checksum", ignoreCase = true)) {
                    metricsTracker.recordChecksumError()
                } else {
                    metricsTracker.recordParseError()
                }
                logDropThrottled("Invalid packet (${length}B): ${parsed.reason}")
            }
            is PacketParseResult.Ipv6 -> {
                metricsTracker.recordIpv6PacketDropped()
                logDropThrottled("IPv6 packet dropped (${length}B, nextHdr=${parsed.header.nextHeader})")
            }
            is PacketParseResult.Ipv4 -> {
                val ipv4 = parsed.packet
                metricsTracker.recordIpv4PacketReceived()
                if (ipv4.isFragmented) {
                    metricsTracker.recordPacketDropped()
                    logDropThrottled("Fragmented IPv4 packet dropped (len=${ipv4.totalLength}, proto=${ipv4.protocol})")
                    return
                }
                when (ipv4.protocol) {
                    IpProtocol.UDP -> {
                        val udp = PacketCodec.parseUdp(ipv4, verifyChecksum = false)
                        if (udp == null) {
                            metricsTracker.recordParseError()
                            logDropThrottled("Malformed UDP header (${ipv4.totalLength}B)")
                        } else {
                            metricsTracker.recordUdpPacketReceived()
                            udpForwarder.handlePacket(ipv4, udp)
                        }
                    }
                    IpProtocol.TCP -> {
                        val tcp = PacketCodec.parseTcp(ipv4)
                        if (tcp == null) {
                            metricsTracker.recordParseError()
                            logDropThrottled("Malformed TCP header (${ipv4.totalLength}B)")
                        } else {
                            metricsTracker.recordTcpPacketReceived()
                            tcpForwarder.handlePacket(ipv4, tcp)
                        }
                    }
                    else -> {
                        metricsTracker.recordPacketDropped()
                        logDropThrottled("Unsupported IPv4 protocol=${ipv4.protocol} (${ipv4.totalLength}B)")
                    }
                }
            }
        }

        if (snapCount == 1L || snapCount % SUMMARY_LOG_EVERY_PACKETS == 0L) {
            val snap = metricsTracker.snapshot()
            VpnLog.i(
                "Stats | rx=${snap.tunPacketsReceived} ipv4=${snap.ipv4PacketsReceived} " +
                    "tcp=${snap.tcpPacketsReceived} udp=${snap.udpPacketsReceived} " +
                    "upConn=${snap.upstreamConnectionsEstablished} upResp=${snap.upstreamResponsesReceived} " +
                    "tunOut=${snap.packetsWrittenToTun} drop=${snap.packetsDropped} " +
                    "dns=${snap.dnsQueriesSent}/${snap.dnsResponsesReceived} " +
                    "dnsTO=${snap.dnsTimeouts} dnsErr=${snap.dnsReceiveErrors} dupSyn=${snap.duplicateTcpSyns} " +
                    "err=${snap.engineErrors} (prot=${snap.protectFailures}, bind=${snap.bindFailures})"
            )
        }
    }

    private fun logDropThrottled(reason: String) {
        val count = droppedLogCount.incrementAndGet()
        val keyCount = dropLimiter.recordAndShouldLog(reason)
        if (keyCount > 0L) {
            VpnLog.w("Packet drop #$count (repeat=$keyCount): $reason")
        }
    }

    override fun onUpstreamNetworkLost(networkId: String) {
        val closedUdp = udpForwarder.closeSessionsForNetwork(networkId)
        val closedTcp = tcpForwarder.closeSessionsForNetwork(networkId)
        val totalClosed = closedUdp + closedTcp
        VpnLog.w("Upstream network lost: $networkId — closed $totalClosed stale sessions (tcp=$closedTcp, udp=$closedUdp)")
        val cm = upstreamProvider as? com.nextgenfix.netmergepro.networking.ConnectionManager
        cm?.onNetworkLost(networkId, closedSessions = totalClosed)
        val current = metricsTracker.snapshot().selectedUpstream
        if (current?.networkId == networkId) {
            val replacement = upstreamProvider.currentUpstream()?.summary
            metricsTracker.setSelectedUpstream(replacement)
            VpnLog.i("Upstream updated after loss -> ${replacement?.interfaceName ?: "none"}")
        }
        syncMultiNetworkTelemetry()
    }

    internal fun syncMultiNetworkTelemetry() {
        val cm = upstreamProvider as? com.nextgenfix.netmergepro.networking.ConnectionManager
        if (cm != null) {
            metricsTracker.updateMultiNetworkTelemetry(
                mode = cm.currentSchedulingMode(),
                stats = cm.perNetworkStatsSnapshot(),
                events = cm.failoverEventsSnapshot()
            )
        }
        val appTracker = perAppTrafficTracker
        if (appTracker != null) {
            val resolver = uidResolver
            metricsTracker.updatePerAppTelemetry(
                stats = appTracker.snapshot(),
                state = resolver?.attributionState() ?: com.nextgenfix.netmergepro.model.AppAttributionState.UNAVAILABLE,
                note = resolver?.attributionNote()
                    ?: "Per-app attribution unavailable without ConnectivityManager.getConnectionOwnerUid().",
                unattributed = appTracker.unattributedBytesSnapshot()
            )
        }
        onActiveConnectionsUpdated?.invoke(activeConnections())
    }

    override fun activeConnections(): List<ActiveConnectionInfo> {
        return (tcpForwarder.activeConnections() + udpForwarder.activeConnections())
            .sortedByDescending { it.startedAtEpochMs }
    }

    override fun closeSessionById(sessionId: String): Boolean {
        val closed = if (sessionId.startsWith("tcp-")) {
            tcpForwarder.closeSessionById(sessionId)
        } else if (sessionId.startsWith("udp-")) {
            udpForwarder.closeSessionById(sessionId)
        } else {
            tcpForwarder.closeSessionById(sessionId) || udpForwarder.closeSessionById(sessionId)
        }
        if (closed) {
            onActiveConnectionsUpdated?.invoke(activeConnections())
        }
        return closed
    }

    override fun onUpstreamChanged(summary: UpstreamNetworkSummary?) {
        metricsTracker.setSelectedUpstream(summary)
    }

    override fun stop() {
        if (!running.compareAndSet(true, false)) {
            metricsTracker.setRunning(false)
            return
        }

        VpnLog.i("Engine stopping...")
        reaperScheduler?.shutdownNow()
        reaperScheduler = null

        udpForwarder.closeAll()
        tcpForwarder.closeAll()
        bandwidthLimiter.clear()
        onActiveConnectionsUpdated?.invoke(emptyList())

        readerThread?.interrupt()
        try {
            tunInput.close()
        } catch (_: IOException) {
            // Already closed by service.
        }
        try {
            readerThread?.join(SHUTDOWN_JOIN_TIMEOUT_MS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        readerThread = null
        metricsTracker.setRunning(false)
        VpnLog.i("Engine stopped cleanly")
    }

    companion object {
        private const val READ_BUFFER_HEADROOM = 64
        private const val TELEMETRY_SYNC_INTERVAL_SECONDS = 1L
        private const val SHUTDOWN_JOIN_TIMEOUT_MS = 1_000L
        private const val SUMMARY_LOG_EVERY_PACKETS = 25L
    }
}

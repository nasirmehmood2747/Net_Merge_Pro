package com.nextgenfix.netmergepro.vpn.engine

import com.nextgenfix.netmergepro.model.ActiveConnectionInfo
import com.nextgenfix.netmergepro.model.BandwidthLimitSpec
import com.nextgenfix.netmergepro.model.ConnectionHistoryEntry
import com.nextgenfix.netmergepro.model.ConnectionResult
import com.nextgenfix.netmergepro.model.TrafficCategory
import com.nextgenfix.netmergepro.model.TrafficPriority
import com.nextgenfix.netmergepro.networking.TrafficFlowDescriptor
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.SocketChannel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure-Kotlin user-space IPv4 TCP proxy / state machine forwarding TUN TCP streams over
 * protected, upstream-bound [Socket]s.
 *
 * Key Phase 4 bug fixes:
 * - Offloads all upstream `OutputStream.write()` calls onto a per-session bounded write queue
 *   so one slow or stalled TCP socket NEVER blocks the single TUN reader thread.
 * - Never advances `clientNextSeq` unless payload bytes are actually accepted into the session
 *   queue (eliminates silent sequence desync when early data arrives during `CONNECTING`).
 * - Retries a failed TUN write once and resets with `RST` on failure instead of advancing
 *   `serverSeq` over a dropped segment.
 * - Applies simple receive-window pacing against `clientWindow` to reduce local buffer drops.
 * - Logs every `protect()`, `bindSocket()`, `connect()`, `FIN`, `RST`, and TUN-write failure
 *   with tag `NetMergeVPN` (zero payloads/passwords/domains logged).
 */
class TcpForwarder(
    private val packetSink: EnginePacketSink,
    private val socketProtector: SocketProtector,
    private val upstreamProvider: UpstreamNetworkProvider,
    private val metrics: VpnMetricsTracker,
    private val mtu: Int = PacketCodec.DEFAULT_MTU,
    private val maxSessions: Int = DEFAULT_MAX_TCP_SESSIONS,
    private val idleTimeoutMs: Long = DEFAULT_TCP_IDLE_TIMEOUT_MS,
    private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    private val socketFactory: () -> Socket = { SocketChannel.open().socket() },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val uidResolver: ConnectionUidResolver? = null,
    private val perAppTrafficTracker: PerAppTrafficTracker? = null,
    private val bandwidthLimiter: BandwidthLimiter? = null,
    private val historyTracker: ConnectionHistoryTracker? = null
) {
    private val sessions = ConcurrentHashMap<SessionKey, TcpSession>()
    private val ipIdGenerator = AtomicInteger(1000)
    private val sessionIdGenerator = AtomicLong(0L)
    private val closed = AtomicBoolean(false)
    private val failureLogLimiter = VpnLog.RateLimiter(initialBurst = 10L, everyN = 50L, maxKeys = 128)
    private val dupSynLogLimiter = VpnLog.RateLimiter(initialBurst = 5L, everyN = 25L, maxKeys = 128)
    private val executor: ExecutorService = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "nmp-tcp-worker").apply { isDaemon = true }
    }

    private enum class TcpState {
        CONNECTING,
        SYN_RECEIVED,
        ESTABLISHED,
        CLOSE_WAIT,
        FIN_WAIT,
        LAST_ACK,
        CLOSED
    }

    fun handlePacket(ipv4: Ipv4Packet, tcp: TcpPacket) {
        if (closed.get()) {
            metrics.recordPacketDropped()
            return
        }

        val key = SessionKey(
            sourceIp = Ipv4Address.packToInt(ipv4.sourceIp),
            sourcePort = tcp.sourcePort,
            destinationIp = Ipv4Address.packToInt(ipv4.destinationIp),
            destinationPort = tcp.destinationPort
        )

        val existing = sessions[key]
        if (tcp.isRst) {
            if (existing != null) {
                VpnLog.d("TCP RST received from client for ${Ipv4Address.format(ipv4.destinationIp)}:${tcp.destinationPort}")
                closeSession(key, existing, sendRst = false)
            }
            return
        }

        if (existing == null) {
            if (tcp.isSyn && !tcp.isAck) {
                startNewSession(key, ipv4, tcp)
            } else {
                sendTcpControlPacket(
                    srcIp = ipv4.destinationIp,
                    srcPort = tcp.destinationPort,
                    dstIp = ipv4.sourceIp,
                    dstPort = tcp.sourcePort,
                    seq = tcp.acknowledgmentNumber,
                    ack = (tcp.sequenceNumber + tcp.payloadLength + if (tcp.isFin) 1 else 0) and 0xFFFFFFFFL,
                    flags = TcpFlags.RST or TcpFlags.ACK
                )
                metrics.recordPacketDropped()
            }
            return
        }

        handleExistingSessionPacket(key, existing, ipv4, tcp)
    }

    private fun startNewSession(key: SessionKey, ipv4: Ipv4Packet, syn: TcpPacket) {
        if (sessions.size >= maxSessions) {
            reapExpired()
            if (sessions.size >= maxSessions) {
                VpnLog.w("TCP session limit reached ($maxSessions); sending RST")
                metrics.recordError("TCP session limit reached ($maxSessions)")
                sendRstForSyn(ipv4, syn)
                metrics.recordPacketDropped()
                return
            }
        }

        val owner = uidResolver?.resolveOwner(
            isTcp = true,
            localIp = ipv4.sourceIp,
            localPort = syn.sourcePort,
            remoteIp = ipv4.destinationIp,
            remotePort = syn.destinationPort
        )
        val isDnsTcp = DnsPacketHelper.isDnsPort(syn.destinationPort)
        val evaluation = upstreamProvider.evaluateFlow(
            TrafficFlowDescriptor(
                isTcp = true,
                isDns = isDnsTcp,
                destinationIp = ipv4.destinationIp,
                destinationPort = syn.destinationPort,
                packageName = owner?.packageName
            )
        )
        val sessionId = "tcp-${sessionIdGenerator.incrementAndGet()}"
        val startedAt = clockMs()
        val destEndpoint = "${Ipv4Address.format(ipv4.destinationIp)}:${syn.destinationPort}"

        val upstream = upstreamProvider.allocateForNewConnection(
            appPreference = evaluation.networkPreference,
            appPackageName = owner?.packageName,
            priority = evaluation.priority
        ) ?: run {
            VpnLog.e("No active upstream network for TCP SYN to port ${syn.destinationPort}")
            metrics.recordError("No active upstream network for TCP session")
            recordHistoryDirect(
                sessionId = sessionId,
                startedAt = startedAt,
                protocol = if (isDnsTcp) "DNS/TCP" else "TCP",
                destinationEndpoint = destEndpoint,
                packageName = owner?.packageName,
                networkType = null,
                networkId = null,
                result = ConnectionResult.CONNECT_FAILED,
                failureReason = "No eligible upstream network",
                priority = evaluation.priority,
                appliedRuleName = evaluation.matchedRule?.name
            )
            sendRstForSyn(ipv4, syn)
            metrics.recordPacketDropped()
            return
        }

        val targetIpBytes = if (isDnsTcp) {
            com.nextgenfix.netmergepro.networking.ConnectionManager.resolveDnsTargetForBinding(
                ipv4.destinationIp,
                upstream
            )
        } else {
            ipv4.destinationIp
        }

        val maxMss = (mtu - PacketCodec.IPV4_MIN_HEADER_BYTES - PacketCodec.TCP_MIN_HEADER_BYTES)
            .coerceIn(536, 1460)
        val effectiveMss = syn.mssOption?.coerceIn(536, maxMss) ?: maxMss
        val initialServerSeq = ((startedAt * 2654435761L) xor key.hashCode().toLong()) and 0x7FFFFFFFL
        val rateScopeKey = evaluation.matchedRule?.id?.let { "rule:$it" }
            ?: owner?.packageName?.let { "app:$it" }
            ?: "global"

        val session = TcpSession(
            sessionId = sessionId,
            startedAtEpochMs = startedAt,
            key = key,
            networkId = upstream.networkId,
            networkType = upstream.summary.networkType,
            owner = owner,
            clientIp = ipv4.sourceIp.copyOf(),
            clientPort = syn.sourcePort,
            originalDestIp = ipv4.destinationIp.copyOf(),
            originalDestPort = syn.destinationPort,
            targetIp = targetIpBytes.copyOf(),
            isDnsTcp = isDnsTcp,
            category = evaluation.category,
            priority = evaluation.priority,
            appliedRuleName = evaluation.matchedRule?.name,
            bandwidthLimit = evaluation.bandwidthLimit,
            rateScopeKey = rateScopeKey,
            mss = effectiveMss,
            clientNextSeq = (syn.sequenceNumber + 1L) and 0xFFFFFFFFL,
            serverSeq = initialServerSeq,
            serverAcked = initialServerSeq,
            clientWindow = syn.windowSize.coerceAtLeast(1024),
            lastActivityMs = AtomicLong(startedAt)
        )

        if (sessions.putIfAbsent(key, session) != null) {
            return
        }
        upstreamProvider.onTcpSessionOpened(session.networkId)
        perAppTrafficTracker?.onSessionOpened(session.owner, session.networkType)
        metrics.setActiveTcpConnections(sessions.size)
        VpnLog.d(
            "TCP SYN -> ${Ipv4Address.format(session.targetIp)}:${session.originalDestPort} " +
                "mss=$effectiveMss prio=${session.priority} iface=${upstream.summary.interfaceName ?: upstream.networkId} " +
                "netId=${upstream.networkId}"
        )

        executor.execute {
            runWorkerBoundary(session, "connect_and_read") {
                connectUpstreamAndPump(session, upstream, evaluation.networkPreference)
            }
        }
    }

    private fun runWorkerBoundary(session: TcpSession, stage: String, block: () -> Unit) {
        try {
            block()
        } catch (err: VirtualMachineError) {
            throw err
        } catch (ex: Throwable) {
            if (!session.closed.get() && !closed.get()) {
                val dest = "${Ipv4Address.format(session.targetIp)}:${session.originalDestPort}"
                VpnLog.e(
                    "TCP worker failure isolated | id=${session.sessionId} stage=$stage " +
                        "dst=$dest netId=${session.networkId} type=${session.networkType} " +
                        "ioModel=${session.ioModel} err=${ex.javaClass.simpleName}",
                    ex
                )
                metrics.recordError("TCP worker $stage failed (${session.sessionId}): ${ex.javaClass.simpleName}: ${ex.message ?: ""}".trim())
                if (stage == "connect_and_read") {
                    upstreamProvider.onResponseFailed(session.networkId, "TCP_WORKER: ${ex.javaClass.simpleName}")
                }
                closeSession(
                    session.key,
                    session,
                    sendRst = true,
                    result = ConnectionResult.IO_ERROR,
                    failureReason = ex.javaClass.simpleName
                )
            }
        }
    }

    private fun connectUpstreamAndPump(
        session: TcpSession,
        initialUpstream: UpstreamBinding,
        networkPreference: com.nextgenfix.netmergepro.model.AppNetworkPreference
    ) {
        var upstream = initialUpstream
        var targetDesc = "${Ipv4Address.format(session.targetIp)}:${session.originalDestPort}"
        val failedNetworkIds = linkedSetOf<String>()
        var boundSocket: Socket? = null
        var attempt = 0
        while (attempt <= MAX_BIND_RETRIES) {
            attempt++
            if (closed.get() || session.closed.get()) {
                closeSession(session.key, session, sendRst = true)
                return
            }
            val socket = try {
                socketFactory()
            } catch (ex: Exception) {
                val n = failureLogLimiter.recordAndShouldLog("create:$targetDesc")
                if (n > 0L) {
                    VpnLog.e("TCP socket create failed (#$n) -> $targetDesc", ex)
                }
                metrics.recordError("TCP socket create failed: ${ex.javaClass.simpleName}")
                closeSession(session.key, session, sendRst = true, ConnectionResult.IO_ERROR, ex.javaClass.simpleName)
                return
            }

            if (socket.isClosed || socket.isConnected) {
                val desc = describeTcpSocket(socket)
                VpnLog.e("TCP socket invalid before protect() stage=SOCKET_INVALID -> $targetDesc ($desc)")
                metrics.recordProtectFailure("Invalid TCP socket state before protect(): $desc")
                safeClose(socket)
                closeSession(session.key, session, sendRst = true, ConnectionResult.PROTECT_FAILED, "Invalid socket state")
                return
            }

            synchronized(session.lock) {
                if (session.closed.get()) {
                    safeClose(socket)
                    return
                }
                session.socket = socket
            }

            // CRITICAL: Protect against VPN routing loop BEFORE binding or connecting.
            val protected = try {
                socketProtector.protect(socket)
            } catch (ex: RuntimeException) {
                val n = failureLogLimiter.recordAndShouldLog("protect_ex:$targetDesc")
                if (n > 0L) {
                    VpnLog.e("VpnService.protect() threw for TCP (#$n) -> $targetDesc (${describeTcpSocket(socket)})", ex)
                }
                false
            }
            if (!protected) {
                val n = failureLogLimiter.recordAndShouldLog("protect_false:$targetDesc")
                if (n > 0L) {
                    VpnLog.e(
                        "VpnService.protect() rejected TCP (#$n) stage=PROTECT_TCP -> $targetDesc " +
                            "netId=${upstream.networkId} type=${upstream.summary.networkType} " +
                            "iface=${upstream.summary.interfaceName ?: upstream.networkId} (${describeTcpSocket(socket)})"
                    )
                }
                metrics.recordProtectFailure("VpnService.protect() rejected TCP socket (${describeTcpSocket(socket)})")
                upstreamProvider.onConnectionFailed(upstream.networkId, "PROTECT_TCP")
                perAppTrafficTracker?.recordConnectionFailed(session.owner)
                closeSession(session.key, session, sendRst = true, ConnectionResult.PROTECT_FAILED, "VpnService.protect() returned false")
                return
            }

            // CRITICAL: Bind strictly to the selected upstream Android Network.
            try {
                upstream.bindTcp(socket)
                boundSocket = socket
                break
            } catch (ex: Exception) {
                safeClose(socket)
                synchronized(session.lock) { if (session.socket === socket) session.socket = null }
                val reasonMsg = "${ex.javaClass.simpleName}: ${ex.message ?: ""}".trim()
                val isStale = com.nextgenfix.netmergepro.networking.NetworkHealthMonitor.isStaleBindError(reasonMsg)
                val n = failureLogLimiter.recordAndShouldLog("bind:${upstream.networkId}:$targetDesc")
                if (n > 0L) {
                    VpnLog.e(
                        "Network.bindSocket() failed for TCP (#$n) stage=BIND_TCP bindResult=FAIL " +
                            "netId=${upstream.networkId} type=${upstream.summary.networkType} " +
                            "iface=${upstream.summary.interfaceName ?: upstream.networkId} -> $targetDesc stale=$isStale",
                        ex
                    )
                }
                metrics.recordBindFailure("TCP bindSocket failed: $reasonMsg")
                upstreamProvider.onConnectionFailed(upstream.networkId, "BIND_TCP: $reasonMsg")
                failedNetworkIds.add(upstream.networkId)

                if (isStale && attempt <= MAX_BIND_RETRIES) {
                    val replacement = upstreamProvider.allocateForNewConnectionExcluding(
                        appPreference = networkPreference,
                        appPackageName = session.owner?.packageName,
                        priority = session.priority,
                        excludedNetworkIds = failedNetworkIds
                    )
                    if (replacement != null) {
                        upstream = replacement
                        val newTargetIp = if (session.isDnsTcp) {
                            com.nextgenfix.netmergepro.networking.ConnectionManager.resolveDnsTargetForBinding(
                                session.originalDestIp,
                                replacement
                            )
                        } else {
                            // Never rewrite non-53 TCP traffic (including port 853).
                            session.originalDestIp
                        }
                        val previousNetId = session.networkId
                        synchronized(session.lock) {
                            session.targetIp = newTargetIp.copyOf()
                            session.networkId = replacement.networkId
                            session.networkType = replacement.summary.networkType
                        }
                        if (previousNetId != replacement.networkId) {
                            upstreamProvider.onTcpSessionClosed(previousNetId)
                            upstreamProvider.onTcpSessionOpened(replacement.networkId)
                        }
                        targetDesc = "${Ipv4Address.format(newTargetIp)}:${session.originalDestPort}"
                        VpnLog.w("Retrying TCP session ${session.sessionId} on netId=${replacement.networkId} type=${replacement.summary.networkType} after stale ENONET")
                        continue
                    }
                }
                perAppTrafficTracker?.recordConnectionFailed(session.owner)
                closeSession(session.key, session, sendRst = true, ConnectionResult.BIND_FAILED, ex.javaClass.simpleName)
                return
            }
        }

        val socket = boundSocket ?: run {
            closeSession(session.key, session, sendRst = true, ConnectionResult.BIND_FAILED, "No eligible upstream network")
            return
        }

        val activeNetworkId = upstream.networkId
        val activeNetworkType = upstream.summary.networkType
        val endpoint = InetSocketAddress(Ipv4Address.toInetAddress(session.targetIp), session.originalDestPort)
        val channel: SocketChannel? = socket.channel
        session.ioModel = if (channel != null) "NIO_CHANNEL" else "BLOCKING_SOCKET"

        try {
            socket.tcpNoDelay = true
            if (channel != null) {
                connectChannelNonBlocking(channel, endpoint, connectTimeoutMs) {
                    closed.get() || session.closed.get()
                }
            } else {
                socket.soTimeout = READ_POLL_TIMEOUT_MS
                socket.connect(endpoint, connectTimeoutMs)
            }
        } catch (ex: Exception) {
            val isPort853PrivateProbe = session.originalDestPort == DOT_PORT && isPrivateIpv4(session.targetIp)
            if (isPort853PrivateProbe) {
                VpnLog.w(
                    "TCP connect failed to private port 853 -> $targetDesc " +
                        "(netId=$activeNetworkId type=$activeNetworkType ioModel=${session.ioModel}; treated as ordinary TCP, DoT not supported, health penalty skipped)"
                )
            } else {
                VpnLog.e(
                    "TCP upstream connect failed -> $targetDesc " +
                        "(id=${session.sessionId} netId=$activeNetworkId type=$activeNetworkType ioModel=${session.ioModel} iface=${upstream.summary.interfaceName ?: activeNetworkId})",
                    ex
                )
                upstreamProvider.onConnectionFailed(activeNetworkId, "CONNECT: ${ex.javaClass.simpleName}")
            }
            metrics.recordError("TCP connect failed ($targetDesc): ${ex.javaClass.simpleName}: ${ex.message ?: ""}".trim())
            perAppTrafficTracker?.recordConnectionFailed(session.owner)
            val result = if (ex is SocketTimeoutException) ConnectionResult.TIMEOUT else ConnectionResult.CONNECT_FAILED
            closeSession(session.key, session, sendRst = true, result, ex.javaClass.simpleName)
            return
        }

        // Only open InputStream/OutputStream for plain blocking Sockets WITHOUT a SocketChannel.
        // Never wrap a SocketChannel in Channels.newOutputStream() / SocketAdaptor streams on Android,
        // because concurrent read/write or timeout toggles throw IllegalBlockingModeException.
        val inputStream: InputStream?
        val outputStream: OutputStream?
        if (channel == null) {
            try {
                inputStream = socket.getInputStream()
                outputStream = socket.getOutputStream()
            } catch (ex: Exception) {
                VpnLog.e("TCP stream open failed -> $targetDesc (id=${session.sessionId})", ex)
                metrics.recordError("TCP stream open failed: ${ex.javaClass.simpleName}")
                upstreamProvider.onConnectionFailed(session.networkId, "STREAM_OPEN: ${ex.javaClass.simpleName}")
                perAppTrafficTracker?.recordConnectionFailed(session.owner)
                closeSession(session.key, session, sendRst = true, ConnectionResult.IO_ERROR, ex.javaClass.simpleName)
                return
            }
        } else {
            inputStream = null
            outputStream = null
        }

        metrics.recordUpstreamConnectionEstablished()
        upstreamProvider.onConnectionEstablished(session.networkId)
        perAppTrafficTracker?.recordConnectionEstablished(session.owner, session.networkType)
        VpnLog.d("TCP connected -> $targetDesc (id=${session.sessionId} netId=${session.networkId} ioModel=${session.ioModel})")

        val synAckSeq: Long
        val synAckAck: Long
        synchronized(session.lock) {
            if (session.closed.get()) {
                safeClose(socket)
                return
            }
            session.inputStream = inputStream
            session.outputStream = outputStream
            session.state = TcpState.SYN_RECEIVED
            synAckSeq = session.serverSeq
            synAckAck = session.clientNextSeq
            session.serverSeq = (session.serverSeq + 1L) and 0xFFFFFFFFL
            session.lastActivityMs.set(clockMs())
        }

        // Complete server-side of handshake back to local client over TUN.
        val synAckPacket = PacketCodec.buildIpv4TcpPacket(
            srcIp = session.originalDestIp,
            srcPort = session.originalDestPort,
            dstIp = session.clientIp,
            dstPort = session.clientPort,
            sequenceNumber = synAckSeq,
            acknowledgmentNumber = synAckAck,
            flags = TcpFlags.SYN or TcpFlags.ACK,
            windowSize = RECEIVE_WINDOW_SIZE,
            mssOption = session.mss,
            identification = ipIdGenerator.getAndIncrement(),
            maxMtu = mtu
        )
        if (synAckPacket == null || !packetSink.writePacket(synAckPacket, synAckPacket.size)) {
            VpnLog.e("Failed to write TCP SYN+ACK to TUN -> $targetDesc (id=${session.sessionId})")
            metrics.recordPacketDropped()
            closeSession(session.key, session, sendRst = false)
            return
        }
        metrics.recordPacketForwarded(directionFromUpstream = true, byteCount = synAckPacket.size)

        // Start dedicated writer loop so upstream writes never stall the TUN reader thread.
        executor.execute {
            runWorkerBoundary(session, "write") {
                runUpstreamWriteLoop(session, channel, outputStream, targetDesc)
            }
        }

        // Pump downstream bytes from upstream socket/channel back to TUN.
        val readBuffer = ByteArray(session.mss)
        val nioReadBuffer = if (channel != null) ByteBuffer.wrap(readBuffer) else null
        var readSelector: Selector? = null
        try {
            if (channel != null) {
                val sel = Selector.open()
                readSelector = sel
                session.readSelector = sel
                channel.register(sel, SelectionKey.OP_READ)
            }
            while (!closed.get() && !session.closed.get()) {
                waitForClientWindowIfNeeded(session)
                if (closed.get() || session.closed.get()) return

                val readCount = try {
                    if (channel != null && nioReadBuffer != null && readSelector != null) {
                        readFromChannelNonBlocking(channel, nioReadBuffer, readSelector, READ_POLL_TIMEOUT_MS) {
                            closed.get() || session.closed.get()
                        }
                    } else {
                        inputStream!!.read(readBuffer)
                    }
                } catch (_: SocketTimeoutException) {
                    if (clockMs() - session.lastActivityMs.get() >= idleTimeoutMs) {
                        VpnLog.d("TCP session idle timeout -> $targetDesc (id=${session.sessionId})")
                        closeSession(session.key, session, sendRst = false, ConnectionResult.TIMEOUT, "Idle timeout")
                        return
                    }
                    continue
                }

                if (readCount == -1) {
                    sendServerFin(session)
                    return
                }
                if (readCount <= 0) continue

                bandwidthLimiter?.paceDownload(
                    scopeKey = session.rateScopeKey,
                    limitBytesPerSec = session.bandwidthLimit.downloadBytesPerSecond(),
                    byteCount = readCount,
                    isDns = session.isDnsTcp,
                    isCancelled = { closed.get() || session.closed.get() }
                )
                if (closed.get() || session.closed.get()) return

                val isDnsResponsePayload = session.isDnsTcp &&
                    DnsPacketHelper.isValidTcpDnsResponse(readBuffer, 0, readCount)

                val seq: Long
                val ack: Long
                synchronized(session.lock) {
                    if (session.closed.get()) return
                    seq = session.serverSeq
                    ack = session.clientNextSeq
                    session.lastActivityMs.set(clockMs())
                }

                val dataPacket = PacketCodec.buildIpv4TcpPacket(
                    srcIp = session.originalDestIp,
                    srcPort = session.originalDestPort,
                    dstIp = session.clientIp,
                    dstPort = session.clientPort,
                    sequenceNumber = seq,
                    acknowledgmentNumber = ack,
                    flags = TcpFlags.PSH or TcpFlags.ACK,
                    windowSize = RECEIVE_WINDOW_SIZE,
                    payload = readBuffer,
                    payloadOffset = 0,
                    payloadLength = readCount,
                    identification = ipIdGenerator.getAndIncrement(),
                    maxMtu = mtu
                )

                if (dataPacket == null) {
                    metrics.recordPacketDropped()
                    continue
                }

                var written = packetSink.writePacket(dataPacket, dataPacket.size)
                if (!written && !session.closed.get()) {
                    try {
                        Thread.sleep(10L)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return
                    }
                    written = packetSink.writePacket(dataPacket, dataPacket.size)
                }

                if (written) {
                    // Only advance serverSeq and delivered byte counters after TUN accepted the packet.
                    synchronized(session.lock) {
                        session.serverSeq = (session.serverSeq + readCount.toLong()) and 0xFFFFFFFFL
                    }
                    session.bytesReceived.addAndGet(readCount.toLong())
                    metrics.recordUpstreamResponseReceived(readCount)
                    upstreamProvider.onResponseReceived(session.networkId)
                    upstreamProvider.onNetworkBytesReceived(session.networkId, readCount)
                    perAppTrafficTracker?.recordBytesReceived(session.owner, readCount)
                    if (isDnsResponsePayload) {
                        metrics.recordDnsResponse()
                    }
                    metrics.recordPacketForwarded(
                        directionFromUpstream = true,
                        byteCount = dataPacket.size
                    )
                } else {
                    VpnLog.e("TUN write failed twice for TCP data -> $targetDesc (id=${session.sessionId}); resetting session")
                    metrics.recordPacketDropped()
                    closeSession(session.key, session, sendRst = true, ConnectionResult.IO_ERROR, "TUN write failed")
                    return
                }
            }
        } catch (ex: ClosedChannelException) {
            if (!session.closed.get() && !closed.get()) {
                VpnLog.w("TCP channel closed during read <- $targetDesc (id=${session.sessionId} netId=${session.networkId})")
                closeSession(session.key, session, sendRst = true, ConnectionResult.IO_ERROR, "ClosedChannelException")
            }
        } catch (ex: IOException) {
            if (!session.closed.get() && !closed.get()) {
                VpnLog.e("TCP upstream read failed <- $targetDesc (id=${session.sessionId} netId=${session.networkId} ioModel=${session.ioModel})", ex)
                metrics.recordError("TCP read failed: ${ex.javaClass.simpleName}")
                upstreamProvider.onResponseFailed(session.networkId, "TCP_READ: ${ex.javaClass.simpleName}")
                closeSession(session.key, session, sendRst = true, ConnectionResult.IO_ERROR, ex.javaClass.simpleName)
            }
        } finally {
            session.readSelector = null
            safeCloseSelector(readSelector)
        }
    }

    private fun runUpstreamWriteLoop(
        session: TcpSession,
        channel: SocketChannel?,
        outputStream: OutputStream?,
        targetDesc: String
    ) {
        var writeSelector: Selector? = null
        try {
            while (!closed.get() && !session.closed.get()) {
                val chunk = try {
                    session.outboundQueue.poll(WRITE_POLL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }

                if (chunk == null) {
                    if (session.clientFinQueued.get()) {
                        shutdownSessionOutput(session, channel)
                        return
                    }
                    continue
                }

                if (chunk === FIN_SENTINEL) {
                    if (channel == null) {
                        try {
                            outputStream?.flush()
                        } catch (_: IOException) {
                            // Peer already closed.
                        }
                    }
                    shutdownSessionOutput(session, channel)
                    return
                }

                bandwidthLimiter?.paceUpload(
                    scopeKey = session.rateScopeKey,
                    limitBytesPerSec = session.bandwidthLimit.uploadBytesPerSecond(),
                    byteCount = chunk.size,
                    isDns = session.isDnsTcp,
                    isCancelled = { closed.get() || session.closed.get() }
                )
                if (closed.get() || session.closed.get()) return

                if (channel != null) {
                    if (writeSelector == null) {
                        val sel = Selector.open()
                        writeSelector = sel
                        session.writeSelector = sel
                        channel.register(sel, SelectionKey.OP_WRITE)
                    }
                    writeToChannelNonBlocking(channel, chunk, writeSelector) {
                        closed.get() || session.closed.get()
                    }
                } else {
                    val out = outputStream ?: throw IOException("TCP output stream unavailable")
                    out.write(chunk)
                    out.flush()
                }
                if (closed.get() || session.closed.get()) return

                session.bytesSent.addAndGet(chunk.size.toLong())
                upstreamProvider.onNetworkBytesSent(session.networkId, chunk.size)
                perAppTrafficTracker?.recordBytesSent(session.owner, chunk.size)
                session.lastActivityMs.set(clockMs())
            }
        } catch (ex: ClosedChannelException) {
            if (!session.closed.get() && !closed.get()) {
                VpnLog.w("TCP channel closed during write -> $targetDesc (id=${session.sessionId} netId=${session.networkId})")
                closeSession(session.key, session, sendRst = true, ConnectionResult.IO_ERROR, "ClosedChannelException")
            }
        } catch (ex: IOException) {
            if (!session.closed.get() && !closed.get()) {
                VpnLog.e(
                    "TCP upstream write failed -> $targetDesc (id=${session.sessionId} netId=${session.networkId} ioModel=${session.ioModel})",
                    ex
                )
                metrics.recordError("TCP write failed: ${ex.javaClass.simpleName}")
                closeSession(session.key, session, sendRst = true, ConnectionResult.IO_ERROR, ex.javaClass.simpleName)
            }
        } finally {
            session.writeSelector = null
            safeCloseSelector(writeSelector)
        }
    }

    private fun shutdownSessionOutput(session: TcpSession, channel: SocketChannel?) {
        try {
            if (channel != null) {
                if (channel.isOpen) channel.shutdownOutput()
            } else {
                session.socket?.shutdownOutput()
            }
        } catch (_: IOException) {
            // Peer already closed.
        } catch (_: RuntimeException) {
            // Channel already shut down or closed concurrently.
        }
    }

    private fun connectChannelNonBlocking(
        channel: SocketChannel,
        endpoint: InetSocketAddress,
        timeoutMs: Int,
        shouldStop: () -> Boolean
    ) {
        channel.configureBlocking(false)
        if (channel.connect(endpoint)) return
        val selector = Selector.open()
        try {
            channel.register(selector, SelectionKey.OP_CONNECT)
            val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.toLong().coerceAtLeast(1L))
            while (!shouldStop()) {
                val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime())
                if (remainingMs <= 0L) {
                    throw SocketTimeoutException("TCP connect timed out after ${timeoutMs}ms")
                }
                val ready = selector.select(remainingMs.coerceAtMost(SELECT_POLL_SLICE_MS))
                if (ready > 0) {
                    selector.selectedKeys().clear()
                    if (channel.finishConnect()) return
                }
            }
            throw IOException("TCP session closed during connect")
        } finally {
            safeCloseSelector(selector)
        }
    }

    private fun readFromChannelNonBlocking(
        channel: SocketChannel,
        buffer: ByteBuffer,
        selector: Selector,
        timeoutMs: Int,
        shouldStop: () -> Boolean
    ): Int {
        buffer.clear()
        val immediate = channel.read(buffer)
        if (immediate != 0) return immediate
        val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.toLong().coerceAtLeast(1L))
        while (!shouldStop()) {
            val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime())
            if (remainingMs <= 0L) {
                throw SocketTimeoutException("TCP read poll timed out")
            }
            val ready = selector.select(remainingMs.coerceAtMost(SELECT_POLL_SLICE_MS))
            if (shouldStop()) return -1
            if (ready > 0) {
                selector.selectedKeys().clear()
                buffer.clear()
                val n = channel.read(buffer)
                if (n != 0) return n
            }
        }
        return -1
    }

    private fun writeToChannelNonBlocking(
        channel: SocketChannel,
        data: ByteArray,
        selector: Selector,
        shouldStop: () -> Boolean
    ) {
        val buffer = ByteBuffer.wrap(data)
        while (buffer.hasRemaining()) {
            if (shouldStop() || Thread.currentThread().isInterrupted) return
            val written = channel.write(buffer)
            if (written > 0) continue
            if (!buffer.hasRemaining()) return
            selector.select(SELECT_POLL_SLICE_MS)
            selector.selectedKeys().clear()
        }
    }

    private fun safeCloseSelector(selector: Selector?) {
        if (selector == null) return
        try {
            selector.close()
        } catch (_: IOException) {
            // Already closed.
        } catch (_: RuntimeException) {
            // Ignore teardown race.
        }
    }

    private fun waitForClientWindowIfNeeded(session: TcpSession) {
        var waitCycles = 0
        while (!closed.get() && !session.closed.get() && waitCycles < MAX_WINDOW_WAIT_CYCLES) {
            val shouldPause = synchronized(session.lock) {
                val inFlight = (session.serverSeq - session.serverAcked) and 0xFFFFFFFFL
                val window = session.clientWindow.toLong().coerceAtLeast(1024L)
                inFlight >= window && inFlight < 0x80000000L
            }
            if (!shouldPause) return
            try {
                Thread.sleep(WINDOW_WAIT_SLEEP_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
            waitCycles++
        }
    }

    private fun handleExistingSessionPacket(
        key: SessionKey,
        session: TcpSession,
        ipv4: Ipv4Packet,
        tcp: TcpPacket
    ) {
        var shouldAck = false
        var shouldCloseClean = false
        var queuedPayload = false
        var isDnsQuery = false
        var payloadLen = 0
        var ackSeq = 0L
        var ackNum = 0L

        var dupSynAckPacket: ByteArray? = null

        synchronized(session.lock) {
            if (session.closed.get()) return
            session.lastActivityMs.set(clockMs())
            if (tcp.windowSize > 0) {
                session.clientWindow = tcp.windowSize
            }

            // Handle retransmitted SYN without creating duplicate sessions or sockets.
            if (tcp.isSyn && !tcp.isAck) {
                metrics.recordDuplicateTcpSyn()
                val tupleKey = "dup_syn:${Ipv4Address.format(session.originalDestIp)}:${session.originalDestPort}"
                val logCount = dupSynLogLimiter.recordAndShouldLog(tupleKey)
                if (logCount > 0L) {
                    VpnLog.d("Duplicate TCP SYN (#$logCount) in state=${session.state} for ${Ipv4Address.format(session.originalDestIp)}:${session.originalDestPort}")
                }
                if (session.state == TcpState.SYN_RECEIVED) {
                    val synAckSeq = (session.serverSeq - 1L) and 0xFFFFFFFFL
                    val synAckAck = session.clientNextSeq
                    dupSynAckPacket = PacketCodec.buildIpv4TcpPacket(
                        srcIp = session.originalDestIp,
                        srcPort = session.originalDestPort,
                        dstIp = session.clientIp,
                        dstPort = session.clientPort,
                        sequenceNumber = synAckSeq,
                        acknowledgmentNumber = synAckAck,
                        flags = TcpFlags.SYN or TcpFlags.ACK,
                        windowSize = RECEIVE_WINDOW_SIZE,
                        mssOption = session.mss,
                        identification = ipIdGenerator.getAndIncrement(),
                        maxMtu = mtu
                    )
                } else {
                    return
                }
            }

            if (dupSynAckPacket == null) {

            if (tcp.isAck) {
                val delta = (tcp.acknowledgmentNumber - session.serverAcked) and 0xFFFFFFFFL
                if (delta in 1L..0x7FFFFFFFL) {
                    session.serverAcked = tcp.acknowledgmentNumber
                }
                if (session.state == TcpState.SYN_RECEIVED) {
                    session.state = TcpState.ESTABLISHED
                } else if (session.state == TcpState.LAST_ACK) {
                    session.state = TcpState.CLOSED
                    shouldCloseClean = true
                }
            }

            if (tcp.payloadLength > 0 && !shouldCloseClean) {
                val expected = session.clientNextSeq
                if (tcp.sequenceNumber == expected) {
                    val payload = ipv4.rawBytes.copyOfRange(
                        tcp.payloadOffset,
                        tcp.payloadOffset + tcp.payloadLength
                    )
                    if (session.outboundQueue.offer(payload)) {
                        if (session.isDnsTcp && DnsPacketHelper.isValidTcpDnsQuery(payload)) {
                            isDnsQuery = true
                        }
                        payloadLen = ipv4.totalLength
                        queuedPayload = true
                        session.clientNextSeq = (expected + tcp.payloadLength.toLong()) and 0xFFFFFFFFL
                        shouldAck = true
                    } else {
                        // Queue full: do NOT advance clientNextSeq so client retransmits naturally.
                        VpnLog.w("TCP outbound queue full for port ${session.originalDestPort}; applying backpressure")
                        shouldAck = true
                    }
                } else {
                    // Duplicate or out-of-order segment: re-ACK expected seq without corrupting stream.
                    shouldAck = true
                }
            }

            if (tcp.isFin && !shouldCloseClean) {
                val finExpected = session.clientNextSeq
                val expectedFinSeq = if (queuedPayload) (tcp.sequenceNumber + tcp.payloadLength.toLong()) and 0xFFFFFFFFL else tcp.sequenceNumber
                if (expectedFinSeq == finExpected) {
                    session.clientNextSeq = (session.clientNextSeq + 1L) and 0xFFFFFFFFL
                    shouldAck = true
                    if (session.clientFinQueued.compareAndSet(false, true)) {
                        session.outboundQueue.offer(FIN_SENTINEL)
                    }
                    session.state = when (session.state) {
                        TcpState.FIN_WAIT -> {
                            shouldCloseClean = true
                            TcpState.CLOSED
                        }
                        else -> TcpState.CLOSE_WAIT
                    }
                } else {
                    // Out-of-order FIN: re-ACK expected seq without prematurely shutting down upstream output.
                    shouldAck = true
                }
            }

            ackSeq = session.serverSeq
            ackNum = session.clientNextSeq
            }
        }

        if (dupSynAckPacket != null) {
            packetSink.writePacket(dupSynAckPacket, dupSynAckPacket.size)
            return
        }

        if (isDnsQuery) {
            metrics.recordDnsRequest()
        }
        if (queuedPayload) {
            metrics.recordPacketForwarded(directionFromUpstream = false, byteCount = payloadLen)
        }

        if (shouldAck) {
            sendTcpControlPacket(
                srcIp = session.originalDestIp,
                srcPort = session.originalDestPort,
                dstIp = session.clientIp,
                dstPort = session.clientPort,
                seq = ackSeq,
                ack = ackNum,
                flags = TcpFlags.ACK
            )
        }

        if (shouldCloseClean) {
            closeSession(key, session, sendRst = false)
        }
    }

    private fun sendServerFin(session: TcpSession) {
        val seq: Long
        val ack: Long
        val shouldClose: Boolean
        synchronized(session.lock) {
            if (session.closed.get()) return
            seq = session.serverSeq
            ack = session.clientNextSeq
            session.serverSeq = (session.serverSeq + 1L) and 0xFFFFFFFFL
            shouldClose = session.state == TcpState.CLOSE_WAIT
            session.state = if (shouldClose) TcpState.LAST_ACK else TcpState.FIN_WAIT
        }
        sendTcpControlPacket(
            srcIp = session.originalDestIp,
            srcPort = session.originalDestPort,
            dstIp = session.clientIp,
            dstPort = session.clientPort,
            seq = seq,
            ack = ack,
            flags = TcpFlags.FIN or TcpFlags.ACK
        )
        if (shouldClose) {
            safeClose(session.socket)
        }
    }

    private fun sendRstForSyn(ipv4: Ipv4Packet, syn: TcpPacket) {
        sendTcpControlPacket(
            srcIp = ipv4.destinationIp,
            srcPort = syn.destinationPort,
            dstIp = ipv4.sourceIp,
            dstPort = syn.sourcePort,
            seq = 0L,
            ack = (syn.sequenceNumber + 1L) and 0xFFFFFFFFL,
            flags = TcpFlags.RST or TcpFlags.ACK
        )
    }

    private fun sendTcpControlPacket(
        srcIp: ByteArray,
        srcPort: Int,
        dstIp: ByteArray,
        dstPort: Int,
        seq: Long,
        ack: Long,
        flags: Int
    ) {
        val packet = PacketCodec.buildIpv4TcpPacket(
            srcIp = srcIp,
            srcPort = srcPort,
            dstIp = dstIp,
            dstPort = dstPort,
            sequenceNumber = seq,
            acknowledgmentNumber = ack,
            flags = flags,
            windowSize = RECEIVE_WINDOW_SIZE,
            identification = ipIdGenerator.getAndIncrement(),
            maxMtu = mtu
        ) ?: return
        packetSink.writePacket(packet, packet.size)
    }

    fun reapExpired() {
        val now = clockMs()
        sessions.entries.toList().forEach { (key, session) ->
            if (session.closed.get() || now - session.lastActivityMs.get() >= idleTimeoutMs) {
                closeSession(key, session, sendRst = false, ConnectionResult.TIMEOUT, "Idle timeout")
            }
        }
    }

    fun closeSessionsForNetwork(networkId: String): Int {
        val matches = sessions.entries.filter { it.value.networkId == networkId }
        matches.forEach { (key, session) ->
            closeSession(key, session, sendRst = true, ConnectionResult.NETWORK_LOST, "Upstream network lost")
        }
        return matches.size
    }

    fun activeConnections(): List<ActiveConnectionInfo> {
        return sessions.values.mapNotNull { session ->
            if (session.closed.get()) return@mapNotNull null
            val stateName = synchronized(session.lock) { session.state.name }
            val destIp = Ipv4Address.format(session.originalDestIp)
            ActiveConnectionInfo(
                sessionId = session.sessionId,
                protocol = if (session.isDnsTcp) "DNS/TCP" else "TCP",
                isDns = session.isDnsTcp,
                category = session.category,
                localEndpoint = "${Ipv4Address.format(session.clientIp)}:${session.clientPort}",
                remoteEndpoint = "$destIp:${session.originalDestPort}",
                destinationIp = destIp,
                destinationPort = session.originalDestPort,
                packageName = session.owner?.packageName,
                appName = session.owner?.appName,
                networkId = session.networkId,
                networkType = session.networkType,
                state = stateName,
                bytesSent = session.bytesSent.get(),
                bytesReceived = session.bytesReceived.get(),
                startedAtEpochMs = session.startedAtEpochMs,
                priority = session.priority,
                appliedRuleName = session.appliedRuleName,
                knownDomain = null,
                canClose = !session.closed.get()
            )
        }
    }

    fun closeSessionById(sessionId: String): Boolean {
        val match = sessions.entries.firstOrNull { it.value.sessionId == sessionId } ?: return false
        closeSession(match.key, match.value, sendRst = true, ConnectionResult.CLOSED_BY_USER, "Closed by user")
        return true
    }

    fun activeSessionCount(): Int = sessions.size

    fun closeAll() {
        if (!closed.compareAndSet(false, true)) return
        sessions.entries.toList().forEach { (key, session) ->
            closeSession(key, session, sendRst = false, ConnectionResult.COMPLETED, null)
        }
        executor.shutdownNow()
    }

    private fun closeSession(
        key: SessionKey,
        session: TcpSession,
        sendRst: Boolean,
        result: ConnectionResult = ConnectionResult.COMPLETED,
        failureReason: String? = null
    ) {
        if (!session.closed.compareAndSet(false, true)) return
        sessions.remove(key, session)
        upstreamProvider.onTcpSessionClosed(session.networkId)
        perAppTrafficTracker?.onSessionClosed(session.owner)
        val seq: Long
        val ack: Long
        val socket: Socket?
        synchronized(session.lock) {
            session.state = TcpState.CLOSED
            seq = session.serverSeq
            ack = session.clientNextSeq
            socket = session.socket
            session.socket = null
            session.inputStream = null
            session.outputStream = null
        }
        session.outboundQueue.clear()
        try {
            session.readSelector?.wakeup()
        } catch (_: RuntimeException) {
        }
        try {
            session.writeSelector?.wakeup()
        } catch (_: RuntimeException) {
        }
        safeClose(socket)
        if (sendRst) {
            sendTcpControlPacket(
                srcIp = session.originalDestIp,
                srcPort = session.originalDestPort,
                dstIp = session.clientIp,
                dstPort = session.clientPort,
                seq = seq,
                ack = ack,
                flags = TcpFlags.RST or TcpFlags.ACK
            )
        }
        recordHistoryDirect(
            sessionId = session.sessionId,
            startedAt = session.startedAtEpochMs,
            protocol = if (session.isDnsTcp) "DNS/TCP" else "TCP",
            destinationEndpoint = "${Ipv4Address.format(session.originalDestIp)}:${session.originalDestPort}",
            packageName = session.owner?.packageName,
            networkType = session.networkType,
            networkId = session.networkId,
            result = result,
            failureReason = failureReason,
            bytesSent = session.bytesSent.get(),
            bytesReceived = session.bytesReceived.get(),
            priority = session.priority,
            appliedRuleName = session.appliedRuleName
        )
        metrics.setActiveTcpConnections(sessions.size)
        VpnLog.d(
            "TCP session closed id=${session.sessionId} proto=${if (session.isDnsTcp) "DNS/TCP" else "TCP"} " +
                "dst=${Ipv4Address.format(session.originalDestIp)}:${session.originalDestPort} " +
                "netId=${session.networkId} type=${session.networkType} " +
                "result=$result reason=${failureReason ?: "ok"} txB=${session.bytesSent.get()} rxB=${session.bytesReceived.get()}"
        )
    }

    private fun recordHistoryDirect(
        sessionId: String,
        startedAt: Long,
        protocol: String,
        destinationEndpoint: String,
        packageName: String?,
        networkType: com.nextgenfix.netmergepro.model.NetworkType?,
        networkId: String?,
        result: ConnectionResult,
        failureReason: String?,
        bytesSent: Long = 0L,
        bytesReceived: Long = 0L,
        priority: TrafficPriority,
        appliedRuleName: String?
    ) {
        historyTracker?.record(
            ConnectionHistoryEntry(
                id = sessionId,
                startedAtEpochMs = startedAt,
                endedAtEpochMs = clockMs().coerceAtLeast(startedAt),
                protocol = protocol,
                destinationEndpoint = destinationEndpoint,
                packageName = packageName,
                networkType = networkType,
                networkId = networkId,
                result = result,
                failureReason = failureReason,
                bytesSent = bytesSent,
                bytesReceived = bytesReceived,
                priority = priority,
                appliedRuleName = appliedRuleName
            )
        )
    }

    private fun safeClose(socket: Socket?) {
        if (socket == null) return
        try {
            socket.close()
        } catch (_: IOException) {
            // Already closed.
        }
    }

    private fun describeTcpSocket(socket: Socket): String {
        return "cls=${socket.javaClass.simpleName},ch=${socket.channel != null}," +
            "closed=${socket.isClosed},bound=${socket.isBound},conn=${socket.isConnected}"
    }

    private fun isPrivateIpv4(ip: ByteArray): Boolean {
        if (ip.size != 4) return false
        val b0 = ip[0].toInt() and 0xFF
        val b1 = ip[1].toInt() and 0xFF
        return b0 == 10 ||
            (b0 == 172 && b1 in 16..31) ||
            (b0 == 192 && b1 == 168) ||
            (b0 == 169 && b1 == 254) ||
            (b0 == 100 && b1 in 64..127)
    }

    private class TcpSession(
        val sessionId: String,
        val startedAtEpochMs: Long,
        val key: SessionKey,
        @Volatile var networkId: String,
        @Volatile var networkType: com.nextgenfix.netmergepro.model.NetworkType,
        val owner: AppConnectionOwner?,
        val clientIp: ByteArray,
        val clientPort: Int,
        val originalDestIp: ByteArray,
        val originalDestPort: Int,
        @Volatile var targetIp: ByteArray,
        val isDnsTcp: Boolean,
        val category: TrafficCategory,
        val priority: TrafficPriority,
        val appliedRuleName: String?,
        val bandwidthLimit: BandwidthLimitSpec,
        val rateScopeKey: String,
        val mss: Int,
        var clientNextSeq: Long,
        var serverSeq: Long,
        var serverAcked: Long,
        var clientWindow: Int,
        val lastActivityMs: AtomicLong,
        val bytesSent: AtomicLong = AtomicLong(0L),
        val bytesReceived: AtomicLong = AtomicLong(0L),
        var state: TcpState = TcpState.CONNECTING,
        var socket: Socket? = null,
        var inputStream: InputStream? = null,
        var outputStream: OutputStream? = null,
        @Volatile var readSelector: Selector? = null,
        @Volatile var writeSelector: Selector? = null,
        @Volatile var ioModel: String = "UNINITIALIZED",
        val outboundQueue: LinkedBlockingQueue<ByteArray> = LinkedBlockingQueue(MAX_PENDING_WRITE_CHUNKS),
        val clientFinQueued: AtomicBoolean = AtomicBoolean(false),
        val lock: Any = Any(),
        val closed: AtomicBoolean = AtomicBoolean(false)
    )

    companion object {
        const val DEFAULT_MAX_TCP_SESSIONS = 128
        const val DEFAULT_TCP_IDLE_TIMEOUT_MS = 120_000L
        const val DEFAULT_CONNECT_TIMEOUT_MS = 8_000
        const val DOT_PORT = 853
        const val MAX_BIND_RETRIES = 2
        private const val READ_POLL_TIMEOUT_MS = 2_000
        private const val WRITE_POLL_TIMEOUT_MS = 500L
        private const val SELECT_POLL_SLICE_MS = 250L
        private const val RECEIVE_WINDOW_SIZE = 65535
        private const val MAX_PENDING_WRITE_CHUNKS = 64
        private const val WINDOW_WAIT_SLEEP_MS = 10L
        private const val MAX_WINDOW_WAIT_CYCLES = 20
        private val FIN_SENTINEL = ByteArray(0)
    }
}

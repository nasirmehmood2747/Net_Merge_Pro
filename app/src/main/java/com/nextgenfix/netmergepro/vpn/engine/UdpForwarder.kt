package com.nextgenfix.netmergepro.vpn.engine

import com.nextgenfix.netmergepro.model.ActiveConnectionInfo
import com.nextgenfix.netmergepro.model.BandwidthLimitSpec
import com.nextgenfix.netmergepro.model.ConnectionHistoryEntry
import com.nextgenfix.netmergepro.model.ConnectionResult
import com.nextgenfix.netmergepro.model.TrafficCategory
import com.nextgenfix.netmergepro.model.TrafficPriority
import com.nextgenfix.netmergepro.networking.TrafficFlowDescriptor
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.nio.channels.DatagramChannel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Real IPv4 UDP & UDP-DNS session forwarder backed by protected, upstream-bound [DatagramSocket]s.
 *
 * Security / loop-prevention invariant:
 * Every upstream socket executes `socketProtector.protect(socket)` AND `upstream.bindUdp(socket)`
 * strictly before sending any packet.
 *
 * Key Phase 4 bug fixes:
 * - Uses an unconnected `DatagramSocket` with explicit destination address on `send()` so replies
 *   from multi-homed/anycast DNS or NAT endpoints are not silently dropped by kernel peer filtering.
 * - Preserves explicit routable DNS destinations (e.g., 8.8.8.8 / 1.1.1.1) instead of forcing
 *   redirection to a potentially unreachable router DNS; only falls back to upstream LinkProperties
 *   DNS when destination is the virtual TUN address.
 * - Logs exact `protect()`, `bindSocket()`, oversized-MTU, and I/O failures via `NetMergeVPN`.
 */
class UdpForwarder(
    private val packetSink: EnginePacketSink,
    private val socketProtector: SocketProtector,
    private val upstreamProvider: UpstreamNetworkProvider,
    private val metrics: VpnMetricsTracker,
    private val mtu: Int = PacketCodec.DEFAULT_MTU,
    private val maxSessions: Int = DEFAULT_MAX_UDP_SESSIONS,
    private val idleTimeoutMs: Long = DEFAULT_UDP_IDLE_TIMEOUT_MS,
    private val dnsIdleTimeoutMs: Long = DEFAULT_DNS_IDLE_TIMEOUT_MS,
    private val socketFactory: () -> DatagramSocket = { DatagramChannel.open().socket() },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val dnsPortPredicate: (Int) -> Boolean = DnsPacketHelper::isDnsPort,
    private val uidResolver: ConnectionUidResolver? = null,
    private val perAppTrafficTracker: PerAppTrafficTracker? = null,
    private val bandwidthLimiter: BandwidthLimiter? = null,
    private val historyTracker: ConnectionHistoryTracker? = null
) {
    private val sessions = ConcurrentHashMap<SessionKey, UdpSession>()
    private val ipIdGenerator = AtomicInteger(1)
    private val sessionIdGenerator = AtomicLong(0L)
    private val closed = AtomicBoolean(false)
    private val failureLogLimiter = VpnLog.RateLimiter(initialBurst = 10L, everyN = 50L, maxKeys = 128)
    private val executor: ExecutorService = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "nmp-udp-worker").apply { isDaemon = true }
    }

    fun handlePacket(ipv4: Ipv4Packet, udp: UdpPacket) {
        if (closed.get()) {
            metrics.recordPacketDropped()
            return
        }

        val key = SessionKey(
            sourceIp = Ipv4Address.packToInt(ipv4.sourceIp),
            sourcePort = udp.sourcePort,
            destinationIp = Ipv4Address.packToInt(ipv4.destinationIp),
            destinationPort = udp.destinationPort
        )

        val isDns = dnsPortPredicate(udp.destinationPort)
        val dnsQueryHeader = if (isDns) {
            DnsPacketHelper.parseHeader(ipv4.rawBytes, udp.payloadOffset, udp.payloadLength)
                ?.takeIf { !it.isResponse && it.questionCount > 0 }
        } else {
            null
        }

        val session = sessions[key] ?: createSession(key, ipv4, udp, isDns) ?: run {
            // Do NOT increment dnsQueriesSent when the query was never sent over upstream.
            metrics.recordPacketDropped()
            return
        }

        if (udp.payloadLength <= 0) {
            return
        }

        val payload = ipv4.rawBytes.copyOfRange(udp.payloadOffset, udp.payloadOffset + udp.payloadLength)
        try {
            val isDnsRetry = dnsQueryHeader != null && session.pendingDnsTxIds.contains(dnsQueryHeader.transactionId)
            if (dnsQueryHeader != null && !isDnsRetry) {
                session.pendingDnsTxIds.add(dnsQueryHeader.transactionId)
            }
            session.lastActivityMs.set(clockMs())
            val datagram = DatagramPacket(payload, payload.size, session.targetAddress)
            session.socket.send(datagram)
            session.bytesSent.addAndGet(payload.size.toLong())
            upstreamProvider.onNetworkBytesSent(session.networkId, payload.size)
            perAppTrafficTracker?.recordBytesSent(session.owner, payload.size)
            if (dnsQueryHeader != null) {
                if (isDnsRetry) {
                    VpnLog.d(
                        "DNS UDP retry sent -> dst=${session.targetAddress.address.hostAddress}:${udp.destinationPort} " +
                            "origDst=${Ipv4Address.format(session.originalDestIp)} tx=0x${dnsQueryHeader.transactionId.toString(16)} " +
                            "netId=${session.networkId} type=${session.networkType} iface=${session.interfaceName ?: session.networkId}"
                    )
                } else {
                    metrics.recordDnsRequest()
                    val snap = metrics.snapshot()
                    VpnLog.d(
                        "DNS UDP query sent -> dst=${session.targetAddress.address.hostAddress}:${udp.destinationPort} " +
                            "origDst=${Ipv4Address.format(session.originalDestIp)} tx=0x${dnsQueryHeader.transactionId.toString(16)} " +
                            "(${payload.size}B) netId=${session.networkId} type=${session.networkType} " +
                            "iface=${session.interfaceName ?: session.networkId} dns=${snap.dnsQueriesSent}/${snap.dnsResponsesReceived}"
                    )
                }
            }
            metrics.recordPacketForwarded(directionFromUpstream = false, byteCount = ipv4.totalLength)
        } catch (ex: IOException) {
            if (dnsQueryHeader != null) {
                session.pendingDnsTxIds.remove(dnsQueryHeader.transactionId)
            }
            val n = failureLogLimiter.recordAndShouldLog("send:${session.targetAddress.address.hostAddress}:${udp.destinationPort}")
            if (n > 0L) {
                VpnLog.e("${if (isDns) "DNS UDP" else "UDP"} send failed (#$n) -> ${session.targetAddress}", ex)
            }
            metrics.recordError("UDP send failed: ${ex.javaClass.simpleName}: ${ex.message ?: ""}".trim())
            removeSession(key, session, ConnectionResult.IO_ERROR, ex.javaClass.simpleName)
            metrics.recordPacketDropped()
        }
    }

    private fun createSession(
        key: SessionKey,
        ipv4: Ipv4Packet,
        udp: UdpPacket,
        isDns: Boolean
    ): UdpSession? {
        if (sessions.size >= maxSessions) {
            reapExpired()
            if (sessions.size >= maxSessions) {
                VpnLog.w("UDP session limit reached ($maxSessions); dropping packet")
                metrics.recordError("UDP session limit reached ($maxSessions)")
                return null
            }
        }

        val owner = uidResolver?.resolveOwner(
            isTcp = false,
            localIp = ipv4.sourceIp,
            localPort = udp.sourcePort,
            remoteIp = ipv4.destinationIp,
            remotePort = udp.destinationPort
        )
        val evaluation = upstreamProvider.evaluateFlow(
            TrafficFlowDescriptor(
                isTcp = false,
                isDns = isDns,
                destinationIp = ipv4.destinationIp,
                destinationPort = udp.destinationPort,
                packageName = owner?.packageName
            )
        )
        val sessionId = "udp-${sessionIdGenerator.incrementAndGet()}"
        val startedAt = clockMs()
        val destEndpoint = "${Ipv4Address.format(ipv4.destinationIp)}:${udp.destinationPort}"
        val protocolLabel = if (isDns) "DNS/UDP" else "UDP"

        val failedNetworkIds = linkedSetOf<String>()
        var attempt = 0
        while (attempt <= MAX_BIND_RETRIES) {
            attempt++
            val upstream = if (failedNetworkIds.isEmpty()) {
                upstreamProvider.allocateForNewConnection(
                    appPreference = evaluation.networkPreference,
                    appPackageName = owner?.packageName,
                    priority = evaluation.priority
                )
            } else {
                upstreamProvider.allocateForNewConnectionExcluding(
                    appPreference = evaluation.networkPreference,
                    appPackageName = owner?.packageName,
                    priority = evaluation.priority,
                    excludedNetworkIds = failedNetworkIds
                )
            }
            if (upstream == null) {
                if (failedNetworkIds.isEmpty()) {
                    VpnLog.e("No active upstream network for UDP session to port ${udp.destinationPort}")
                    metrics.recordError("No active upstream network for UDP session")
                    recordHistoryDirect(
                        sessionId = sessionId,
                        startedAt = startedAt,
                        protocol = protocolLabel,
                        destinationEndpoint = destEndpoint,
                        packageName = owner?.packageName,
                        networkType = null,
                        networkId = null,
                        result = ConnectionResult.CONNECT_FAILED,
                        failureReason = "No eligible upstream network",
                        priority = evaluation.priority,
                        appliedRuleName = evaluation.matchedRule?.name
                    )
                }
                return null
            }

            val targetIpBytes = if (isDns) {
                com.nextgenfix.netmergepro.networking.ConnectionManager.resolveDnsTargetForBinding(
                    ipv4.destinationIp,
                    upstream
                )
            } else {
                ipv4.destinationIp
            }
            val targetAddress = InetSocketAddress(Ipv4Address.toInetAddress(targetIpBytes), udp.destinationPort)
            val ifaceName = upstream.summary.interfaceName ?: upstream.networkId

            val socket = try {
                socketFactory()
            } catch (ex: Exception) {
                val n = failureLogLimiter.recordAndShouldLog("create:$targetAddress")
                if (n > 0L) {
                    VpnLog.e("UDP socket creation failed (#$n) -> $targetAddress", ex)
                }
                metrics.recordError("UDP socket create failed: ${ex.javaClass.simpleName}")
                recordHistoryDirect(
                    sessionId, startedAt, protocolLabel, destEndpoint, owner?.packageName,
                    upstream.summary.networkType, upstream.networkId,
                    ConnectionResult.IO_ERROR, ex.javaClass.simpleName,
                    priority = evaluation.priority, appliedRuleName = evaluation.matchedRule?.name
                )
                return null
            }

            if (socket.isClosed || socket.isConnected) {
                val desc = describeUdpSocket(socket)
                VpnLog.e("UDP socket invalid before protect() stage=SOCKET_INVALID -> $targetAddress ($desc)")
                metrics.recordProtectFailure("Invalid UDP socket state before protect(): $desc")
                safeClose(socket)
                recordHistoryDirect(
                    sessionId, startedAt, protocolLabel, destEndpoint, owner?.packageName,
                    upstream.summary.networkType, upstream.networkId,
                    ConnectionResult.PROTECT_FAILED, "Invalid socket state",
                    priority = evaluation.priority, appliedRuleName = evaluation.matchedRule?.name
                )
                return null
            }

            // CRITICAL: Protect against VPN routing loop BEFORE binding or sending.
            val protected = try {
                socketProtector.protect(socket)
            } catch (ex: RuntimeException) {
                val n = failureLogLimiter.recordAndShouldLog("protect_ex:$targetAddress")
                if (n > 0L) {
                    VpnLog.e("VpnService.protect() threw for UDP (#$n) -> $targetAddress (${describeUdpSocket(socket)})", ex)
                }
                false
            }
            if (!protected) {
                safeClose(socket)
                val n = failureLogLimiter.recordAndShouldLog("protect_false:$targetAddress")
                if (n > 0L) {
                    VpnLog.e(
                        "VpnService.protect() rejected UDP (#$n) stage=PROTECT_UDP -> $targetAddress " +
                            "netId=${upstream.networkId} type=${upstream.summary.networkType} iface=$ifaceName (${describeUdpSocket(socket)})"
                    )
                }
                metrics.recordProtectFailure("VpnService.protect() rejected UDP socket (${describeUdpSocket(socket)})")
                upstreamProvider.onConnectionFailed(upstream.networkId, "PROTECT_UDP")
                perAppTrafficTracker?.recordConnectionFailed(owner)
                recordHistoryDirect(
                    sessionId, startedAt, protocolLabel, destEndpoint, owner?.packageName,
                    upstream.summary.networkType, upstream.networkId,
                    ConnectionResult.PROTECT_FAILED, "VpnService.protect() returned false",
                    priority = evaluation.priority, appliedRuleName = evaluation.matchedRule?.name
                )
                return null
            }

            // CRITICAL: Bind strictly to the selected upstream Android Network.
            try {
                upstream.bindUdp(socket)
                socket.soTimeout = RECEIVE_POLL_TIMEOUT_MS
            } catch (ex: Exception) {
                safeClose(socket)
                val reasonMsg = "${ex.javaClass.simpleName}: ${ex.message ?: ""}".trim()
                val isStale = com.nextgenfix.netmergepro.networking.NetworkHealthMonitor.isStaleBindError(reasonMsg)
                val n = failureLogLimiter.recordAndShouldLog("bind:${upstream.networkId}:$targetAddress")
                if (n > 0L) {
                    VpnLog.e(
                        "Network.bindSocket() failed for UDP (#$n) stage=BIND_UDP bindResult=FAIL " +
                            "netId=${upstream.networkId} type=${upstream.summary.networkType} iface=$ifaceName " +
                            "dst=$targetAddress dnsUsed=${upstream.summary.ipv4DnsServers} stale=$isStale",
                        ex
                    )
                }
                metrics.recordBindFailure("UDP bindSocket failed: $reasonMsg")
                upstreamProvider.onConnectionFailed(upstream.networkId, "BIND_UDP: $reasonMsg")
                failedNetworkIds.add(upstream.networkId)
                if (isStale && attempt <= MAX_BIND_RETRIES) {
                    VpnLog.w("Retrying UDP session $sessionId on alternate eligible network after stale netId=${upstream.networkId}")
                    continue
                }
                perAppTrafficTracker?.recordConnectionFailed(owner)
                recordHistoryDirect(
                    sessionId, startedAt, protocolLabel, destEndpoint, owner?.packageName,
                    upstream.summary.networkType, upstream.networkId,
                    ConnectionResult.BIND_FAILED, ex.javaClass.simpleName,
                    priority = evaluation.priority, appliedRuleName = evaluation.matchedRule?.name
                )
                return null
            }

            val rateScopeKey = evaluation.matchedRule?.id?.let { "rule:$it" }
                ?: owner?.packageName?.let { "app:$it" }
                ?: "global"

            val session = UdpSession(
                sessionId = sessionId,
                startedAtEpochMs = startedAt,
                key = key,
                networkId = upstream.networkId,
                networkType = upstream.summary.networkType,
                interfaceName = upstream.summary.interfaceName,
                owner = owner,
                clientIp = ipv4.sourceIp.copyOf(),
                clientPort = udp.sourcePort,
                originalDestIp = ipv4.destinationIp.copyOf(),
                originalDestPort = udp.destinationPort,
                targetAddress = targetAddress,
                socket = socket,
                isDns = isDns,
                category = evaluation.category,
                priority = evaluation.priority,
                appliedRuleName = evaluation.matchedRule?.name,
                bandwidthLimit = evaluation.bandwidthLimit,
                rateScopeKey = rateScopeKey,
                lastActivityMs = AtomicLong(startedAt)
            )

            val existing = sessions.putIfAbsent(key, session)
            if (existing != null) {
                safeClose(socket)
                return existing
            }

            metrics.recordUpstreamConnectionEstablished()
            upstreamProvider.onConnectionEstablished(upstream.networkId)
            upstreamProvider.onUdpSessionOpened(upstream.networkId)
            perAppTrafficTracker?.recordConnectionEstablished(owner, session.networkType)
            perAppTrafficTracker?.onSessionOpened(owner, session.networkType)
            metrics.setActiveUdpSessions(sessions.size)
            VpnLog.d(
                "UDP session opened id=$sessionId proto=$protocolLabel bindResult=OK " +
                    "dst=${targetAddress.address.hostAddress}:${udp.destinationPort} " +
                    "origDst=$destEndpoint prio=${session.priority} " +
                    "netId=${upstream.networkId} type=${upstream.summary.networkType} iface=$ifaceName " +
                    "dns=${upstream.summary.ipv4DnsServers} retry=${attempt - 1}"
            )
            executor.execute { receiveLoop(session) }
            return session
        }
        return null
    }

    private fun receiveLoop(session: UdpSession) {
        val receiveBuffer = ByteArray(RECEIVE_BUFFER_BYTES)
        val timeoutMs = if (session.isDns) dnsIdleTimeoutMs else idleTimeoutMs

        var exitResult = ConnectionResult.COMPLETED
        var exitReason: String? = null
        try {
            while (!closed.get() && !session.closed.get()) {
                val packet = DatagramPacket(receiveBuffer, receiveBuffer.size)
                try {
                    session.socket.receive(packet)
                } catch (_: SocketTimeoutException) {
                    val idleDuration = clockMs() - session.lastActivityMs.get()
                    if (idleDuration >= timeoutMs) {
                        if (session.isDns && session.pendingDnsTxIds.isNotEmpty()) {
                            metrics.recordDnsTimeout()
                            upstreamProvider.onDnsTimeout(session.networkId)
                            val n = failureLogLimiter.recordAndShouldLog("dns_timeout:${session.targetAddress}")
                            if (n > 0L) {
                                VpnLog.w(
                                    "DNS UDP timeout (#$n) pending=${session.pendingDnsTxIds.size} " +
                                        "dst=${session.targetAddress.address.hostAddress}:${session.originalDestPort} " +
                                        "netId=${session.networkId}"
                                )
                            }
                            exitResult = ConnectionResult.TIMEOUT
                            exitReason = "DNS query timeout"
                        } else {
                            exitResult = ConnectionResult.TIMEOUT
                            exitReason = "Idle timeout"
                        }
                        break
                    }
                    continue
                }

                val responseLen = packet.length
                if (responseLen <= 0) continue

                bandwidthLimiter?.paceDownload(
                    scopeKey = session.rateScopeKey,
                    limitBytesPerSec = session.bandwidthLimit.downloadBytesPerSecond(),
                    byteCount = responseLen,
                    isDns = session.isDns,
                    isCancelled = { closed.get() || session.closed.get() }
                )
                if (closed.get() || session.closed.get()) break

                session.lastActivityMs.set(clockMs())

                var matchedDnsResponse = false
                if (session.isDns) {
                    val header = DnsPacketHelper.parseHeader(packet.data, packet.offset, responseLen)
                    if (header == null || !header.isResponse) {
                        val n = failureLogLimiter.recordAndShouldLog("dns_invalid:${session.targetAddress}")
                        if (n > 0L) {
                            VpnLog.w("DNS UDP invalid response header (#$n) <- ${session.targetAddress} (${responseLen}B)")
                        }
                        metrics.recordPacketDropped()
                        continue
                    }
                    if (session.pendingDnsTxIds.isNotEmpty() && !session.pendingDnsTxIds.remove(header.transactionId)) {
                        val n = failureLogLimiter.recordAndShouldLog("dns_tx_mismatch:${session.targetAddress}")
                        if (n > 0L) {
                            VpnLog.w("DNS UDP response TX ID mismatch (#$n) tx=0x${header.transactionId.toString(16)} <- ${session.targetAddress}")
                        }
                        metrics.recordPacketDropped()
                        continue
                    }
                    matchedDnsResponse = true
                }

                val responsePacket = PacketCodec.buildIpv4UdpPacket(
                    srcIp = session.originalDestIp,
                    srcPort = session.originalDestPort,
                    dstIp = session.clientIp,
                    dstPort = session.clientPort,
                    payload = packet.data,
                    payloadOffset = packet.offset,
                    payloadLength = responseLen,
                    identification = ipIdGenerator.getAndIncrement(),
                    maxMtu = mtu
                )

                if (responsePacket == null) {
                    VpnLog.w("UDP response exceeded MTU ($mtu): payload=${responseLen}B from ${session.targetAddress}")
                    metrics.recordPacketDropped()
                    continue
                }

                if (packetSink.writePacket(responsePacket, responsePacket.size)) {
                    session.bytesReceived.addAndGet(responseLen.toLong())
                    metrics.recordUpstreamResponseReceived(responseLen)
                    upstreamProvider.onResponseReceived(session.networkId)
                    upstreamProvider.onNetworkBytesReceived(session.networkId, responseLen)
                    perAppTrafficTracker?.recordBytesReceived(session.owner, responseLen)
                    if (matchedDnsResponse) {
                        metrics.recordDnsResponse()
                        val snap = metrics.snapshot()
                        VpnLog.d(
                            "DNS UDP response delivered <- ${session.targetAddress.address.hostAddress}:" +
                                "${session.originalDestPort} (${responseLen}B) " +
                                "netId=${session.networkId} type=${session.networkType} " +
                                "iface=${session.interfaceName ?: session.networkId} " +
                                "dns=${snap.dnsQueriesSent}/${snap.dnsResponsesReceived}"
                        )
                    }
                    metrics.recordPacketForwarded(
                        directionFromUpstream = true,
                        byteCount = responsePacket.size
                    )
                } else {
                    metrics.recordPacketDropped()
                }
            }
        } catch (ex: IOException) {
            if (!closed.get() && !session.closed.get()) {
                val n = failureLogLimiter.recordAndShouldLog("recv:${session.targetAddress}")
                if (n > 0L) {
                    VpnLog.e("${if (session.isDns) "DNS UDP" else "UDP"} receive failed (#$n) <- ${session.targetAddress}", ex)
                }
                if (session.isDns) {
                    metrics.recordDnsReceiveError("DNS UDP receive failed: ${ex.javaClass.simpleName}")
                } else {
                    metrics.recordError("UDP receive failed: ${ex.javaClass.simpleName}")
                }
                upstreamProvider.onResponseFailed(session.networkId, "UDP_RECV: ${ex.javaClass.simpleName}")
                exitResult = ConnectionResult.IO_ERROR
                exitReason = ex.javaClass.simpleName
            }
        } catch (err: VirtualMachineError) {
            throw err
        } catch (ex: Throwable) {
            if (!closed.get() && !session.closed.get()) {
                VpnLog.e(
                    "UDP worker failure isolated | id=${session.sessionId} dst=${session.targetAddress} " +
                        "netId=${session.networkId} type=${session.networkType} err=${ex.javaClass.simpleName}",
                    ex
                )
                metrics.recordError("UDP worker failed (${session.sessionId}): ${ex.javaClass.simpleName}: ${ex.message ?: ""}".trim())
                upstreamProvider.onResponseFailed(session.networkId, "UDP_WORKER: ${ex.javaClass.simpleName}")
                exitResult = ConnectionResult.IO_ERROR
                exitReason = ex.javaClass.simpleName
            }
        } finally {
            removeSession(session.key, session, exitResult, exitReason)
        }
    }

    fun reapExpired() {
        val now = clockMs()
        val iterator = sessions.entries.iterator()
        while (iterator.hasNext()) {
            val (key, session) = iterator.next()
            val timeoutMs = if (session.isDns) dnsIdleTimeoutMs else idleTimeoutMs
            if (now - session.lastActivityMs.get() >= timeoutMs || session.closed.get()) {
                val reason = if (!session.closed.get() && session.isDns && session.pendingDnsTxIds.isNotEmpty()) {
                    metrics.recordDnsTimeout()
                    upstreamProvider.onDnsTimeout(session.networkId)
                    session.pendingDnsTxIds.clear()
                    "DNS query timeout"
                } else {
                    "Idle timeout"
                }
                removeSession(key, session, ConnectionResult.TIMEOUT, reason)
            }
        }
    }

    fun closeSessionsForNetwork(networkId: String): Int {
        val toClose = sessions.entries.filter { it.value.networkId == networkId }
        toClose.forEach { (key, session) ->
            removeSession(key, session, ConnectionResult.NETWORK_LOST, "Upstream network lost")
        }
        return toClose.size
    }

    fun activeConnections(): List<ActiveConnectionInfo> {
        return sessions.values.mapNotNull { session ->
            if (session.closed.get()) return@mapNotNull null
            val destIp = Ipv4Address.format(session.originalDestIp)
            ActiveConnectionInfo(
                sessionId = session.sessionId,
                protocol = if (session.isDns) "DNS/UDP" else "UDP",
                isDns = session.isDns,
                category = session.category,
                localEndpoint = "${Ipv4Address.format(session.clientIp)}:${session.clientPort}",
                remoteEndpoint = "$destIp:${session.originalDestPort}",
                destinationIp = destIp,
                destinationPort = session.originalDestPort,
                packageName = session.owner?.packageName,
                appName = session.owner?.appName,
                networkId = session.networkId,
                networkType = session.networkType,
                state = if (session.isDns) "DNS_ACTIVE" else "ACTIVE",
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
        removeSession(match.key, match.value, ConnectionResult.CLOSED_BY_USER, "Closed by user")
        return true
    }

    fun activeSessionCount(): Int = sessions.size

    fun closeAll() {
        if (!closed.compareAndSet(false, true)) return
        sessions.entries.toList().forEach { (key, session) ->
            removeSession(key, session, ConnectionResult.COMPLETED, null)
        }
        executor.shutdownNow()
    }

    private fun removeSession(
        key: SessionKey,
        session: UdpSession,
        result: ConnectionResult = ConnectionResult.COMPLETED,
        failureReason: String? = null
    ) {
        if (!session.closed.compareAndSet(false, true)) return
        sessions.remove(key, session)
        upstreamProvider.onUdpSessionClosed(session.networkId)
        perAppTrafficTracker?.onSessionClosed(session.owner)
        safeClose(session.socket)
        recordHistoryDirect(
            sessionId = session.sessionId,
            startedAt = session.startedAtEpochMs,
            protocol = if (session.isDns) "DNS/UDP" else "UDP",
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
        metrics.setActiveUdpSessions(sessions.size)
        VpnLog.d(
            "UDP session closed id=${session.sessionId} proto=${if (session.isDns) "DNS/UDP" else "UDP"} " +
                "netId=${session.networkId} type=${session.networkType} iface=${session.interfaceName ?: session.networkId} " +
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

    private fun safeClose(socket: DatagramSocket) {
        try {
            socket.close()
        } catch (_: RuntimeException) {
            // Already closed.
        }
    }

    private fun describeUdpSocket(socket: DatagramSocket): String {
        return "cls=${socket.javaClass.simpleName},ch=${socket.channel != null}," +
            "closed=${socket.isClosed},bound=${socket.isBound},conn=${socket.isConnected}"
    }

    private class UdpSession(
        val sessionId: String,
        val startedAtEpochMs: Long,
        val key: SessionKey,
        val networkId: String,
        val networkType: com.nextgenfix.netmergepro.model.NetworkType,
        val interfaceName: String?,
        val owner: AppConnectionOwner?,
        val clientIp: ByteArray,
        val clientPort: Int,
        val originalDestIp: ByteArray,
        val originalDestPort: Int,
        val targetAddress: InetSocketAddress,
        val socket: DatagramSocket,
        val isDns: Boolean,
        val category: TrafficCategory,
        val priority: TrafficPriority,
        val appliedRuleName: String?,
        val bandwidthLimit: BandwidthLimitSpec,
        val rateScopeKey: String,
        val lastActivityMs: AtomicLong,
        val bytesSent: AtomicLong = AtomicLong(0L),
        val bytesReceived: AtomicLong = AtomicLong(0L),
        val pendingDnsTxIds: MutableSet<Int> = ConcurrentHashMap.newKeySet(),
        val closed: AtomicBoolean = AtomicBoolean(false)
    )

    companion object {
        const val DEFAULT_MAX_UDP_SESSIONS = 128
        const val DEFAULT_UDP_IDLE_TIMEOUT_MS = 30_000L
        const val DEFAULT_DNS_IDLE_TIMEOUT_MS = 10_000L
        const val MAX_BIND_RETRIES = 2
        private const val RECEIVE_POLL_TIMEOUT_MS = 1_500
        private const val RECEIVE_BUFFER_BYTES = 2048
    }
}

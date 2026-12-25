package com.nextgenfix.netmergepro.vpn.engine

import com.nextgenfix.netmergepro.model.AppAttributionState
import com.nextgenfix.netmergepro.model.FailoverEvent
import com.nextgenfix.netmergepro.model.NetworkHealthState
import com.nextgenfix.netmergepro.model.NetworkType
import com.nextgenfix.netmergepro.model.PerAppTrafficStats
import com.nextgenfix.netmergepro.model.PerNetworkTrafficStats
import com.nextgenfix.netmergepro.model.SchedulingMode
import com.nextgenfix.netmergepro.model.UpstreamNetworkSummary
import com.nextgenfix.netmergepro.model.VpnEngineMetrics
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Lock-free tracker publishing real [VpnEngineMetrics] snapshots for every stage
 * of the packet path from TUN input -> forwarding engine -> upstream -> TUN output.
 * Zero fabricated counters.
 */
class VpnMetricsTracker {
    private val running = AtomicBoolean(false)
    private val tunPacketsReceived = AtomicLong(0L)
    private val ipv4PacketsReceived = AtomicLong(0L)
    private val tcpPacketsReceived = AtomicLong(0L)
    private val udpPacketsReceived = AtomicLong(0L)
    private val packetsAccepted = AtomicLong(0L)
    private val upstreamConnectionsEstablished = AtomicLong(0L)
    private val upstreamResponsesReceived = AtomicLong(0L)
    private val packetsWrittenToTun = AtomicLong(0L)
    private val packetsForwarded = AtomicLong(0L)
    private val packetsDropped = AtomicLong(0L)
    private val ipv6PacketsDropped = AtomicLong(0L)
    private val checksumErrors = AtomicLong(0L)
    private val parseErrors = AtomicLong(0L)
    private val activeTcpConnections = AtomicInteger(0)
    private val activeUdpSessions = AtomicInteger(0)
    private val dnsQueriesSent = AtomicLong(0L)
    private val dnsResponsesReceived = AtomicLong(0L)
    private val dnsTimeouts = AtomicLong(0L)
    private val dnsReceiveErrors = AtomicLong(0L)
    private val duplicateTcpSyns = AtomicLong(0L)
    private val bytesReceived = AtomicLong(0L)
    private val bytesTransmitted = AtomicLong(0L)
    private val protectFailures = AtomicLong(0L)
    private val bindFailures = AtomicLong(0L)
    private val tunWriteErrors = AtomicLong(0L)
    private val tunReadErrors = AtomicLong(0L)
    private val engineErrors = AtomicLong(0L)
    private val lastError = AtomicReference<String?>(null)
    private val selectedUpstream = AtomicReference<UpstreamNetworkSummary?>(null)
    private val preferredUpstreamType = AtomicReference<NetworkType?>(null)
    private val schedulingMode = AtomicReference(SchedulingMode.BALANCED)
    private val perNetworkStats = AtomicReference<List<PerNetworkTrafficStats>>(emptyList())
    private val failoverEvents = AtomicReference<List<FailoverEvent>>(emptyList())
    private val perAppStats = AtomicReference<List<PerAppTrafficStats>>(emptyList())
    private val appAttributionState = AtomicReference(AppAttributionState.NOT_STARTED)
    private val appAttributionNote = AtomicReference<String?>(null)
    private val unattributedBytes = AtomicLong(0L)

    private val _metrics = MutableStateFlow(VpnEngineMetrics())
    val metrics: StateFlow<VpnEngineMetrics> = _metrics.asStateFlow()

    fun reset(selected: UpstreamNetworkSummary? = null, preferred: NetworkType? = preferredUpstreamType.get()) {
        tunPacketsReceived.set(0L)
        ipv4PacketsReceived.set(0L)
        tcpPacketsReceived.set(0L)
        udpPacketsReceived.set(0L)
        packetsAccepted.set(0L)
        upstreamConnectionsEstablished.set(0L)
        upstreamResponsesReceived.set(0L)
        packetsWrittenToTun.set(0L)
        packetsForwarded.set(0L)
        packetsDropped.set(0L)
        ipv6PacketsDropped.set(0L)
        checksumErrors.set(0L)
        parseErrors.set(0L)
        activeTcpConnections.set(0)
        activeUdpSessions.set(0)
        dnsQueriesSent.set(0L)
        dnsResponsesReceived.set(0L)
        dnsTimeouts.set(0L)
        dnsReceiveErrors.set(0L)
        duplicateTcpSyns.set(0L)
        bytesReceived.set(0L)
        bytesTransmitted.set(0L)
        protectFailures.set(0L)
        bindFailures.set(0L)
        tunWriteErrors.set(0L)
        tunReadErrors.set(0L)
        engineErrors.set(0L)
        lastError.set(null)
        selectedUpstream.set(selected)
        preferredUpstreamType.set(preferred)
        perNetworkStats.set(emptyList())
        failoverEvents.set(emptyList())
        perAppStats.set(emptyList())
        appAttributionState.set(AppAttributionState.NOT_STARTED)
        appAttributionNote.set(null)
        unattributedBytes.set(0L)
        running.set(false)
        publish()
    }

    fun updateMultiNetworkTelemetry(
        mode: SchedulingMode,
        stats: List<PerNetworkTrafficStats>,
        events: List<FailoverEvent>
    ) {
        schedulingMode.set(mode)
        perNetworkStats.set(stats)
        failoverEvents.set(events)
        publish()
    }

    fun updatePerAppTelemetry(
        stats: List<PerAppTrafficStats>,
        state: AppAttributionState,
        note: String?,
        unattributed: Long
    ) {
        perAppStats.set(stats)
        appAttributionState.set(state)
        appAttributionNote.set(note)
        unattributedBytes.set(unattributed.coerceAtLeast(0L))
        publish()
    }

    fun setRunning(value: Boolean) {
        running.set(value)
        publish()
    }

    fun setSelectedUpstream(summary: UpstreamNetworkSummary?) {
        selectedUpstream.set(summary)
        publish()
    }

    fun setPreferredUpstreamType(type: NetworkType?) {
        preferredUpstreamType.set(type)
        publish()
    }

    fun recordPacketReceived(byteCount: Int) {
        tunPacketsReceived.incrementAndGet()
        if (byteCount > 0) bytesTransmitted.addAndGet(byteCount.toLong())
        publish()
    }

    fun recordIpv4PacketReceived() {
        ipv4PacketsReceived.incrementAndGet()
        publish()
    }

    fun recordTcpPacketReceived() {
        tcpPacketsReceived.incrementAndGet()
        packetsAccepted.incrementAndGet()
        publish()
    }

    fun recordUdpPacketReceived() {
        udpPacketsReceived.incrementAndGet()
        packetsAccepted.incrementAndGet()
        publish()
    }

    fun recordUpstreamConnectionEstablished() {
        upstreamConnectionsEstablished.incrementAndGet()
        publish()
    }

    fun recordUpstreamResponseReceived(@Suppress("UNUSED_PARAMETER") byteCount: Int) {
        upstreamResponsesReceived.incrementAndGet()
        publish()
    }

    fun recordPacketWrittenToTun() {
        packetsWrittenToTun.incrementAndGet()
        publish()
    }

    fun recordPacketForwarded(directionFromUpstream: Boolean, byteCount: Int) {
        packetsForwarded.incrementAndGet()
        if (directionFromUpstream && byteCount > 0) {
            bytesReceived.addAndGet(byteCount.toLong())
        }
        publish()
    }

    fun recordPacketDropped() {
        packetsDropped.incrementAndGet()
        publish()
    }

    fun recordParseError() {
        parseErrors.incrementAndGet()
        packetsDropped.incrementAndGet()
        publish()
    }

    fun recordChecksumError() {
        checksumErrors.incrementAndGet()
        packetsDropped.incrementAndGet()
        publish()
    }

    fun recordIpv6PacketDropped() {
        ipv6PacketsDropped.incrementAndGet()
        packetsDropped.incrementAndGet()
        publish()
    }

    fun recordDnsRequest() {
        dnsQueriesSent.incrementAndGet()
        publish()
    }

    fun recordDnsResponse() {
        dnsResponsesReceived.incrementAndGet()
        publish()
    }

    fun recordDnsTimeout() {
        dnsTimeouts.incrementAndGet()
        publish()
    }

    fun recordDnsReceiveError(message: String) {
        dnsReceiveErrors.incrementAndGet()
        engineErrors.incrementAndGet()
        lastError.set(message)
        publish()
    }

    fun recordDuplicateTcpSyn() {
        duplicateTcpSyns.incrementAndGet()
        publish()
    }

    fun recordProtectFailure(message: String) {
        protectFailures.incrementAndGet()
        engineErrors.incrementAndGet()
        lastError.set(message)
        publish()
    }

    fun recordBindFailure(message: String) {
        bindFailures.incrementAndGet()
        engineErrors.incrementAndGet()
        lastError.set(message)
        publish()
    }

    fun recordTunWriteError(message: String) {
        tunWriteErrors.incrementAndGet()
        engineErrors.incrementAndGet()
        lastError.set(message)
        publish()
    }

    fun recordTunReadError(message: String) {
        tunReadErrors.incrementAndGet()
        engineErrors.incrementAndGet()
        lastError.set(message)
        publish()
    }

    fun setActiveTcpConnections(count: Int) {
        activeTcpConnections.set(count.coerceAtLeast(0))
        publish()
    }

    fun setActiveUdpSessions(count: Int) {
        activeUdpSessions.set(count.coerceAtLeast(0))
        publish()
    }

    fun recordError(message: String) {
        engineErrors.incrementAndGet()
        lastError.set(message)
        publish()
    }

    fun clearError() {
        lastError.set(null)
        publish()
    }

    fun snapshot(): VpnEngineMetrics {
        val tunRx = tunPacketsReceived.get()
        val dnsQ = dnsQueriesSent.get()
        val perNet = perNetworkStats.get()
        val events = failoverEvents.get()
        val totalSuccess = if (perNet.isNotEmpty()) perNet.sumOf { it.successfulConnections } else upstreamConnectionsEstablished.get()
        val totalFail = if (perNet.isNotEmpty()) perNet.sumOf { it.failedConnections } else (protectFailures.get() + bindFailures.get())
        val totalUpBps = perNet.sumOf { it.uploadBps }
        val totalDownBps = perNet.sumOf { it.downloadBps }
        val activeUpstream = perNet.count {
            it.isValidated && !it.isVpn && it.isParticipating && it.healthState != NetworkHealthState.UNHEALTHY
        }
        return VpnEngineMetrics(
            isRunning = running.get(),
            tunPacketsReceived = tunRx,
            ipv4PacketsReceived = ipv4PacketsReceived.get(),
            tcpPacketsReceived = tcpPacketsReceived.get(),
            udpPacketsReceived = udpPacketsReceived.get(),
            packetsAccepted = packetsAccepted.get(),
            upstreamConnectionsEstablished = upstreamConnectionsEstablished.get(),
            upstreamResponsesReceived = upstreamResponsesReceived.get(),
            packetsWrittenToTun = packetsWrittenToTun.get(),
            packetsDropped = packetsDropped.get(),
            ipv6PacketsDropped = ipv6PacketsDropped.get(),
            checksumErrors = checksumErrors.get(),
            parseErrors = parseErrors.get(),
            activeTcpConnections = activeTcpConnections.get(),
            activeUdpSessions = activeUdpSessions.get(),
            dnsQueriesSent = dnsQ,
            dnsResponsesReceived = dnsResponsesReceived.get(),
            dnsTimeouts = dnsTimeouts.get(),
            dnsReceiveErrors = dnsReceiveErrors.get(),
            duplicateTcpSyns = duplicateTcpSyns.get(),
            packetsReceived = tunRx,
            packetsForwarded = packetsForwarded.get(),
            dnsRequestCount = dnsQ,
            bytesReceived = bytesReceived.get(),
            bytesTransmitted = bytesTransmitted.get(),
            protectFailures = protectFailures.get(),
            bindFailures = bindFailures.get(),
            tunWriteErrors = tunWriteErrors.get(),
            tunReadErrors = tunReadErrors.get(),
            engineErrors = engineErrors.get(),
            lastError = lastError.get(),
            selectedUpstream = selectedUpstream.get(),
            preferredUpstreamType = preferredUpstreamType.get(),
            schedulingMode = schedulingMode.get(),
            perNetworkStats = perNet,
            failoverEvents = events,
            totalSuccessfulConnections = totalSuccess,
            totalFailedConnections = totalFail,
            totalUploadBps = totalUpBps,
            totalDownloadBps = totalDownBps,
            activeUpstreamCount = activeUpstream,
            perAppStats = perAppStats.get(),
            appAttributionState = appAttributionState.get(),
            appAttributionNote = appAttributionNote.get(),
            unattributedBytes = unattributedBytes.get()
        )
    }

    private fun publish() {
        _metrics.value = snapshot()
    }
}

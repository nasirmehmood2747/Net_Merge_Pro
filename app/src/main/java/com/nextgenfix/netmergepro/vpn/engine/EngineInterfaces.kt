package com.nextgenfix.netmergepro.vpn.engine

import com.nextgenfix.netmergepro.model.UpstreamNetworkSummary
import com.nextgenfix.netmergepro.model.VpnEngineMetrics
import kotlinx.coroutines.flow.StateFlow
import java.io.IOException
import java.net.DatagramSocket
import java.net.Socket

/**
 * Uniquely identifies an IPv4 transport flow tuple.
 */
data class SessionKey(
    val sourceIp: Int,
    val sourcePort: Int,
    val destinationIp: Int,
    val destinationPort: Int
)

/**
 * Protects upstream sockets against VPN routing loops (`VpnService.protect`).
 * Returning false means the socket MUST be closed and never connected.
 */
interface SocketProtector {
    fun protect(socket: Socket): Boolean
    fun protect(socket: DatagramSocket): Boolean
}

/**
 * Represents a single active upstream Android network binding.
 * Both [protect] (via [SocketProtector]) and [bindTcp]/[bindUdp] MUST succeed
 * before connecting any upstream socket.
 */
class UpstreamBinding(
    val summary: UpstreamNetworkSummary,
    private val tcpBinder: (Socket) -> Unit,
    private val udpBinder: (DatagramSocket) -> Unit,
    val otherNetworkDnsServers: Set<String> = emptySet()
) {
    val networkId: String get() = summary.networkId

    @Throws(IOException::class)
    fun bindTcp(socket: Socket) = tcpBinder(socket)

    @Throws(IOException::class)
    fun bindUdp(socket: DatagramSocket) = udpBinder(socket)
}

/**
 * Provides upstream network bindings and real DNS servers.
 * Phase 5 adds default-implemented multi-network allocation, health feedback, and
 * per-network traffic hooks so existing single-upstream test providers remain compatible.
 */
interface UpstreamNetworkProvider {
    fun currentUpstream(): UpstreamBinding?
    fun allocateForNewConnection(): UpstreamBinding? = currentUpstream()
    fun allocateForNewConnection(
        appPreference: com.nextgenfix.netmergepro.model.AppNetworkPreference,
        appPackageName: String? = null
    ): UpstreamBinding? = allocateForNewConnection()
    fun allocateForNewConnection(
        appPreference: com.nextgenfix.netmergepro.model.AppNetworkPreference,
        appPackageName: String?,
        priority: com.nextgenfix.netmergepro.model.TrafficPriority
    ): UpstreamBinding? = allocateForNewConnection(appPreference, appPackageName)
    fun allocateForNewConnectionExcluding(
        appPreference: com.nextgenfix.netmergepro.model.AppNetworkPreference,
        appPackageName: String?,
        priority: com.nextgenfix.netmergepro.model.TrafficPriority,
        excludedNetworkIds: Set<String>
    ): UpstreamBinding? = allocateForNewConnection(appPreference, appPackageName, priority)
        ?.takeIf { it.networkId !in excludedNetworkIds }
    fun evaluateFlow(
        flow: com.nextgenfix.netmergepro.networking.TrafficFlowDescriptor
    ): com.nextgenfix.netmergepro.networking.RuleEvaluationResult =
        com.nextgenfix.netmergepro.networking.RuleEvaluationResult(
            matchedRule = null,
            category = com.nextgenfix.netmergepro.networking.TrafficClassifier.classify(
                isTcp = flow.isTcp,
                isDns = flow.isDns,
                destinationPort = flow.destinationPort
            ),
            networkPreference = preferenceForPackage(flow.packageName),
            priority = if (flow.isDns) {
                com.nextgenfix.netmergepro.model.TrafficPriority.CRITICAL
            } else {
                com.nextgenfix.netmergepro.model.TrafficPriority.NORMAL
            },
            bandwidthLimit = com.nextgenfix.netmergepro.model.BandwidthLimitSpec.UNLIMITED,
            reason = "Default policy"
        )
    fun preferenceForPackage(packageName: String?): com.nextgenfix.netmergepro.model.AppNetworkPreference =
        com.nextgenfix.netmergepro.model.AppNetworkPreference.AUTO
    fun allBindings(): List<UpstreamBinding> = listOfNotNull(currentUpstream())
    fun currentSchedulingMode(): com.nextgenfix.netmergepro.model.SchedulingMode =
        com.nextgenfix.netmergepro.model.SchedulingMode.BALANCED

    fun onConnectionEstablished(networkId: String) {}
    fun onConnectionFailed(networkId: String, reason: String) {}
    fun onDnsTimeout(networkId: String) {}
    fun onResponseReceived(networkId: String) {}
    fun onResponseFailed(networkId: String, reason: String) {}
    fun onNetworkBytesSent(networkId: String, byteCount: Int) {}
    fun onNetworkBytesReceived(networkId: String, byteCount: Int) {}
    fun onTcpSessionOpened(networkId: String) {}
    fun onTcpSessionClosed(networkId: String) {}
    fun onUdpSessionOpened(networkId: String) {}
    fun onUdpSessionClosed(networkId: String) {}
}

/**
 * Thread-safe sink for writing IPv4 response packets back to the Android TUN interface.
 */
interface EnginePacketSink {
    fun writePacket(packet: ByteArray, length: Int = packet.size): Boolean
}

/**
 * Abstraction for the forwarding engine so [com.nextgenfix.netmergepro.service.NetworkVpnService]
 * can be unit/Robolectric tested with deterministic stubs while running the real engine in production.
 */
interface VpnForwardingEngineContract {
    val metrics: StateFlow<VpnEngineMetrics>
    fun start(): Result<Unit>
    fun stop()
    fun onUpstreamNetworkLost(networkId: String)
    fun onUpstreamChanged(summary: UpstreamNetworkSummary?)
    fun activeConnections(): List<com.nextgenfix.netmergepro.model.ActiveConnectionInfo> = emptyList()
    fun closeSessionById(sessionId: String): Boolean = false
}

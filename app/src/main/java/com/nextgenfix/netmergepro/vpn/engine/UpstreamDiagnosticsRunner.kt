package com.nextgenfix.netmergepro.vpn.engine

import com.nextgenfix.netmergepro.model.DiagnosticCheckResult
import com.nextgenfix.netmergepro.model.DiagnosticStatus
import com.nextgenfix.netmergepro.model.UpstreamDiagnosticReport
import com.nextgenfix.netmergepro.model.UpstreamNetworkSummary
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.channels.DatagramChannel
import java.nio.channels.SocketChannel

/**
 * Safe upstream diagnostic probe that runs WITHOUT enabling a default-route VPN.
 * Distinguishes:
 * - Upstream network availability & validation
 * - IPv4 DNS configuration in LinkProperties
 * - `Network.bindSocket()` for UDP and TCP
 * - Real UDP DNS query/response reachability
 * - Real TCP connect reachability
 *
 * Honestly notes that `VpnService.protect()` and TUN packet writeback can only be
 * verified while `NetworkVpnService` is active.
 */
object UpstreamDiagnosticsRunner {

    private const val PROBE_TIMEOUT_MS = 4_000
    private const val FALLBACK_DNS_IPV4 = "8.8.8.8"
    private const val FALLBACK_TCP_HOST_IPV4 = "1.1.1.1"
    private const val FALLBACK_TCP_PORT = 443

    fun run(
        upstreamProvider: UpstreamNetworkProvider,
        tcpSocketFactory: () -> Socket = { SocketChannel.open().socket() },
        udpSocketFactory: () -> DatagramSocket = { DatagramChannel.open().socket() },
        tcpTargetIpOverride: String? = null,
        tcpTargetPortOverride: Int? = null,
        dnsTargetIpOverride: String? = null,
        dnsTargetPortOverride: Int? = null,
        dnsFallbackIpOverride: String? = null,
        dnsFallbackPortOverride: Int? = null,
        clockMs: () -> Long = { System.currentTimeMillis() }
    ): UpstreamDiagnosticReport {
        val checks = mutableListOf<DiagnosticCheckResult>()
        val binding = upstreamProvider.currentUpstream()

        if (binding == null) {
            VpnLog.e("Diagnostic: No active upstream network available")
            checks.add(
                DiagnosticCheckResult(
                    id = "upstream",
                    title = "Upstream Network",
                    status = DiagnosticStatus.FAIL,
                    detail = "No active internet-capable network detected."
                )
            )
            checks.add(
                DiagnosticCheckResult(
                    id = "vpn_context",
                    title = "VPN Protect & TUN Writeback",
                    status = DiagnosticStatus.SKIPPED,
                    detail = "Requires an active VpnService session."
                )
            )
            return UpstreamDiagnosticReport(
                isRunning = false,
                checks = checks,
                testedAtEpochMs = clockMs()
            )
        }

        val summary: UpstreamNetworkSummary = binding.summary
        checks.add(
            DiagnosticCheckResult(
                id = "upstream",
                title = "Upstream Network",
                status = if (summary.isValidated) DiagnosticStatus.PASS else DiagnosticStatus.WARN,
                detail = "${summary.networkType} (${summary.interfaceName ?: summary.networkId})" +
                    if (summary.isValidated) " · validated" else " · NOT validated"
            )
        )

        val dnsConfigStatus = if (summary.ipv4DnsServers.isNotEmpty() && !summary.usingFallbackDns) {
            DiagnosticStatus.PASS
        } else {
            DiagnosticStatus.WARN
        }
        checks.add(
            DiagnosticCheckResult(
                id = "dns_config",
                title = "IPv4 DNS Configuration",
                status = dnsConfigStatus,
                detail = if (summary.ipv4DnsServers.isNotEmpty()) {
                    "DNS: ${summary.ipv4DnsServers.joinToString(", ")}"
                } else {
                    "No IPv4 DNS in LinkProperties; VPN will fall back to $FALLBACK_DNS_IPV4."
                }
            )
        )

        // 1. UDP socket bind + DNS query/response probe (configured DNS + independent fallback DNS)
        val dnsTarget = dnsTargetIpOverride
            ?: summary.ipv4DnsServers.firstOrNull()
            ?: FALLBACK_DNS_IPV4
        val dnsPort = dnsTargetPortOverride ?: DnsPacketHelper.DNS_PORT
        checks.add(
            probeUdpDns(
                binding = binding,
                checkId = "udp_dns",
                checkTitle = if (summary.ipv4DnsServers.isNotEmpty() && !summary.usingFallbackDns) {
                    "Configured DNS Probe ($dnsTarget)"
                } else {
                    "UDP & DNS Probe ($dnsTarget)"
                },
                targetIp = dnsTarget,
                port = dnsPort,
                udpSocketFactory = udpSocketFactory
            )
        )

        val fallbackTarget = dnsFallbackIpOverride ?: FALLBACK_DNS_IPV4
        val fallbackPort = dnsFallbackPortOverride ?: DnsPacketHelper.DNS_PORT
        if (dnsTarget != fallbackTarget || dnsPort != fallbackPort) {
            checks.add(
                probeUdpDns(
                    binding = binding,
                    checkId = "udp_dns_fallback",
                    checkTitle = "Fallback DNS Probe ($fallbackTarget)",
                    targetIp = fallbackTarget,
                    port = fallbackPort,
                    udpSocketFactory = udpSocketFactory
                )
            )
        }

        // 2. TCP socket bind + connect probe
        val tcpTarget = tcpTargetIpOverride ?: FALLBACK_TCP_HOST_IPV4
        val tcpPort = tcpTargetPortOverride ?: FALLBACK_TCP_PORT
        checks.add(probeTcpConnect(binding, tcpTarget, tcpPort, tcpSocketFactory))

        // 3. Honest note about active-VPN-only checks
        checks.add(
            DiagnosticCheckResult(
                id = "vpn_context",
                title = "VPN Protect & TUN Writeback",
                status = DiagnosticStatus.SKIPPED,
                detail = "Verified only while VPN is running. Check Statistics counters & Logcat tag NetMergeVPN."
            )
        )

        VpnLog.i("Upstream diagnostic complete: " + checks.joinToString(" | ") { "${it.id}=${it.status}" })
        return UpstreamDiagnosticReport(
            isRunning = false,
            checks = checks,
            testedAtEpochMs = clockMs()
        )
    }

    private fun probeUdpDns(
        binding: UpstreamBinding,
        checkId: String,
        checkTitle: String,
        targetIp: String,
        port: Int,
        udpSocketFactory: () -> DatagramSocket
    ): DiagnosticCheckResult {
        val socket = try {
            udpSocketFactory()
        } catch (ex: Exception) {
            VpnLog.e("Diagnostic UDP socket create failed ($checkId)", ex)
            return DiagnosticCheckResult(
                id = checkId,
                title = checkTitle,
                status = DiagnosticStatus.FAIL,
                detail = "UDP socket create failed: ${ex.javaClass.simpleName}: ${ex.message ?: ""}".trim()
            )
        }

        return socket.use { udp ->
            try {
                binding.bindUdp(udp)
            } catch (ex: Exception) {
                VpnLog.e("Diagnostic UDP bindSocket failed ($checkId)", ex)
                return DiagnosticCheckResult(
                    id = checkId,
                    title = checkTitle,
                    status = DiagnosticStatus.FAIL,
                    detail = "UDP bindSocket failed: ${ex.javaClass.simpleName}: ${ex.message ?: ""}".trim()
                )
            }

            try {
                udp.soTimeout = PROBE_TIMEOUT_MS
                val txId = 0x4E4D
                val query = DnsPacketHelper.buildDiagnosticDnsQuery(txId)
                val ipBytes = Ipv4Address.parse(targetIp)
                    ?: return DiagnosticCheckResult(
                        id = checkId,
                        title = checkTitle,
                        status = DiagnosticStatus.FAIL,
                        detail = "Invalid IPv4 DNS target: $targetIp"
                    )
                val dest = InetSocketAddress(Ipv4Address.toInetAddress(ipBytes), port)
                udp.send(DatagramPacket(query, query.size, dest))

                val replyBuf = ByteArray(1500)
                val reply = DatagramPacket(replyBuf, replyBuf.size)
                udp.receive(reply)
                val header = DnsPacketHelper.parseHeader(reply.data, reply.offset, reply.length)
                val matched = header != null && header.isResponse && header.transactionId == txId
                DiagnosticCheckResult(
                    id = checkId,
                    title = checkTitle,
                    status = if (matched) DiagnosticStatus.PASS else DiagnosticStatus.WARN,
                    detail = if (matched) {
                        "Valid matched DNS response (${reply.length}B) from $targetIp:$port"
                    } else {
                        "Reply received (${reply.length}B) from $targetIp:$port (TX ID mismatch or non-DNS header)"
                    }
                )
            } catch (ex: Exception) {
                VpnLog.e("Diagnostic UDP DNS probe failed ($checkId) -> $targetIp:$port", ex)
                DiagnosticCheckResult(
                    id = checkId,
                    title = checkTitle,
                    status = DiagnosticStatus.FAIL,
                    detail = "DNS failed ($targetIp:$port): ${ex.javaClass.simpleName}: ${ex.message ?: ""}".trim()
                )
            }
        }
    }

    private fun probeTcpConnect(
        binding: UpstreamBinding,
        targetIp: String,
        port: Int,
        tcpSocketFactory: () -> Socket
    ): DiagnosticCheckResult {
        val socket = try {
            tcpSocketFactory()
        } catch (ex: Exception) {
            VpnLog.e("Diagnostic TCP socket create failed", ex)
            return DiagnosticCheckResult(
                id = "tcp_connect",
                title = "TCP Connect Probe",
                status = DiagnosticStatus.FAIL,
                detail = "TCP socket create failed: ${ex.javaClass.simpleName}: ${ex.message ?: ""}".trim()
            )
        }

        return socket.use { tcp ->
            try {
                binding.bindTcp(tcp)
            } catch (ex: Exception) {
                VpnLog.e("Diagnostic TCP bindSocket failed", ex)
                return DiagnosticCheckResult(
                    id = "tcp_connect",
                    title = "TCP Connect Probe",
                    status = DiagnosticStatus.FAIL,
                    detail = "TCP bindSocket failed: ${ex.javaClass.simpleName}: ${ex.message ?: ""}".trim()
                )
            }

            try {
                val ipBytes = Ipv4Address.parse(targetIp)
                    ?: return DiagnosticCheckResult(
                        id = "tcp_connect",
                        title = "TCP Connect Probe",
                        status = DiagnosticStatus.FAIL,
                        detail = "Invalid IPv4 TCP target: $targetIp"
                    )
                tcp.connect(
                    InetSocketAddress(Ipv4Address.toInetAddress(ipBytes), port),
                    PROBE_TIMEOUT_MS
                )
                DiagnosticCheckResult(
                    id = "tcp_connect",
                    title = "TCP Connect Probe",
                    status = DiagnosticStatus.PASS,
                    detail = "Connected to $targetIp:$port via bound upstream socket"
                )
            } catch (ex: Exception) {
                VpnLog.e("Diagnostic TCP connect failed -> $targetIp:$port", ex)
                DiagnosticCheckResult(
                    id = "tcp_connect",
                    title = "TCP Connect Probe",
                    status = DiagnosticStatus.FAIL,
                    detail = "TCP failed ($targetIp:$port): ${ex.javaClass.simpleName}: ${ex.message ?: ""}".trim()
                )
            }
        }
    }
}

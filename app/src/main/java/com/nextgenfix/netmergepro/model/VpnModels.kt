package com.nextgenfix.netmergepro.model

/**
 * Explicit lifecycle states for the Android VpnService infrastructure.
 */
enum class VpnStatus {
    DISCONNECTED,
    REQUESTING_PERMISSION,
    STARTING,
    CONNECTED,
    STOPPING,
    ERROR
}

/**
 * Immutable snapshot representing the real state of [com.nextgenfix.netmergepro.service.NetworkVpnService].
 * [CONNECTED] is emitted only after VpnService.Builder.establish() returns a valid ParcelFileDescriptor.
 */
data class VpnState(
    val status: VpnStatus = VpnStatus.DISCONNECTED,
    val sessionName: String? = null,
    val interfaceAddress: String? = null,
    val errorMessage: String? = null,
    val notificationPermissionDenied: Boolean = false,
    val connectedSinceEpochMs: Long? = null
) {
    val isActiveOrTransitioning: Boolean
        get() = status == VpnStatus.STARTING ||
            status == VpnStatus.CONNECTED ||
            status == VpnStatus.STOPPING
}

/**
 * Summary of the single upstream network currently bound by the Phase 4 VPN forwarding engine.
 * Contains no fabricated metadata.
 */
data class UpstreamNetworkSummary(
    val networkId: String,
    val networkType: NetworkType,
    val interfaceName: String? = null,
    val ipv4DnsServers: List<String> = emptyList(),
    val isValidated: Boolean = false,
    val isDefaultNetwork: Boolean = false,
    val usingFallbackDns: Boolean = false
)

enum class NetworkHealthState {
    HEALTHY,
    DEGRADED,
    UNHEALTHY
}

data class NetworkHealthSnapshot(
    val networkId: String,
    val networkType: NetworkType,
    val state: NetworkHealthState = NetworkHealthState.HEALTHY,
    val consecutiveConnectFailures: Int = 0,
    val consecutiveDnsTimeouts: Int = 0,
    val consecutiveResponseFailures: Int = 0,
    val reason: String? = null,
    val lastUpdatedEpochMs: Long = 0L
)

data class PerNetworkTrafficStats(
    val networkId: String,
    val networkType: NetworkType,
    val interfaceName: String? = null,
    val isValidated: Boolean = false,
    val isVpn: Boolean = false,
    val isParticipating: Boolean = true,
    val healthState: NetworkHealthState = NetworkHealthState.HEALTHY,
    val healthReason: String? = null,
    val weight: Int = 50,
    val priority: Int = 1,
    val bytesSent: Long = 0L,
    val bytesReceived: Long = 0L,
    val activeTcpConnections: Int = 0,
    val activeUdpSessions: Int = 0,
    val successfulConnections: Long = 0L,
    val failedConnections: Long = 0L,
    val uploadBps: Long = 0L,
    val downloadBps: Long = 0L,
    val utilizationPercentage: Float? = null,
    val connectedDurationMs: Long = 0L
) {
    val activeConnections: Int get() = activeTcpConnections + activeUdpSessions
    val totalBytes: Long get() = bytesSent + bytesReceived
}

data class FailoverEvent(
    val timestampEpochMs: Long,
    val networkId: String,
    val networkType: NetworkType,
    val fromState: NetworkHealthState,
    val toState: NetworkHealthState,
    val reason: String,
    val closedSessions: Int = 0
)

/**
 * Real packet-path counters emitted by the VPN packet-processing and forwarding engine.
 * Every counter starts at zero and increments strictly from actual events.
 */
data class VpnEngineMetrics(
    val isRunning: Boolean = false,
    // Packet-path stage counters
    val tunPacketsReceived: Long = 0L,
    val ipv4PacketsReceived: Long = 0L,
    val tcpPacketsReceived: Long = 0L,
    val udpPacketsReceived: Long = 0L,
    val packetsAccepted: Long = 0L,
    val upstreamConnectionsEstablished: Long = 0L,
    val upstreamResponsesReceived: Long = 0L,
    val packetsWrittenToTun: Long = 0L,
    val packetsDropped: Long = 0L,
    val ipv6PacketsDropped: Long = 0L,
    val checksumErrors: Long = 0L,
    val parseErrors: Long = 0L,
    // Protocol & session counters
    val activeTcpConnections: Int = 0,
    val activeUdpSessions: Int = 0,
    val dnsQueriesSent: Long = 0L,
    val dnsResponsesReceived: Long = 0L,
    val dnsTimeouts: Long = 0L,
    val dnsReceiveErrors: Long = 0L,
    val duplicateTcpSyns: Long = 0L,
    // Legacy/summary aliases kept in sync with real counters
    val packetsReceived: Long = 0L,
    val packetsForwarded: Long = 0L,
    val dnsRequestCount: Long = 0L,
    val bytesReceived: Long = 0L,
    val bytesTransmitted: Long = 0L,
    // Failure counters
    val protectFailures: Long = 0L,
    val bindFailures: Long = 0L,
    val tunWriteErrors: Long = 0L,
    val tunReadErrors: Long = 0L,
    val engineErrors: Long = 0L,
    val lastError: String? = null,
    val selectedUpstream: UpstreamNetworkSummary? = null,
    val preferredUpstreamType: NetworkType? = null,
    // Phase 5 multi-network connection-level load balancing telemetry
    val schedulingMode: SchedulingMode = SchedulingMode.BALANCED,
    val perNetworkStats: List<PerNetworkTrafficStats> = emptyList(),
    val failoverEvents: List<FailoverEvent> = emptyList(),
    val totalSuccessfulConnections: Long = 0L,
    val totalFailedConnections: Long = 0L,
    val totalUploadBps: Long = 0L,
    val totalDownloadBps: Long = 0L,
    val activeUpstreamCount: Int = 0,
    // Phase 6 real UID-attributed per-app traffic stats (never fabricated)
    val perAppStats: List<PerAppTrafficStats> = emptyList(),
    val appAttributionState: AppAttributionState = AppAttributionState.NOT_STARTED,
    val appAttributionNote: String? = null,
    val unattributedBytes: Long = 0L
)

enum class DiagnosticStatus {
    PASS,
    WARN,
    FAIL,
    SKIPPED
}

data class DiagnosticCheckResult(
    val id: String,
    val title: String,
    val status: DiagnosticStatus,
    val detail: String
)

data class UpstreamDiagnosticReport(
    val isRunning: Boolean = false,
    val checks: List<DiagnosticCheckResult> = emptyList(),
    val testedAtEpochMs: Long? = null
)

/**
 * Result returned by VPN control requests triggered from the repository or UI.
 */
sealed interface VpnCommandResult {
    data object Dispatched : VpnCommandResult
    data object PermissionRequired : VpnCommandResult
    data object AlreadyRunning : VpnCommandResult
    data object AlreadyStopped : VpnCommandResult
    data class Failed(val message: String) : VpnCommandResult
}

/**
 * Honest runtime status of the feature-flagged Phase B1 Go native engine foundation.
 * Kept separate from [VpnEngineMetrics] so packet counters remain zero-distortion.
 */
data class GoEngineStatus(
    val featureFlagEnabled: Boolean = false,
    val nativeLibraryLoaded: Boolean = false,
    val goEngineInitialized: Boolean = false,
    val packetStackInitialized: Boolean = false,
    val packetForwardingActive: Boolean = false,
    val fallbackToKotlin: Boolean = false,
    val activeBackendLabel: String = "Kotlin",
    val engineVersion: String? = null,
    val lastError: String? = null
) {
    val shouldDisplayCard: Boolean
        get() = featureFlagEnabled ||
            nativeLibraryLoaded ||
            goEngineInitialized ||
            fallbackToKotlin
}

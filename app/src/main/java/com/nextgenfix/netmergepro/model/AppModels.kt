package com.nextgenfix.netmergepro.model

/**
 * Appearance theme modes supported by NetMergePro.
 */
enum class ThemeMode(val storageKey: String) {
    SYSTEM("system"),
    DARK("dark"),
    LIGHT("light");

    companion object {
        fun fromKey(key: String?): ThemeMode =
            entries.firstOrNull { it.storageKey == key } ?: DARK
    }
}

/**
 * Physical or logical network interface types managed by NetMergePro.
 */
enum class NetworkType(val storageKey: String) {
    WIFI("wifi"),
    MOBILE("mobile"),
    ETHERNET("ethernet");

    companion object {
        fun fromKey(key: String?): NetworkType =
            entries.firstOrNull { it.storageKey == key } ?: WIFI
    }
}

/**
 * Connection state reported for a network interface or overall connectivity.
 * Distinguishes validated internet access from raw interface availability.
 */
enum class ConnectionState {
    /** Network interface is connected and Android validated internet access. */
    CONNECTED,

    /** Network interface is connected, but internet validation has not succeeded. */
    CONNECTED_NO_INTERNET,

    /** Network interface is available, internet capability/connection not yet confirmed. */
    AVAILABLE,

    /** No active network detected for this interface type. */
    DISCONNECTED,

    /** Network state could not be determined due to unavailable system service or error. */
    UNKNOWN,

    /** Required system permission was denied by the OS. */
    PERMISSION_REQUIRED,

    /** Legacy/Phase 1 placeholder state when monitoring is not started. */
    UNAVAILABLE,

    /** Error reading network state. */
    ERROR
}

/**
 * User-selectable load-balancing strategies.
 * Persisted locally; traffic distribution algorithms activate in later phases.
 */
enum class LoadBalancingMode(val storageKey: String) {
    SMART("smart"),
    EQUAL("equal"),
    PRIORITY("priority"),
    SPEED("speed"),
    STABILITY("stability");

    companion object {
        fun fromKey(key: String?): LoadBalancingMode =
            entries.firstOrNull { it.storageKey == key } ?: SMART
    }
}

/**
 * Connection-level multi-network scheduling modes introduced in Phase 5.
 * Each new TCP/UDP connection is deterministically assigned one healthy upstream Android Network.
 * This is NOT packet-level bonding or single-flow bandwidth aggregation.
 */
enum class SchedulingMode(val storageKey: String) {
    PRIORITY("priority"),
    WEIGHTED("weighted"),
    BALANCED("balanced"),
    WIFI_FIRST("wifi_first"),
    CELLULAR_FIRST("cellular_first");

    companion object {
        fun fromKey(key: String?): SchedulingMode =
            entries.firstOrNull { it.storageKey == key } ?: BALANCED
    }
}

/**
 * Target polling interval for traffic monitoring.
 */
enum class MonitoringInterval(val intervalMs: Long) {
    MS_500(500L),
    SEC_1(1_000L),
    SEC_2(2_000L),
    SEC_5(5_000L);

    companion object {
        fun fromMillis(ms: Long?): MonitoringInterval =
            entries.firstOrNull { it.intervalMs == ms } ?: SEC_1
    }
}

/**
 * Metered data usage warning threshold options (0 = disabled).
 */
enum class DataWarningThreshold(val thresholdGb: Int) {
    OFF(0),
    GB_1(1),
    GB_5(5),
    GB_10(10),
    GB_25(25),
    GB_50(50);

    companion object {
        fun fromGb(gb: Int?): DataWarningThreshold =
            entries.firstOrNull { it.thresholdGb == gb } ?: OFF
    }
}

/**
 * Diagnostic log verbosity for the in-memory bounded ring buffer and Logcat output.
 */
enum class LogLevel(val storageKey: String, val priority: Int) {
    MINIMAL("minimal", 1),
    STANDARD("standard", 2),
    VERBOSE("verbose", 3);

    companion object {
        fun fromKey(key: String?): LogLevel =
            entries.firstOrNull { it.storageKey == key } ?: STANDARD
    }
}

/**
 * Retention window for persisted historical hourly analytics buckets.
 */
enum class RetentionDays(val days: Int) {
    DAYS_7(7),
    DAYS_14(14),
    DAYS_30(30);

    companion object {
        fun fromDays(days: Int?): RetentionDays =
            entries.firstOrNull { it.days == days } ?: DAYS_30
    }
}

/**
 * User preference for how aggressively health-based failover reacts to repeated issues.
 */
enum class FailoverSensitivity(val storageKey: String) {
    FAST("fast"),
    BALANCED("balanced"),
    CONSERVATIVE("conservative");

    companion object {
        fun fromKey(key: String?): FailoverSensitivity =
            entries.firstOrNull { it.storageKey == key } ?: BALANCED
    }
}

/**
 * Status of the multi-network merging engine.
 */
enum class MergeEngineState {
    /** Legacy Phase 1 contract stub state. */
    PHASE1_UNAVAILABLE,

    /** Ready to start. */
    IDLE,

    /** Actively routing/monitoring traffic. */
    ACTIVE,

    /** Gracefully shutting down active session. */
    STOPPING
}

/**
 * Raw Android network snapshot discovered via ConnectivityManager.
 * Nullable fields represent information unavailable due to OS limits or permissions.
 */
data class DetectedNetwork(
    val networkId: String,
    val networkType: NetworkType,
    val connectionState: ConnectionState,
    val hasInternetCapability: Boolean,
    val isInternetValidated: Boolean,
    val isDefaultNetwork: Boolean = false,
    val isVpn: Boolean = false,
    val isAvailable: Boolean = true,
    val isNotVpnCapability: Boolean = true,
    val interfaceName: String? = null,
    val ipAddresses: List<String> = emptyList(),
    val dnsServers: List<String> = emptyList(),
    val ssid: String? = null,
    val ssidRestricted: Boolean = false,
    val carrierName: String? = null,
    val networkTechnology: String? = null,
    val linkSpeedMbps: Int? = null,
    val downstreamBandwidthKbps: Int? = null,
    val upstreamBandwidthKbps: Int? = null,
    val lastUpdatedEpochMs: Long = 0L
)

/**
 * Immutable UI-facing snapshot of a single network interface type.
 * Nullable fields represent genuinely unavailable telemetry (no fabricated values).
 */
data class NetworkInterfaceStatus(
    val type: NetworkType,
    val connectionState: ConnectionState = ConnectionState.DISCONNECTED,
    val isParticipating: Boolean = true,
    val primaryLabel: String? = null,
    val secondaryLabel: String? = null,
    val networkId: String? = null,
    val hasInternetCapability: Boolean = false,
    val isInternetValidated: Boolean = false,
    val isDefaultNetwork: Boolean = false,
    val interfaceName: String? = null,
    val dnsServers: List<String> = emptyList(),
    val ssid: String? = null,
    val ssidRestricted: Boolean = false,
    val carrierName: String? = null,
    val networkTechnology: String? = null,
    val linkSpeedMbps: Int? = null,
    val downstreamBandwidthKbps: Int? = null,
    val upstreamBandwidthKbps: Int? = null,
    val lastUpdatedEpochMs: Long? = null,
    val downloadBps: Long? = null,
    val uploadBps: Long? = null,
    val sharePercentage: Float? = null,
    val activeConnections: Int = 0,
    val successfulConnections: Long = 0L,
    val failedConnections: Long = 0L,
    val totalBytesSent: Long = 0L,
    val totalBytesReceived: Long = 0L,
    val weight: Int = 50,
    val priority: Int = 1,
    val healthState: NetworkHealthState? = null,
    val healthReason: String? = null
)

/**
 * Combined session traffic metrics.
 * Speed and byte totals remain null when no live forwarding telemetry has been recorded.
 */
data class TrafficSummary(
    val downloadBps: Long? = null,
    val uploadBps: Long? = null,
    val totalDownloadedBytes: Long? = null,
    val totalUploadedBytes: Long? = null,
    val sessionDurationSeconds: Long = 0L,
    val activeNetworkCount: Int = 0,
    val connectedNoInternetCount: Int = 0,
    val totalInterfaceCount: Int = NetworkType.entries.size,
    val overallState: ConnectionState = ConnectionState.DISCONNECTED
)

/**
 * Single timestamped throughput sample for the 60-second chart.
 */
data class TrafficDataPoint(
    val timestampEpochMs: Long,
    val downloadBps: Long,
    val uploadBps: Long
)

/**
 * All user-configurable settings persisted via Jetpack DataStore Preferences.
 */
data class NetMergePreferences(
    val themeMode: ThemeMode = ThemeMode.DARK,
    val loadBalancingMode: LoadBalancingMode = LoadBalancingMode.SMART,
    val schedulingMode: SchedulingMode = SchedulingMode.BALANCED,
    val priorityNetwork: NetworkType = NetworkType.WIFI,
    val wifiEnabled: Boolean = true,
    val mobileEnabled: Boolean = true,
    val ethernetEnabled: Boolean = true,
    val wifiWeight: Int = DEFAULT_WIFI_WEIGHT,
    val mobileWeight: Int = DEFAULT_MOBILE_WEIGHT,
    val ethernetWeight: Int = DEFAULT_ETHERNET_WEIGHT,
    val wifiPriority: Int = DEFAULT_WIFI_PRIORITY,
    val mobilePriority: Int = DEFAULT_MOBILE_PRIORITY,
    val ethernetPriority: Int = DEFAULT_ETHERNET_PRIORITY,
    val monitoringInterval: MonitoringInterval = MonitoringInterval.SEC_1,
    val batterySaverEnabled: Boolean = false,
    val dataWarningThreshold: DataWarningThreshold = DataWarningThreshold.OFF,
    val appRoutingConfig: AppRoutingConfig = AppRoutingConfig(),
    val trafficRulesConfig: TrafficRulesConfig = TrafficRulesConfig(),
    val usageAlertConfig: UsageAlertConfig = UsageAlertConfig(),
    // Phase 9 UI polish, onboarding, VPN, performance & diagnostic preferences
    val dynamicColorEnabled: Boolean = false,
    val onboardingCompleted: Boolean = false,
    val compactDashboard: Boolean = false,
    val autoReconnectEnabled: Boolean = false,
    val notificationsEnabled: Boolean = true,
    val showTrafficInNotification: Boolean = true,
    val customDnsPrimary: String = "",
    val failoverSensitivity: FailoverSensitivity = FailoverSensitivity.BALANCED,
    val statsRetentionDays: RetentionDays = RetentionDays.DAYS_30,
    val logLevel: LogLevel = LogLevel.STANDARD
) {
    fun isNetworkEnabled(type: NetworkType): Boolean = when (type) {
        NetworkType.WIFI -> wifiEnabled
        NetworkType.MOBILE -> mobileEnabled
        NetworkType.ETHERNET -> ethernetEnabled
    }

    fun enabledNetworkTypes(): Set<NetworkType> =
        NetworkType.entries.filter { isNetworkEnabled(it) }.toSet()

    fun weightFor(type: NetworkType): Int = when (type) {
        NetworkType.WIFI -> wifiWeight.coerceIn(MIN_WEIGHT, MAX_WEIGHT)
        NetworkType.MOBILE -> mobileWeight.coerceIn(MIN_WEIGHT, MAX_WEIGHT)
        NetworkType.ETHERNET -> ethernetWeight.coerceIn(MIN_WEIGHT, MAX_WEIGHT)
    }

    fun priorityFor(type: NetworkType): Int = when (type) {
        NetworkType.WIFI -> wifiPriority.coerceIn(0, 10)
        NetworkType.MOBILE -> mobilePriority.coerceIn(0, 10)
        NetworkType.ETHERNET -> ethernetPriority.coerceIn(0, 10)
    }

    companion object {
        const val MIN_WEIGHT = 1
        const val MAX_WEIGHT = 100
        const val DEFAULT_WIFI_WEIGHT = 50
        const val DEFAULT_MOBILE_WEIGHT = 30
        const val DEFAULT_ETHERNET_WEIGHT = 20
        const val DEFAULT_ETHERNET_PRIORITY = 0
        const val DEFAULT_WIFI_PRIORITY = 1
        const val DEFAULT_MOBILE_PRIORITY = 2
    }
}

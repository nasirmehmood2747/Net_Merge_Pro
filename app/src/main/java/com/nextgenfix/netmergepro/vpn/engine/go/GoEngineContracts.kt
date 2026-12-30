package com.nextgenfix.netmergepro.vpn.engine.go

import android.os.ParcelFileDescriptor
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Frozen error codes matching `go/netmergeengine/API_CONTRACT.md` v1.0.0.
 */
object GoEngineErrorCodes {
    const val OK = 0L
    const val PROTECT_FAILED = 1L
    const val BIND_FAILED = 2L
    const val NO_NETWORK = 3L
    const val INVALID_FD = 4L
    const val INVALID_MTU = 5L
    const val ALREADY_RUNNING = 6L
    const val NOT_IMPLEMENTED = 7L
    const val PANIC = 8L
    const val INTERNAL = 9L
}

/**
 * Typed exception raised when the Go native engine fails to load, initialize, or start.
 */
class GoEngineException(
    val code: Long,
    message: String,
    cause: Throwable? = null
) : RuntimeException(message, cause)

/**
 * Immutable Kotlin representation of `netmergeengine.EngineConfig` (API v1.0.0).
 */
data class GoEngineConfigSpec(
    val tunFd: Long,
    val mtu: Long,
    val enableIpv4: Boolean = true,
    val enableIpv6: Boolean = false,
    val networkSelectionMode: String = "BALANCED",
    val logLevel: String = GoEngineConfigMapper.GO_LOG_LEVEL_STANDARD
)

/**
 * Immutable Kotlin representation of `netmergeengine.FlowDecision` (API v1.0.0).
 */
data class GoFlowDecisionSpec(
    val allow: Boolean = false,
    val sessionId: String = "",
    val networkId: String = "",
    val effectiveDstIp: String = "",
    val uploadBps: Long = 0L,
    val downloadBps: Long = 0L,
    val reason: String = ""
) {
    companion object {
        fun deny(reason: String): GoFlowDecisionSpec = GoFlowDecisionSpec(
            allow = false,
            reason = reason
        )
    }
}

/**
 * Parsed JSON payload from `Netmergeengine.getEngineInfo()`.
 */
data class GoEngineInfo(
    val version: String = "",
    val phase: String = "",
    val stackBackend: String = "",
    val forwardingImplemented: Boolean = false,
    val supportsIpv6: Boolean = false,
    val defaultMtu: Long = 1500L,
    val requires16KbAlignment: Boolean = true,
    val applicationIdTarget: String = ""
)

/**
 * Parsed JSON payload from `Netmergeengine.getMetrics()`.
 */
data class GoMetricsSnapshot(
    val isRunning: Boolean = false,
    val forwardingImplemented: Boolean = false,
    val tunPacketsReceived: Long = 0L,
    val ipv4PacketsReceived: Long = 0L,
    val ipv6PacketsReceived: Long = 0L,
    val tcpPacketsReceived: Long = 0L,
    val udpPacketsReceived: Long = 0L,
    val upstreamConnectionsEstablished: Long = 0L,
    val upstreamResponsesReceived: Long = 0L,
    val packetsWrittenToTun: Long = 0L,
    val packetsDropped: Long = 0L,
    val activeTcpConnections: Long = 0L,
    val activeUdpSessions: Long = 0L,
    val dnsQueriesSent: Long = 0L,
    val dnsResponsesReceived: Long = 0L,
    val dnsTimeouts: Long = 0L,
    val dnsReceiveErrors: Long = 0L,
    val bytesReceived: Long = 0L,
    val bytesTransmitted: Long = 0L,
    val protectFailures: Long = 0L,
    val bindFailures: Long = 0L,
    val engineErrors: Long = 0L,
    val lastError: String = ""
)

/**
 * Kotlin-side delegate mirroring the frozen `netmergeengine.HostCallback` contract (API v1.0.0).
 */
interface GoHostCallbackDelegate {
    fun allocateFlow(
        isTcp: Boolean,
        isDns: Boolean,
        srcIp: String,
        srcPort: Long,
        dstIp: String,
        dstPort: Long
    ): GoFlowDecisionSpec

    fun reallocateExcluding(
        isTcp: Boolean,
        isDns: Boolean,
        dstIp: String,
        dstPort: Long,
        excludedNetIdsCsv: String
    ): GoFlowDecisionSpec

    fun protectAndBind(fd: Long, networkId: String, isTcp: Boolean): Long
    fun onFlowEstablished(sessionId: String, networkId: String)
    fun onFlowClosed(
        sessionId: String,
        networkId: String,
        result: String,
        reason: String,
        bytesSent: Long,
        bytesRecv: Long
    )
    fun onFlowFailed(networkId: String, stage: String, reason: String)
    fun onDnsEvent(networkId: String, eventType: String)
    fun onLog(level: String, message: String)
}

/**
 * Honest stage-by-stage result for native-loading diagnostics.
 * Distinguishes Java binding class resolution from native `libgojni.so` loading and Go engine init.
 */
data class GoDiagnosticProbeResult(
    val javaBindingsResolved: Boolean = false,
    val nativeLibraryLoaded: Boolean = false,
    val engineInitialized: Boolean = false,
    val engineInfoJson: String = "",
    val errorMessage: String? = null
)

/**
 * Seam over the frozen gomobile `netmergeengine.Netmergeengine` static API (v1.0.0).
 * Keeps unit/Robolectric tests completely deterministic when `libgojni.so` is absent.
 */
interface GoEngineNativeApi {
    /**
     * Attempts to load/verify the gomobile classes and native library without starting forwarding.
     */
    fun loadNativeLibrary(): Result<Unit>

    /**
     * Runs staged diagnostic probing (Java bindings resolved -> native lib loaded -> engine info init).
     */
    fun probeDiagnosticStages(): GoDiagnosticProbeResult {
        val load = loadNativeLibrary()
        return if (load.isSuccess) {
            val infoJson = try {
                getEngineInfo()
            } catch (_: Throwable) {
                ""
            }
            val parsed = GoEngineConfigMapper.parseEngineInfo(infoJson)
            GoDiagnosticProbeResult(
                javaBindingsResolved = true,
                nativeLibraryLoaded = true,
                engineInitialized = parsed != null && parsed.version.isNotBlank(),
                engineInfoJson = infoJson
            )
        } else {
            val ex = load.exceptionOrNull()
            GoDiagnosticProbeResult(
                javaBindingsResolved = ex !is GoEngineException || ex.cause !is ClassNotFoundException,
                nativeLibraryLoaded = false,
                engineInitialized = false,
                errorMessage = ex?.message ?: "Go native library unavailable."
            )
        }
    }

    @Throws(Exception::class)
    fun start(config: GoEngineConfigSpec, callback: GoHostCallbackDelegate)

    fun stop()
    fun isRunning(): Boolean

    @Throws(Exception::class)
    fun setNetworks(networksJson: String)

    @Throws(Exception::class)
    fun setNetworkPolicy(policyJson: String)

    fun getConfiguredNetworks(): String
    fun getNetworkPolicy(): String
    fun defaultNetworkPolicyJson(): String
    fun closeNetworkSessions(networkId: String): Long
    fun closeSessionById(sessionId: String): Boolean
    fun getMetrics(): String
    fun getActiveConnections(): String
    fun getEngineInfo(): String
}

/**
 * Owns a duplicated TUN file descriptor so Kotlin always retains exclusive ownership of the
 * original [ParcelFileDescriptor] returned by `VpnService.Builder.establish()`.
 */
interface TunFdOwner : Closeable {
    val fd: Int
    val isClosed: Boolean

    override fun close()
}

/**
 * Production [TunFdOwner] wrapping `ParcelFileDescriptor.dup(...)` with idempotent close.
 * Closing this wrapper NEVER closes the original [ParcelFileDescriptor].
 */
class ParcelFileDescriptorTunFdOwner private constructor(
    private val duplicatePfd: ParcelFileDescriptor
) : TunFdOwner {
    private val closed = AtomicBoolean(false)

    override val fd: Int
        get() = duplicatePfd.fd

    override val isClosed: Boolean
        get() = closed.get()

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            try {
                duplicatePfd.close()
            } catch (_: IOException) {
                // Descriptor already closed by kernel or peer.
            }
        }
    }

    companion object {
        @Throws(IOException::class)
        fun duplicateFrom(original: ParcelFileDescriptor): TunFdOwner {
            val dup = ParcelFileDescriptor.dup(original.fileDescriptor)
            return ParcelFileDescriptorTunFdOwner(dup)
        }
    }
}

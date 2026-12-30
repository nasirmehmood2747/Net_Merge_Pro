package com.nextgenfix.netmergepro.vpn.engine.go

import android.os.ParcelFileDescriptor
import com.nextgenfix.netmergepro.model.ActiveConnectionInfo
import com.nextgenfix.netmergepro.model.DetectedNetwork
import com.nextgenfix.netmergepro.model.GoEngineStatus
import com.nextgenfix.netmergepro.model.NetMergePreferences
import com.nextgenfix.netmergepro.model.UpstreamNetworkSummary
import com.nextgenfix.netmergepro.model.VpnEngineMetrics
import com.nextgenfix.netmergepro.vpn.engine.SocketProtector
import com.nextgenfix.netmergepro.vpn.engine.UpstreamNetworkProvider
import com.nextgenfix.netmergepro.vpn.engine.VpnForwardingEngineContract
import com.nextgenfix.netmergepro.vpn.engine.VpnLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Phase B1 adapter implementing [VpnForwardingEngineContract] on top of the frozen Go API v1.0.0.
 *
 * Strict safety guarantees:
 * - **FD Ownership:** Kotlin owns the original [ParcelFileDescriptor]. This adapter duplicates it
 *   via [tunFdDuplicator] and guarantees a single idempotent close of the duplicate only.
 * - **Honest Status:** Separately tracks `nativeLibraryLoaded`, `goEngineInitialized`,
 *   `packetStackInitialized`, and `packetForwardingActive`. In Phase B1, packet forwarding is NOT
 *   implemented, so [start] always returns `Result.failure` after probing the Go engine cleanly
 *   so [com.nextgenfix.netmergepro.service.NetworkVpnService] falls back to the Kotlin engine.
 * - **Callback & Stop Safety:** Every `HostCallback` call is gated by `callbacksActive` and
 *   tracked by `inFlightCallbacks`; [stop] cancels in-flight [start] via `generation`, awaits
 *   worker/callback exit, detaches host references, and closes the duplicated FD exactly once.
 */
class GoEngineAdapter(
    private val originalTunPfd: ParcelFileDescriptor,
    private val socketProtector: SocketProtector?,
    private val upstreamProvider: UpstreamNetworkProvider?,
    private val nativeApi: GoEngineNativeApi = ReflectiveGoEngineNativeBridge(),
    private val networksSnapshotProvider: () -> List<DetectedNetwork> = { emptyList() },
    private val preferencesProvider: () -> NetMergePreferences = { NetMergePreferences() },
    private val mtu: Int = 1500,
    private val tunFdDuplicator: (ParcelFileDescriptor) -> TunFdOwner = { pfd ->
        ParcelFileDescriptorTunFdOwner.duplicateFrom(pfd)
    },
    private val onStatusChanged: (GoEngineStatus) -> Unit = {},
    private val workerAwaitTimeoutMs: Long = DEFAULT_WORKER_AWAIT_TIMEOUT_MS,
    private val nativeLibraryPresentCheck: () -> Boolean = { true }
) : VpnForwardingEngineContract {

    private val lifecycleLock = Any()
    private var generation: Long = 0L
    private var starting: Boolean = false
    private var running: Boolean = false
    private var tearingDown: Boolean = false
    private var activeDupFd: TunFdOwner? = null
    private var startWorkerLatch: CountDownLatch? = null
    private var callbackDrainLatch: CountDownLatch? = null

    @Volatile
    private var callbacksActive: Boolean = false
    @Volatile
    private var hostDetached: Boolean = false
    @Volatile
    private var currentProtector: SocketProtector? = socketProtector
    @Volatile
    private var currentUpstreamProvider: UpstreamNetworkProvider? = upstreamProvider
    @Volatile
    internal var lastNativeLibraryPresent: Boolean = false
        private set
    @Volatile
    internal var lastJavaBindingsResolved: Boolean = false
        private set
    @Volatile
    internal var lastEngineStopped: Boolean = false
        private set
    private val inFlightCallbacks = AtomicInteger(0)

    private val _metrics = MutableStateFlow(VpnEngineMetrics(isRunning = false))
    override val metrics: StateFlow<VpnEngineMetrics> = _metrics.asStateFlow()

    private val _status = MutableStateFlow(
        GoEngineStatus(
            featureFlagEnabled = true,
            activeBackendLabel = "Kotlin (Go B1 pending)"
        )
    )
    val status: StateFlow<GoEngineStatus> = _status.asStateFlow()

    /**
     * Exposed strictly for unit verification of callback registration/drain guarantees.
     */
    internal val hostCallbackBridge: GoHostCallbackDelegate = object : GoHostCallbackDelegate {
        override fun allocateFlow(
            isTcp: Boolean,
            isDns: Boolean,
            srcIp: String,
            srcPort: Long,
            dstIp: String,
            dstPort: Long
        ): GoFlowDecisionSpec = withCallbackGuard(
            defaultValue = GoFlowDecisionSpec.deny("Callbacks inactive")
        ) {
            // Phase B1 does not forward packets through Go yet; fail closed.
            GoFlowDecisionSpec.deny("Phase B1 forwarding disabled")
        }

        override fun reallocateExcluding(
            isTcp: Boolean,
            isDns: Boolean,
            dstIp: String,
            dstPort: Long,
            excludedNetIdsCsv: String
        ): GoFlowDecisionSpec = withCallbackGuard(
            defaultValue = GoFlowDecisionSpec.deny("Callbacks inactive")
        ) {
            GoFlowDecisionSpec.deny("Phase B1 forwarding disabled")
        }

        override fun protectAndBind(fd: Long, networkId: String, isTcp: Boolean): Long =
            withCallbackGuard(defaultValue = GoEngineErrorCodes.NO_NETWORK) {
                val protector = currentProtector
                val provider = currentUpstreamProvider
                if (protector == null || provider == null) {
                    return@withCallbackGuard GoEngineErrorCodes.NO_NETWORK
                }
                // Phase B1 stub: never mutates sockets until Phase B2 packet forwarding begins.
                GoEngineErrorCodes.NOT_IMPLEMENTED
            }

        override fun onFlowEstablished(sessionId: String, networkId: String) {
            withCallbackGuard(defaultValue = Unit) {
                VpnLog.d("Go callback onFlowEstablished | net=$networkId")
            }
        }

        override fun onFlowClosed(
            sessionId: String,
            networkId: String,
            result: String,
            reason: String,
            bytesSent: Long,
            bytesRecv: Long
        ) {
            withCallbackGuard(defaultValue = Unit) {
                VpnLog.d("Go callback onFlowClosed | net=$networkId result=${scrubLogText(result)} tx=$bytesSent rx=$bytesRecv")
            }
        }

        override fun onFlowFailed(networkId: String, stage: String, reason: String) {
            withCallbackGuard(defaultValue = Unit) {
                VpnLog.w("Go callback onFlowFailed | net=$networkId stage=${scrubLogText(stage)} reason=${scrubLogText(reason)}")
            }
        }

        override fun onDnsEvent(networkId: String, eventType: String) {
            withCallbackGuard(defaultValue = Unit) {
                VpnLog.d("Go callback onDnsEvent | net=$networkId event=${scrubLogText(eventType)}")
            }
        }

        override fun onLog(level: String, message: String) {
            withCallbackGuard(defaultValue = Unit) {
                val clean = scrubLogText(message)
                when (level.uppercase()) {
                    "E" -> VpnLog.e("GoEngine: $clean")
                    "W" -> VpnLog.w("GoEngine: $clean")
                    "I" -> VpnLog.i("GoEngine: $clean")
                    else -> VpnLog.d("GoEngine: $clean")
                }
            }
        }
    }

    override fun start(): Result<Unit> {
        val myGen: Long
        val myLatch: CountDownLatch
        synchronized(lifecycleLock) {
            if (starting || running) {
                return Result.failure(
                    GoEngineException(
                        code = GoEngineErrorCodes.ALREADY_RUNNING,
                        message = "Go engine adapter is already starting or running."
                    )
                )
            }
            if (hostDetached) {
                return Result.failure(
                    GoEngineException(
                        code = GoEngineErrorCodes.INTERNAL,
                        message = "Go engine adapter host has already been detached."
                    )
                )
            }
            generation += 1L
            myGen = generation
            starting = true
            tearingDown = false
            callbacksActive = true
            myLatch = CountDownLatch(1)
            startWorkerLatch = myLatch
        }

        var localDupFd: TunFdOwner? = null
        var handedOffDupFd = false
        var nativeLoaded = false
        var engineInitialized = false
        var engineVersion: String? = null

        try {
            // Stage 0: Check whether libgojni.so is packaged or extracted for this device ABI.
            val present = try {
                nativeLibraryPresentCheck()
            } catch (_: Throwable) {
                false
            }
            lastNativeLibraryPresent = present
            lastEngineStopped = false
            VpnLog.i("GO_NATIVE_LIBRARY_PRESENT=$present")

            // Stages 1-2: Resolve Java bindings without <clinit>, load libgojni.so, verify getEngineInfo().
            val probe = nativeApi.probeDiagnosticStages()
            lastJavaBindingsResolved = probe.javaBindingsResolved
            VpnLog.i("GO_JAVA_BINDINGS_RESOLVED=${probe.javaBindingsResolved}")
            VpnLog.i("GO_NATIVE_LIBRARY_LOADED=${probe.nativeLibraryLoaded}")

            if (!probe.nativeLibraryLoaded) {
                val errMsg = probe.errorMessage ?: "Go native library unavailable."
                VpnLog.i("GO_ENGINE_INITIALIZED=false")
                VpnLog.i("GO_PACKET_STACK_INITIALIZED=false")
                VpnLog.i("GO_PACKET_FORWARDING_ACTIVE=false")
                publishStatus(
                    GoEngineStatus(
                        featureFlagEnabled = true,
                        nativeLibraryLoaded = false,
                        goEngineInitialized = false,
                        packetStackInitialized = false,
                        packetForwardingActive = false,
                        fallbackToKotlin = true,
                        activeBackendLabel = "Kotlin",
                        lastError = errMsg
                    )
                )
                VpnLog.w("Go engine stage=native_load failed: $errMsg")
                return Result.failure(
                    GoEngineException(
                        code = GoEngineErrorCodes.INTERNAL,
                        message = errMsg
                    )
                )
            }
            nativeLoaded = true
            if (isCancelled(myGen)) {
                return cancelledResult()
            }

            // Stage 3: Read EngineInfo metadata and push JSON policy + non-VPN networks.
            val infoJson = probe.engineInfoJson.ifBlank {
                try {
                    nativeApi.getEngineInfo()
                } catch (_: Throwable) {
                    ""
                }
            }
            val info = GoEngineConfigMapper.parseEngineInfo(infoJson)
            engineVersion = info?.version?.takeIf { it.isNotBlank() }
            engineInitialized = probe.engineInitialized || (info != null && info.version.isNotBlank())
            VpnLog.i("GO_ENGINE_INITIALIZED=$engineInitialized${engineVersion?.let { " version=$it" } ?: ""}")
            val prefs = preferencesProvider()
            val policyJson = GoEngineConfigMapper.toNetworkPolicyJson(prefs)
            val networksJson = GoEngineConfigMapper.toNetworkDescriptorsJson(
                networks = networksSnapshotProvider(),
                preferences = prefs
            )
            nativeApi.setNetworkPolicy(policyJson)
            nativeApi.setNetworks(networksJson)
            if (isCancelled(myGen)) {
                return cancelledResult()
            }

            // Stage 3: Duplicate TUN FD so Kotlin retains exclusive ownership of originalTunPfd.
            localDupFd = try {
                tunFdDuplicator(originalTunPfd)
            } catch (t: Throwable) {
                throw GoEngineException(
                    code = GoEngineErrorCodes.INVALID_FD,
                    message = "Failed to duplicate TUN file descriptor: ${t.message ?: t.javaClass.simpleName}",
                    cause = t
                )
            }
            synchronized(lifecycleLock) {
                if (generation != myGen || tearingDown) {
                    return cancelledResult()
                }
                activeDupFd = localDupFd
                handedOffDupFd = true
            }

            val config = GoEngineConfigSpec(
                tunFd = localDupFd.fd.toLong(),
                mtu = mtu.toLong(),
                enableIpv4 = true,
                enableIpv6 = false,
                networkSelectionMode = prefs.schedulingMode.name,
                logLevel = GoEngineConfigMapper.toGoLogLevel(prefs.logLevel)
            )

            // Stage 4: Probe Go engine start(). Phase A1.4 / B1 foundation returns ErrCodeNotImplemented.
            try {
                nativeApi.start(config, hostCallbackBridge)
            } catch (t: Throwable) {
                val msg = t.message ?: "Go engine start returned not implemented."
                val isPhaseAFwdStub = info?.forwardingImplemented == false ||
                    msg.contains("not implemented", ignoreCase = true)
                engineInitialized = engineInitialized || isPhaseAFwdStub
                val finalStatus = GoEngineStatus(
                    featureFlagEnabled = true,
                    nativeLibraryLoaded = true,
                    goEngineInitialized = engineInitialized,
                    packetStackInitialized = false,
                    packetForwardingActive = false,
                    fallbackToKotlin = true,
                    activeBackendLabel = "Kotlin",
                    engineVersion = engineVersion,
                    lastError = msg
                )
                publishStatus(finalStatus)
                VpnLog.i("GO_PACKET_STACK_INITIALIZED=false")
                VpnLog.i("GO_PACKET_FORWARDING_ACTIVE=false")
                VpnLog.i(
                    "Go engine stage=probe nativeLoaded=true goInitialized=$engineInitialized " +
                        "stackInitialized=false forwardingActive=false fallback=Kotlin reason=${scrubLogText(msg)}"
                )
                return Result.failure(
                    t as? GoEngineException ?: GoEngineException(
                        code = if (isPhaseAFwdStub) GoEngineErrorCodes.NOT_IMPLEMENTED else GoEngineErrorCodes.INTERNAL,
                        message = msg,
                        cause = t
                    )
                )
            }

            // Even if a future/fake nativeApi.start() returns normally during Phase B1, verify honestly
            // whether forwarding is actually implemented; refuse to claim Go forwarding is active.
            if (isCancelled(myGen)) {
                safeNativeStop()
                return cancelledResult()
            }

            engineInitialized = true
            val forwardingImplemented = info?.forwardingImplemented == true
            if (!forwardingImplemented) {
                safeNativeStop()
                val msg = "Go native engine initialized, but packet forwarding is not implemented in Phase B1."
                publishStatus(
                    GoEngineStatus(
                        featureFlagEnabled = true,
                        nativeLibraryLoaded = true,
                        goEngineInitialized = true,
                        packetStackInitialized = false,
                        packetForwardingActive = false,
                        fallbackToKotlin = true,
                        activeBackendLabel = "Kotlin",
                        engineVersion = engineVersion,
                        lastError = msg
                    )
                )
                VpnLog.i("GO_PACKET_STACK_INITIALIZED=false")
                VpnLog.i("GO_PACKET_FORWARDING_ACTIVE=false")
                VpnLog.i(
                    "Go engine stage=probe nativeLoaded=true goInitialized=true " +
                        "stackInitialized=false forwardingActive=false fallback=Kotlin"
                )
                return Result.failure(
                    GoEngineException(
                        code = GoEngineErrorCodes.NOT_IMPLEMENTED,
                        message = msg
                    )
                )
            }

            // Should never be reached in Phase B1 with real A1.4 binaries, but guard defensively.
            safeNativeStop()
            val msg = "Phase B1 blocks Go packet forwarding; falling back to Kotlin engine."
            publishStatus(
                GoEngineStatus(
                    featureFlagEnabled = true,
                    nativeLibraryLoaded = true,
                    goEngineInitialized = true,
                    packetStackInitialized = false,
                    packetForwardingActive = false,
                    fallbackToKotlin = true,
                    activeBackendLabel = "Kotlin",
                    engineVersion = engineVersion,
                    lastError = msg
                )
            )
            return Result.failure(
                GoEngineException(
                    code = GoEngineErrorCodes.NOT_IMPLEMENTED,
                    message = msg
                )
            )
        } catch (t: Throwable) {
            val msg = t.message ?: "Go engine initialization failed."
            publishStatus(
                GoEngineStatus(
                    featureFlagEnabled = true,
                    nativeLibraryLoaded = nativeLoaded,
                    goEngineInitialized = engineInitialized,
                    packetStackInitialized = false,
                    packetForwardingActive = false,
                    fallbackToKotlin = true,
                    activeBackendLabel = "Kotlin",
                    engineVersion = engineVersion,
                    lastError = msg
                )
            )
            VpnLog.w("Go engine start failed: ${scrubLogText(msg)}")
            return Result.failure(
                t as? GoEngineException ?: GoEngineException(
                    code = GoEngineErrorCodes.INTERNAL,
                    message = msg,
                    cause = t
                )
            )
        } finally {
            val dupToClose: TunFdOwner?
            synchronized(lifecycleLock) {
                if (generation == myGen) {
                    starting = false
                    running = false
                    callbacksActive = false
                    dupToClose = activeDupFd
                    activeDupFd = null
                    if (startWorkerLatch === myLatch) {
                        startWorkerLatch = null
                    }
                } else {
                    dupToClose = null
                }
            }
            if (dupToClose != null) {
                dupToClose.close()
            } else if (!handedOffDupFd) {
                localDupFd?.close()
            }
            myLatch.countDown()
        }
    }

    override fun stop() {
        val dupToClose: TunFdOwner?
        val workerLatch: CountDownLatch?
        val drainLatch: CountDownLatch?
        synchronized(lifecycleLock) {
            generation += 1L
            tearingDown = true
            callbacksActive = false
            starting = false
            running = false
            dupToClose = activeDupFd
            activeDupFd = null
            workerLatch = startWorkerLatch
            drainLatch = if (inFlightCallbacks.get() > 0) {
                CountDownLatch(1).also { callbackDrainLatch = it }
            } else {
                null
            }
        }

        safeNativeStop()
        dupToClose?.close()

        // Wait briefly for any in-flight start() worker or callback to exit cleanly.
        try {
            workerLatch?.await(workerAwaitTimeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        try {
            drainLatch?.await(workerAwaitTimeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }

        _metrics.value = _metrics.value.copy(isRunning = false)
        lastEngineStopped = true
    }

    /**
     * Severs host references after teardown so no delayed callback can ever touch a destroyed
     * service or activity.
     */
    fun detachHost() {
        synchronized(lifecycleLock) {
            hostDetached = true
            callbacksActive = false
        }
        currentProtector = null
        currentUpstreamProvider = null
    }

    override fun onUpstreamNetworkLost(networkId: String) {
        if (!callbacksActive) return
        try {
            nativeApi.closeNetworkSessions(networkId)
        } catch (_: Throwable) {
            // Safe guard during teardown or unavailable library.
        }
    }

    override fun onUpstreamChanged(summary: UpstreamNetworkSummary?) {
        if (!callbacksActive) return
        try {
            val prefs = preferencesProvider()
            val json = GoEngineConfigMapper.toNetworkDescriptorsJson(
                networks = networksSnapshotProvider(),
                preferences = prefs
            )
            nativeApi.setNetworks(json)
        } catch (_: Throwable) {
            // Safe guard during teardown or unavailable library.
        }
    }

    override fun activeConnections(): List<ActiveConnectionInfo> = emptyList()

    override fun closeSessionById(sessionId: String): Boolean {
        if (!callbacksActive) return false
        return try {
            nativeApi.closeSessionById(sessionId)
        } catch (_: Throwable) {
            false
        }
    }

    private fun isCancelled(expectedGen: Long): Boolean = synchronized(lifecycleLock) {
        generation != expectedGen || tearingDown
    }

    private fun cancelledResult(): Result<Unit> = Result.failure(
        GoEngineException(
            code = GoEngineErrorCodes.INTERNAL,
            message = "Go engine startup was cancelled by stop()."
        )
    )

    private fun safeNativeStop() {
        try {
            nativeApi.stop()
        } catch (_: Throwable) {
            // Stop must remain idempotent and never crash teardown.
        }
    }

    private fun publishStatus(next: GoEngineStatus) {
        _status.value = next
        if (!hostDetached) {
            onStatusChanged(next)
        }
    }

    private inline fun <T> withCallbackGuard(defaultValue: T, block: () -> T): T {
        if (!callbacksActive || hostDetached) return defaultValue
        inFlightCallbacks.incrementAndGet()
        return try {
            if (!callbacksActive || hostDetached) defaultValue else block()
        } catch (t: Throwable) {
            VpnLog.w("Go callback error suppressed: ${scrubLogText(t.message ?: t.javaClass.simpleName)}")
            defaultValue
        } finally {
            if (inFlightCallbacks.decrementAndGet() == 0) {
                synchronized(lifecycleLock) {
                    callbackDrainLatch?.countDown()
                    callbackDrainLatch = null
                }
            }
        }
    }

    private fun scrubLogText(raw: String): String =
        raw.replace('\n', ' ').replace('\r', ' ').take(MAX_LOG_LEN)

    companion object {
        const val DEFAULT_WORKER_AWAIT_TIMEOUT_MS = 2_000L
        private const val MAX_LOG_LEN = 200
    }
}

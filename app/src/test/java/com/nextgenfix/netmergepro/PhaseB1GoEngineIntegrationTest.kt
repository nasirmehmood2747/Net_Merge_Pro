package com.nextgenfix.netmergepro

import android.content.Intent
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import com.nextgenfix.netmergepro.model.ConnectionState
import com.nextgenfix.netmergepro.model.DetectedNetwork
import com.nextgenfix.netmergepro.model.GoEngineStatus
import com.nextgenfix.netmergepro.model.LogLevel
import com.nextgenfix.netmergepro.model.NetMergePreferences
import com.nextgenfix.netmergepro.model.NetworkType
import com.nextgenfix.netmergepro.model.SchedulingMode
import com.nextgenfix.netmergepro.model.UpstreamNetworkSummary
import com.nextgenfix.netmergepro.model.VpnEngineMetrics
import com.nextgenfix.netmergepro.model.VpnStatus
import com.nextgenfix.netmergepro.service.NetworkVpnService
import com.nextgenfix.netmergepro.vpn.engine.SocketProtector
import com.nextgenfix.netmergepro.vpn.engine.UpstreamBinding
import com.nextgenfix.netmergepro.vpn.engine.UpstreamNetworkProvider
import com.nextgenfix.netmergepro.vpn.engine.VpnForwardingEngineContract
import com.nextgenfix.netmergepro.vpn.engine.go.GoEngineAdapter
import com.nextgenfix.netmergepro.vpn.engine.go.GoEngineConfigMapper
import com.nextgenfix.netmergepro.vpn.engine.go.GoEngineConfigSpec
import com.nextgenfix.netmergepro.vpn.engine.go.GoEngineErrorCodes
import com.nextgenfix.netmergepro.vpn.engine.go.GoEngineException
import com.nextgenfix.netmergepro.vpn.engine.go.GoEngineNativeApi
import com.nextgenfix.netmergepro.vpn.engine.go.GoHostCallbackDelegate
import com.nextgenfix.netmergepro.vpn.engine.go.ParcelFileDescriptorTunFdOwner
import com.nextgenfix.netmergepro.vpn.engine.go.ReflectiveGoEngineNativeBridge
import com.nextgenfix.netmergepro.vpn.engine.go.TunFdOwner
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.DatagramSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PhaseB1GoEngineIntegrationTest {

    private fun app(): NetMergeProApplication =
        ApplicationProvider.getApplicationContext()

    private fun fakePipePfd(): Array<ParcelFileDescriptor> = ParcelFileDescriptor.createPipe()

    private fun fakeUpstreamProvider(): UpstreamNetworkProvider = object : UpstreamNetworkProvider {
        override fun currentUpstream(): UpstreamBinding = UpstreamBinding(
            summary = UpstreamNetworkSummary(
                networkId = "wifi-1",
                networkType = NetworkType.WIFI,
                interfaceName = "wlan0",
                ipv4DnsServers = listOf("8.8.8.8"),
                isValidated = true,
                isDefaultNetwork = true
            ),
            tcpBinder = {},
            udpBinder = {}
        )
    }

    private fun fakeProtector(): SocketProtector = object : SocketProtector {
        override fun protect(socket: Socket): Boolean = true
        override fun protect(socket: DatagramSocket): Boolean = true
    }

    private class FakeNativeApi(
        private val loadResult: Result<Unit> = Result.success(Unit),
        private val engineInfoJson: String = """{"version":"phase-a1.4-foundation-1.0.0","phase":"A1.4","stackBackend":"gvisor-compile-only","forwardingImplemented":false,"supportsIpv6":false,"defaultMtu":1500,"requires16KbAlignment":true,"applicationIdTarget":"com.nextgenfix.netmergepro"}""",
        private val onStart: (GoEngineConfigSpec, GoHostCallbackDelegate) -> Unit = { _, _ ->
            throw IllegalStateException("Packet forwarding not implemented (Phase A stub)")
        }
    ) : GoEngineNativeApi {
        val stopCalls = AtomicInteger(0)
        val startCalls = AtomicInteger(0)
        val lastNetworksJson = AtomicReference<String>("")
        val lastPolicyJson = AtomicReference<String>("")
        val lastConfig = AtomicReference<GoEngineConfigSpec?>(null)
        val lastCallback = AtomicReference<GoHostCallbackDelegate?>(null)

        override fun loadNativeLibrary(): Result<Unit> = loadResult

        override fun start(config: GoEngineConfigSpec, callback: GoHostCallbackDelegate) {
            startCalls.incrementAndGet()
            lastConfig.set(config)
            lastCallback.set(callback)
            onStart(config, callback)
        }

        override fun stop() {
            stopCalls.incrementAndGet()
        }

        override fun isRunning(): Boolean = false

        override fun setNetworks(networksJson: String) {
            lastNetworksJson.set(networksJson)
        }

        override fun setNetworkPolicy(policyJson: String) {
            lastPolicyJson.set(policyJson)
        }

        override fun getConfiguredNetworks(): String = lastNetworksJson.get()
        override fun getNetworkPolicy(): String = lastPolicyJson.get()
        override fun defaultNetworkPolicyJson(): String = "{}"
        override fun closeNetworkSessions(networkId: String): Long = 0L
        override fun closeSessionById(sessionId: String): Boolean = false
        override fun getMetrics(): String = """{"isRunning":false,"forwardingImplemented":false}"""
        override fun getActiveConnections(): String = "[]"
        override fun getEngineInfo(): String = engineInfoJson
    }

    private class CountingTunFdOwner(
        override val fd: Int
    ) : TunFdOwner {
        val closeCalls = AtomicInteger(0)
        override val isClosed: Boolean
            get() = closeCalls.get() > 0

        override fun close() {
            closeCalls.incrementAndGet()
        }
    }

    private class StubKotlinEngine : VpnForwardingEngineContract {
        private val _metrics = MutableStateFlow(VpnEngineMetrics(isRunning = true))
        override val metrics: StateFlow<VpnEngineMetrics> = _metrics
        val startCalls = AtomicInteger(0)
        val stopCalls = AtomicInteger(0)

        override fun start(): Result<Unit> {
            startCalls.incrementAndGet()
            return Result.success(Unit)
        }

        override fun stop() {
            stopCalls.incrementAndGet()
            _metrics.value = _metrics.value.copy(isRunning = false)
        }

        override fun onUpstreamNetworkLost(networkId: String) {}
        override fun onUpstreamChanged(summary: UpstreamNetworkSummary?) {}
    }

    @Test
    fun featureFlag_enabledOnlyInDebugDiagnosticBuild() {
        assertEquals(
            "GO_ENGINE_ENABLED must be enabled only in debug diagnostic builds (false in release)",
            BuildConfig.DEBUG,
            BuildConfig.GO_ENGINE_ENABLED
        )
        val defaultStatus = GoEngineStatus()
        assertFalse(defaultStatus.featureFlagEnabled)
        assertFalse(defaultStatus.nativeLibraryLoaded)
        assertFalse(defaultStatus.goEngineInitialized)
        assertFalse(defaultStatus.packetStackInitialized)
        assertFalse(defaultStatus.packetForwardingActive)
        assertFalse(defaultStatus.fallbackToKotlin)
        assertFalse(defaultStatus.shouldDisplayCard)
        assertEquals("Kotlin", defaultStatus.activeBackendLabel)
    }

    @Test
    fun nativeBridge_handlesMissingAarClassesGracefully() {
        val bridge = ReflectiveGoEngineNativeBridge(classLoader = ClassLoader.getSystemClassLoader())
        val result = bridge.loadNativeLibrary()
        assertTrue(result.isFailure)
        val ex = result.exceptionOrNull()
        assertTrue(ex is GoEngineException)
        assertFalse(bridge.isRunning())
    }

    @Test
    fun adapter_handlesNativeLibraryLoadFailure() {
        val pipe = fakePipePfd()
        try {
            val dupOwner = CountingTunFdOwner(fd = 42)
            val api = FakeNativeApi(
                loadResult = Result.failure(UnsatisfiedLinkError("dlopen failed: libgojni.so not found"))
            )
            val statuses = mutableListOf<GoEngineStatus>()
            val adapter = GoEngineAdapter(
                originalTunPfd = pipe[0],
                socketProtector = fakeProtector(),
                upstreamProvider = fakeUpstreamProvider(),
                nativeApi = api,
                tunFdDuplicator = { dupOwner },
                onStatusChanged = { statuses.add(it) }
            )

            val result = adapter.start()
            assertTrue(result.isFailure)
            assertEquals(0, api.startCalls.get())
            assertEquals(0, dupOwner.closeCalls.get()) // Never duplicated on load failure

            val final = adapter.status.value
            assertTrue(final.featureFlagEnabled)
            assertFalse(final.nativeLibraryLoaded)
            assertFalse(final.goEngineInitialized)
            assertFalse(final.packetStackInitialized)
            assertFalse(final.packetForwardingActive)
            assertTrue(final.fallbackToKotlin)
            assertEquals("Kotlin", final.activeBackendLabel)
            assertTrue(final.lastError.orEmpty().contains("libgojni.so"))
            assertTrue(statuses.isNotEmpty())
            assertTrue(pipe[0].fileDescriptor.valid())
        } finally {
            pipe.forEach { it.close() }
        }
    }

    @Test
    fun adapter_reportsHonestForwardingUnavailableAfterSuccessfulInit() {
        val pipe = fakePipePfd()
        try {
            val dupOwner = CountingTunFdOwner(fd = 77)
            val api = FakeNativeApi()
            val adapter = GoEngineAdapter(
                originalTunPfd = pipe[0],
                socketProtector = fakeProtector(),
                upstreamProvider = fakeUpstreamProvider(),
                nativeApi = api,
                tunFdDuplicator = { dupOwner }
            )

            val result = adapter.start()
            assertTrue(result.isFailure)
            val ex = result.exceptionOrNull() as? GoEngineException
            assertNotNull(ex)
            assertEquals(GoEngineErrorCodes.NOT_IMPLEMENTED, ex?.code)
            assertEquals(1, dupOwner.closeCalls.get())
            assertEquals(77L, api.lastConfig.get()?.tunFd)
            assertTrue(pipe[0].fileDescriptor.valid())

            val status = adapter.status.value
            assertTrue(status.nativeLibraryLoaded)
            assertTrue(status.goEngineInitialized)
            assertFalse(status.packetStackInitialized)
            assertFalse(status.packetForwardingActive)
            assertTrue(status.fallbackToKotlin)
            assertEquals("Kotlin", status.activeBackendLabel)
            assertEquals("phase-a1.4-foundation-1.0.0", status.engineVersion)
        } finally {
            pipe.forEach { it.close() }
        }
    }

    @Test
    fun adapter_repeatedInitCreatesAndClosesFreshDupFdEachTime() {
        val pipe = fakePipePfd()
        try {
            val dupOwners = mutableListOf<CountingTunFdOwner>()
            val api = FakeNativeApi()
            val adapter = GoEngineAdapter(
                originalTunPfd = pipe[0],
                socketProtector = fakeProtector(),
                upstreamProvider = fakeUpstreamProvider(),
                nativeApi = api,
                tunFdDuplicator = {
                    CountingTunFdOwner(fd = 100 + dupOwners.size).also { dupOwners.add(it) }
                }
            )

            assertTrue(adapter.start().isFailure)
            assertTrue(adapter.start().isFailure)
            assertEquals(2, dupOwners.size)
            assertEquals(1, dupOwners[0].closeCalls.get())
            assertEquals(1, dupOwners[1].closeCalls.get())
            assertTrue(pipe[0].fileDescriptor.valid())
        } finally {
            pipe.forEach { it.close() }
        }
    }

    @Test
    fun adapter_stopDuringInFlightStartCancelsAndAwaitsWorkerExit() {
        val pipe = fakePipePfd()
        val executor = Executors.newFixedThreadPool(2)
        try {
            val enteredStart = CountDownLatch(1)
            val allowExit = CountDownLatch(1)
            val workerFinished = AtomicBoolean(false)
            val dupOwner = CountingTunFdOwner(fd = 88)

            val api = FakeNativeApi(
                onStart = { _, _ ->
                    enteredStart.countDown()
                    allowExit.await(2, TimeUnit.SECONDS)
                    workerFinished.set(true)
                }
            )
            val adapter = GoEngineAdapter(
                originalTunPfd = pipe[0],
                socketProtector = fakeProtector(),
                upstreamProvider = fakeUpstreamProvider(),
                nativeApi = api,
                tunFdDuplicator = { dupOwner },
                workerAwaitTimeoutMs = 2_000L
            )

            val startFuture = executor.submit<Result<Unit>> { adapter.start() }
            assertTrue("start() did not enter nativeApi.start()", enteredStart.await(2, TimeUnit.SECONDS))

            // Duplicate start while starting must reject immediately with ALREADY_RUNNING.
            val dupStart = adapter.start()
            assertTrue(dupStart.isFailure)
            assertEquals(GoEngineErrorCodes.ALREADY_RUNNING, (dupStart.exceptionOrNull() as? GoEngineException)?.code)

            // Release worker slightly after stop() begins to verify stop() waits for clean exit.
            executor.submit {
                Thread.sleep(60)
                allowExit.countDown()
            }
            adapter.stop()
            assertTrue("stop() must await in-flight start() completion", workerFinished.get())
            assertTrue(startFuture.get(2, TimeUnit.SECONDS).isFailure)
            assertEquals(1, dupOwner.closeCalls.get())
            assertFalse(adapter.status.value.packetForwardingActive)
            assertTrue(pipe[0].fileDescriptor.valid())
        } finally {
            executor.shutdownNow()
            pipe.forEach { it.close() }
        }
    }

    @Test
    fun adapter_callbackCleanupFailsClosedAfterStopAndDetach() {
        val pipe = fakePipePfd()
        try {
            val api = FakeNativeApi()
            val adapter = GoEngineAdapter(
                originalTunPfd = pipe[0],
                socketProtector = fakeProtector(),
                upstreamProvider = fakeUpstreamProvider(),
                nativeApi = api,
                tunFdDuplicator = { CountingTunFdOwner(fd = 55) }
            )

            assertTrue(adapter.start().isFailure)
            adapter.stop()
            adapter.detachHost()

            val decision = adapter.hostCallbackBridge.allocateFlow(
                isTcp = true,
                isDns = false,
                srcIp = "10.89.0.2",
                srcPort = 51000,
                dstIp = "1.1.1.1",
                dstPort = 443
            )
            assertFalse(decision.allow)
            assertEquals(
                GoEngineErrorCodes.NO_NETWORK,
                adapter.hostCallbackBridge.protectAndBind(fd = 99L, networkId = "wifi-1", isTcp = true)
            )

            // Starting after detachHost() must fail cleanly.
            val restartResult = adapter.start()
            assertTrue(restartResult.isFailure)
        } finally {
            pipe.forEach { it.close() }
        }
    }

    @Test
    fun fdOwnership_duplicateClosesIdempotentlyAndPreservesOriginalPfd() {
        val tempFile = java.io.File.createTempFile("netmerge_tun_test_", ".tmp")
        val original = ParcelFileDescriptor.open(tempFile, ParcelFileDescriptor.MODE_READ_WRITE)
        try {
            val owner = ParcelFileDescriptorTunFdOwner.duplicateFrom(original)
            assertFalse(owner.isClosed)
            // Note: Robolectric 4.16.1's ShadowParcelFileDescriptor.dup(FileDescriptor) does not
            // populate its shadow RandomAccessFile field, so getFd() throws NPE under JVM even
            // though Android POSIX dup() returns a valid >= 0 integer FD.
            val reportedFd = try {
                owner.fd
            } catch (_: NullPointerException) {
                null
            }
            if (reportedFd != null) {
                assertTrue(reportedFd >= 0)
            }

            owner.close()
            assertTrue(owner.isClosed)
            owner.close() // Idempotent second close must not throw

            assertTrue("Original ParcelFileDescriptor must remain valid", original.fileDescriptor.valid())
        } finally {
            original.close()
            tempFile.delete()
        }
    }

    @Test
    fun configMapper_enforcesVpnExclusionPriorityShiftDnsSplitAndFlowPinning() {
        val prefs = NetMergePreferences(
            schedulingMode = SchedulingMode.WEIGHTED,
            wifiEnabled = true,
            mobileEnabled = true,
            ethernetEnabled = true,
            wifiWeight = 60,
            mobileWeight = 40,
            ethernetWeight = 20,
            ethernetPriority = 0, // Must shift to 1 for Go PolicyStore (> 0)
            wifiPriority = 1,
            mobilePriority = 2
        )

        val networks = listOf(
            DetectedNetwork(
                networkId = "eth-1",
                networkType = NetworkType.ETHERNET,
                connectionState = ConnectionState.CONNECTED,
                hasInternetCapability = true,
                isInternetValidated = true,
                isDefaultNetwork = true,
                isVpn = false,
                interfaceName = "eth0",
                dnsServers = listOf("8.8.8.8", "2001:4860:4860::8888", "1.1.1.1")
            ),
            DetectedNetwork(
                networkId = "vpn-99",
                networkType = NetworkType.WIFI,
                connectionState = ConnectionState.CONNECTED,
                hasInternetCapability = true,
                isInternetValidated = true,
                isVpn = true,
                interfaceName = "tun0"
            )
        )

        val descriptorsJson = GoEngineConfigMapper.toNetworkDescriptorsJson(networks, prefs)
        val arr = JSONArray(descriptorsJson)
        assertEquals("VPN network must be excluded", 1, arr.length())
        val ethObj = arr.getJSONObject(0)
        assertEquals("eth-1", ethObj.getString("networkId"))
        assertEquals("ETHERNET", ethObj.getString("networkType"))
        assertFalse(ethObj.getBoolean("isVpn"))
        assertEquals(2, ethObj.getJSONArray("ipv4DnsServers").length())
        assertEquals(1, ethObj.getJSONArray("ipv6DnsServers").length())
        assertEquals(1, ethObj.getInt("priority"))

        val policyJson = GoEngineConfigMapper.toNetworkPolicyJson(prefs)
        val policyObj = JSONObject(policyJson)
        assertEquals("WEIGHTED", policyObj.getString("schedulingMode"))
        assertTrue(policyObj.getBoolean("pinFlowsToNetwork"))
        assertEquals(1, policyObj.getJSONObject("priorities").getInt("ETHERNET"))
        assertEquals(2, policyObj.getJSONObject("priorities").getInt("WIFI"))
        assertEquals(3, policyObj.getJSONObject("priorities").getInt("MOBILE"))

        val parsedInfo = GoEngineConfigMapper.parseEngineInfo(
            """{"version":"1.0.0","phase":"A1.4","forwardingImplemented":false,"defaultMtu":1500}"""
        )
        assertNotNull(parsedInfo)
        assertEquals("1.0.0", parsedInfo?.version)
        assertFalse(parsedInfo?.forwardingImplemented == true)

        val parsedMetrics = GoEngineConfigMapper.parseMetricsSnapshot(
            """{"isRunning":false,"forwardingImplemented":false,"packetsDropped":3}"""
        )
        assertEquals(3L, parsedMetrics?.packetsDropped)
    }

    @Test
    fun logLevelMapping_acceptsOnlyFrozenGoContractValues() {
        val allowed = setOf("MINIMAL", "STANDARD", "VERBOSE")

        // Default GoEngineConfigSpec and null/default preferences map to STANDARD.
        assertEquals("STANDARD", GoEngineConfigSpec(tunFd = 10L, mtu = 1500L).logLevel)
        assertEquals("STANDARD", GoEngineConfigMapper.toGoLogLevel(null))
        assertEquals("STANDARD", GoEngineConfigMapper.toGoLogLevel(NetMergePreferences().logLevel))
        assertEquals("STANDARD", GoEngineConfigMapper.toGoLogLevel(LogLevel.fromKey(null)))

        // Normal informational logging preference maps to STANDARD.
        assertEquals("STANDARD", GoEngineConfigMapper.toGoLogLevel(LogLevel.STANDARD))

        // Explicit MINIMAL and VERBOSE map strictly to uppercase Go enum values.
        assertEquals("MINIMAL", GoEngineConfigMapper.toGoLogLevel(LogLevel.MINIMAL))
        assertEquals("VERBOSE", GoEngineConfigMapper.toGoLogLevel(LogLevel.VERBOSE))

        // Every enum entry maps strictly into the frozen Go contract set.
        LogLevel.entries.forEach { level ->
            assertTrue(GoEngineConfigMapper.toGoLogLevel(level) in allowed)
        }

        // Unknown, legacy, blank, or null strings normalize safely to STANDARD.
        listOf(null, "", "   ", "info", "INFO", "warn", "debug", "TRACE_PAYLOADS", "unknown").forEach { raw ->
            assertEquals("Expected STANDARD for input=$raw", "STANDARD", GoEngineConfigMapper.normalizeGoLogLevel(raw))
        }
        assertEquals("STANDARD", GoEngineConfigMapper.toGoLogLevel(LogLevel.fromKey("info")))
        assertEquals("STANDARD", GoEngineConfigMapper.toGoLogLevel(LogLevel.fromKey("invalid")))
        assertEquals("MINIMAL", GoEngineConfigMapper.normalizeGoLogLevel(" minimal "))
        assertEquals("STANDARD", GoEngineConfigMapper.normalizeGoLogLevel("standard"))
        assertEquals("VERBOSE", GoEngineConfigMapper.normalizeGoLogLevel(" verbose "))
    }

    @Test
    fun adapter_passesOnlyFrozenGoLogLevelsForAllPreferences() {
        val expectedPairs = listOf(
            LogLevel.MINIMAL to "MINIMAL",
            LogLevel.STANDARD to "STANDARD",
            LogLevel.VERBOSE to "VERBOSE"
        )
        expectedPairs.forEach { (prefLevel, expectedGoLevel) ->
            val pipe = fakePipePfd()
            try {
                val api = FakeNativeApi()
                val adapter = GoEngineAdapter(
                    originalTunPfd = pipe[0],
                    socketProtector = fakeProtector(),
                    upstreamProvider = fakeUpstreamProvider(),
                    nativeApi = api,
                    preferencesProvider = { NetMergePreferences(logLevel = prefLevel) },
                    tunFdDuplicator = { CountingTunFdOwner(fd = 81) }
                )

                assertTrue(adapter.start().isFailure)
                assertEquals(expectedGoLevel, api.lastConfig.get()?.logLevel)
            } finally {
                pipe.forEach { it.close() }
            }
        }
    }

    @Test
    fun networkVpnService_featureFlagDisabled_keepsKotlinEngineUnchanged() {
        val pipe = fakePipePfd()
        val manager = app().container.vpnManager
        manager.clearError()

        val controller = Robolectric.buildService(NetworkVpnService::class.java)
        val service = controller.create().get()
        val kotlinEngine = StubKotlinEngine()
        var goFactoryCalls = 0

        service.foregroundPromoter = { _, _ -> }
        service.permissionGrantedCheck = { true }
        service.upstreamProviderOverride = fakeUpstreamProvider()
        service.tunEstablisher = { pipe[0] }
        service.goEngineEnabledProvider = { false }
        service.goEngineAdapterFactory = { _, _, _ ->
            goFactoryCalls++
            throw AssertionError("Go adapter must not be created when feature flag is false")
        }
        service.engineFactory = { _, _, _ -> kotlinEngine }

        try {
            service.onStartCommand(Intent(app(), NetworkVpnService::class.java).apply {
                action = NetworkVpnService.ACTION_START
            }, 0, 1)

            assertEquals(0, goFactoryCalls)
            assertEquals(1, kotlinEngine.startCalls.get())
            assertEquals(VpnStatus.CONNECTED, manager.vpnState.value.status)
            assertFalse(manager.goEngineStatus.value.featureFlagEnabled)
            assertFalse(manager.goEngineStatus.value.fallbackToKotlin)
            assertEquals("Kotlin", manager.goEngineStatus.value.activeBackendLabel)
        } finally {
            controller.destroy()
            pipe[1].close()
        }
    }

    @Test
    fun networkVpnService_featureFlagEnabled_fallsBackSafelyToKotlinEngine() {
        val pipe = fakePipePfd()
        val manager = app().container.vpnManager
        manager.clearError()

        val controller = Robolectric.buildService(NetworkVpnService::class.java)
        val service = controller.create().get()
        val kotlinEngine = StubKotlinEngine()
        val dupOwner = CountingTunFdOwner(fd = 61)
        val api = FakeNativeApi()

        service.foregroundPromoter = { _, _ -> }
        service.permissionGrantedCheck = { true }
        service.upstreamProviderOverride = fakeUpstreamProvider()
        service.tunEstablisher = { pipe[0] }
        service.goEngineEnabledProvider = { true }
        service.goEngineAdapterFactory = { pfd, protector, provider ->
            GoEngineAdapter(
                originalTunPfd = pfd,
                socketProtector = protector,
                upstreamProvider = provider,
                nativeApi = api,
                tunFdDuplicator = { dupOwner }
            )
        }
        service.engineFactory = { _, _, _ -> kotlinEngine }

        val logs = java.util.Collections.synchronizedList(mutableListOf<String>())
        com.nextgenfix.netmergepro.vpn.engine.VpnLog.testSink = { _, msg -> logs.add(msg) }
        try {
            service.onStartCommand(Intent(app(), NetworkVpnService::class.java).apply {
                action = NetworkVpnService.ACTION_START
            }, 0, 1)

            assertEquals(1, kotlinEngine.startCalls.get())
            assertEquals(VpnStatus.CONNECTED, manager.vpnState.value.status)
            assertEquals(1, dupOwner.closeCalls.get())
            assertTrue("Original TUN FD must stay open for Kotlin fallback", pipe[0].fileDescriptor.valid())

            val status = manager.goEngineStatus.value
            assertTrue(status.featureFlagEnabled)
            assertTrue(status.nativeLibraryLoaded)
            assertTrue(status.goEngineInitialized)
            assertFalse(status.packetStackInitialized)
            assertFalse(status.packetForwardingActive)
            assertTrue(status.fallbackToKotlin)
            assertEquals("Kotlin", status.activeBackendLabel)

            assertTrue(logs.any { it.contains("GO_NATIVE_LIBRARY_PRESENT=true") })
            assertTrue(logs.any { it.contains("GO_JAVA_BINDINGS_RESOLVED=true") })
            assertTrue(logs.any { it.contains("GO_NATIVE_LIBRARY_LOADED=true") })
            assertTrue(logs.any { it.contains("GO_ENGINE_INITIALIZED=true") })
            assertTrue(logs.any { it.contains("GO_PACKET_STACK_INITIALIZED=false") })
            assertTrue(logs.any { it.contains("GO_PACKET_FORWARDING_ACTIVE=false") })
            assertTrue(logs.any { it.contains("GO_ENGINE_STOPPED=true") })
            assertTrue(logs.any { it.contains("GO_FALLBACK_TO_KOTLIN=true") })
            assertFalse(logs.any { it.contains("GO_PACKET_FORWARDING_ACTIVE=true") })
            assertFalse(logs.any { it.contains("GO_PACKET_STACK_INITIALIZED=true") })
        } finally {
            com.nextgenfix.netmergepro.vpn.engine.VpnLog.testSink = null
            controller.destroy()
            pipe[1].close()
        }
    }

    @Test
    fun networkVpnService_onDestroyDuringGoStartup_cancelsProbeAndSkipsKotlinFallback() {
        val pipe = fakePipePfd()
        val executor = Executors.newFixedThreadPool(2)
        val manager = app().container.vpnManager
        manager.clearError()

        val controller = Robolectric.buildService(NetworkVpnService::class.java)
        val service = controller.create().get()
        val kotlinFactoryCalls = AtomicInteger(0)
        val enteredGo = CountDownLatch(1)
        val releaseGo = CountDownLatch(1)
        val dupOwner = CountingTunFdOwner(fd = 92)

        val api = FakeNativeApi(
            onStart = { _, _ ->
                enteredGo.countDown()
                releaseGo.await(2, TimeUnit.SECONDS)
            }
        )

        service.foregroundPromoter = { _, _ -> }
        service.permissionGrantedCheck = { true }
        service.upstreamProviderOverride = fakeUpstreamProvider()
        service.tunEstablisher = { pipe[0] }
        service.goEngineEnabledProvider = { true }
        service.goEngineAdapterFactory = { pfd, protector, provider ->
            GoEngineAdapter(
                originalTunPfd = pfd,
                socketProtector = protector,
                upstreamProvider = provider,
                nativeApi = api,
                tunFdDuplicator = { dupOwner }
            )
        }
        service.engineFactory = { _, _, _ ->
            kotlinFactoryCalls.incrementAndGet()
            StubKotlinEngine()
        }

        try {
            val startFuture = executor.submit {
                service.onStartCommand(Intent(app(), NetworkVpnService::class.java).apply {
                    action = NetworkVpnService.ACTION_START
                }, 0, 1)
            }
            assertTrue("Service did not enter Go probe", enteredGo.await(2, TimeUnit.SECONDS))

            // Simulate service destruction mid-probe; release Go shortly after stop() starts.
            executor.submit {
                Thread.sleep(50)
                releaseGo.countDown()
            }
            controller.destroy()
            startFuture.get(2, TimeUnit.SECONDS)

            assertEquals("Kotlin fallback must NOT start after onDestroy()", 0, kotlinFactoryCalls.get())
            assertEquals(1, dupOwner.closeCalls.get())
            assertFalse("Original TUN FD must be closed on abort", pipe[0].fileDescriptor.valid())
        } finally {
            executor.shutdownNow()
            try { pipe[0].close() } catch (_: Exception) {}
            try { pipe[1].close() } catch (_: Exception) {}
        }
    }
}

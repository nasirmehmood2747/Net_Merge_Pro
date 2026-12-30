package com.nextgenfix.netmergepro.vpn.engine.go

import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy

/**
 * Reflection-based bridge to the frozen gomobile Java bindings (`netmergeengine.*`, API v1.0.0).
 *
 * Allows the app to compile and test cleanly when Phase A1.4 AARs are not bundled in `app/libs/`,
 * and strictly prevents inventing methods outside the frozen contract.
 */
class ReflectiveGoEngineNativeBridge(
    private val classLoader: ClassLoader? = ReflectiveGoEngineNativeBridge::class.java.classLoader
) : GoEngineNativeApi {

    private data class BoundMethods(
        val singletonClass: Class<*>,
        val engineConfigClass: Class<*>,
        val flowDecisionClass: Class<*>,
        val hostCallbackInterface: Class<*>,
        val start: Method,
        val stop: Method,
        val isRunning: Method,
        val setNetworks: Method,
        val setNetworkPolicy: Method,
        val getConfiguredNetworks: Method,
        val getNetworkPolicy: Method,
        val defaultNetworkPolicyJson: Method,
        val defaultEngineConfig: Method,
        val closeNetworkSessions: Method,
        val closeSessionById: Method,
        val getMetrics: Method,
        val getActiveConnections: Method,
        val getEngineInfo: Method,
        val cfgSetTunFd: Method,
        val cfgSetMtu: Method,
        val cfgSetEnableIpv4: Method,
        val cfgSetEnableIpv6: Method,
        val cfgSetNetworkSelectionMode: Method,
        val cfgSetLogLevel: Method,
        val fdSetAllow: Method,
        val fdSetSessionId: Method,
        val fdSetNetworkId: Method,
        val fdSetEffectiveDstIp: Method,
        val fdSetUploadBps: Method,
        val fdSetDownloadBps: Method,
        val fdSetReason: Method
    )

    private val lock = Any()
    @Volatile
    private var bound: BoundMethods? = null

    override fun loadNativeLibrary(): Result<Unit> {
        return try {
            ensureBound()
            Result.success(Unit)
        } catch (t: Throwable) {
            Result.failure(classifyNativeFailure(t))
        }
    }

    override fun probeDiagnosticStages(): GoDiagnosticProbeResult {
        bound?.let { cached ->
            return try {
                val infoJson = (invokeUnwrapping(cached.getEngineInfo, null) as? String) ?: ""
                val parsed = GoEngineConfigMapper.parseEngineInfo(infoJson)
                GoDiagnosticProbeResult(
                    javaBindingsResolved = true,
                    nativeLibraryLoaded = true,
                    engineInitialized = parsed != null && parsed.version.isNotBlank(),
                    engineInfoJson = infoJson
                )
            } catch (t: Throwable) {
                GoDiagnosticProbeResult(
                    javaBindingsResolved = true,
                    nativeLibraryLoaded = true,
                    engineInitialized = false,
                    errorMessage = classifyNativeFailure(t).message
                )
            }
        }

        // Step 1: Resolve all 4 contract classes & method signatures WITHOUT running <clinit>.
        val resolvedMethods = try {
            synchronized(lock) {
                resolveMethodsWithoutInit(classLoader)
            }
        } catch (t: Throwable) {
            return GoDiagnosticProbeResult(
                javaBindingsResolved = false,
                nativeLibraryLoaded = false,
                engineInitialized = false,
                errorMessage = classifyNativeFailure(t).message
            )
        }

        // Step 2: Initialize Netmergeengine (runs go.Seq.touch() -> System.loadLibrary("gojni") + _init()).
        try {
            Class.forName(CLASS_NETMERGEENGINE, true, classLoader ?: ReflectiveGoEngineNativeBridge::class.java.classLoader)
        } catch (t: Throwable) {
            return GoDiagnosticProbeResult(
                javaBindingsResolved = true,
                nativeLibraryLoaded = false,
                engineInitialized = false,
                errorMessage = classifyNativeFailure(t).message
            )
        }

        // Step 3: Invoke getEngineInfo() to confirm Go engine initialization works across JNI.
        return try {
            val infoJson = (invokeUnwrapping(resolvedMethods.getEngineInfo, null) as? String) ?: ""
            synchronized(lock) {
                bound = resolvedMethods
            }
            val parsed = GoEngineConfigMapper.parseEngineInfo(infoJson)
            GoDiagnosticProbeResult(
                javaBindingsResolved = true,
                nativeLibraryLoaded = true,
                engineInitialized = parsed != null && parsed.version.isNotBlank(),
                engineInfoJson = infoJson
            )
        } catch (t: Throwable) {
            GoDiagnosticProbeResult(
                javaBindingsResolved = true,
                nativeLibraryLoaded = true,
                engineInitialized = false,
                errorMessage = classifyNativeFailure(t).message
            )
        }
    }

    override fun start(config: GoEngineConfigSpec, callback: GoHostCallbackDelegate) {
        val m = ensureBound()
        val cfgObj = m.defaultEngineConfig.invoke(null, config.tunFd)
            ?: m.engineConfigClass.getDeclaredConstructor().newInstance()
        m.cfgSetTunFd.invoke(cfgObj, config.tunFd)
        m.cfgSetMtu.invoke(cfgObj, config.mtu)
        m.cfgSetEnableIpv4.invoke(cfgObj, config.enableIpv4)
        m.cfgSetEnableIpv6.invoke(cfgObj, config.enableIpv6)
        m.cfgSetNetworkSelectionMode.invoke(cfgObj, config.networkSelectionMode)
        m.cfgSetLogLevel.invoke(cfgObj, GoEngineConfigMapper.normalizeGoLogLevel(config.logLevel))

        val callbackProxy = createHostCallbackProxy(m, callback)
        invokeUnwrapping(m.start, null, cfgObj, callbackProxy)
    }

    override fun stop() {
        val m = bound ?: return
        try {
            invokeUnwrapping(m.stop, null)
        } catch (_: Throwable) {
            // Stop must remain best-effort and never crash teardown.
        }
    }

    override fun isRunning(): Boolean {
        val m = bound ?: return false
        return try {
            (invokeUnwrapping(m.isRunning, null) as? Boolean) ?: false
        } catch (_: Throwable) {
            false
        }
    }

    override fun setNetworks(networksJson: String) {
        val m = ensureBound()
        invokeUnwrapping(m.setNetworks, null, networksJson)
    }

    override fun setNetworkPolicy(policyJson: String) {
        val m = ensureBound()
        invokeUnwrapping(m.setNetworkPolicy, null, policyJson)
    }

    override fun getConfiguredNetworks(): String {
        val m = bound ?: return "[]"
        return (invokeUnwrapping(m.getConfiguredNetworks, null) as? String) ?: "[]"
    }

    override fun getNetworkPolicy(): String {
        val m = bound ?: return ""
        return (invokeUnwrapping(m.getNetworkPolicy, null) as? String) ?: ""
    }

    override fun defaultNetworkPolicyJson(): String {
        val m = ensureBound()
        return (invokeUnwrapping(m.defaultNetworkPolicyJson, null) as? String) ?: ""
    }

    override fun closeNetworkSessions(networkId: String): Long {
        val m = bound ?: return 0L
        return (invokeUnwrapping(m.closeNetworkSessions, null, networkId) as? Long) ?: 0L
    }

    override fun closeSessionById(sessionId: String): Boolean {
        val m = bound ?: return false
        return (invokeUnwrapping(m.closeSessionById, null, sessionId) as? Boolean) ?: false
    }

    override fun getMetrics(): String {
        val m = bound ?: return ""
        return (invokeUnwrapping(m.getMetrics, null) as? String) ?: ""
    }

    override fun getActiveConnections(): String {
        val m = bound ?: return "[]"
        return (invokeUnwrapping(m.getActiveConnections, null) as? String) ?: "[]"
    }

    override fun getEngineInfo(): String {
        val m = ensureBound()
        return (invokeUnwrapping(m.getEngineInfo, null) as? String) ?: ""
    }

    private fun ensureBound(): BoundMethods {
        bound?.let { return it }
        synchronized(lock) {
            bound?.let { return it }
            val resolved = resolveMethodsWithoutInit(classLoader)
            Class.forName(CLASS_NETMERGEENGINE, true, classLoader ?: ReflectiveGoEngineNativeBridge::class.java.classLoader)
            // Touching getEngineInfo confirms JNI round-trip into Go completes cleanly.
            invokeUnwrapping(resolved.getEngineInfo, null)
            bound = resolved
            return resolved
        }
    }

    private fun resolveMethodsWithoutInit(loader: ClassLoader?): BoundMethods {
        val singleton = loadClass(CLASS_NETMERGEENGINE, loader, initialize = false)
        val engineConfig = loadClass(CLASS_ENGINE_CONFIG, loader, initialize = false)
        val flowDecision = loadClass(CLASS_FLOW_DECISION, loader, initialize = false)
        val hostCallback = loadClass(CLASS_HOST_CALLBACK, loader, initialize = false)

        return BoundMethods(
            singletonClass = singleton,
            engineConfigClass = engineConfig,
            flowDecisionClass = flowDecision,
            hostCallbackInterface = hostCallback,
            start = singleton.getMethod("start", engineConfig, hostCallback),
            stop = singleton.getMethod("stop"),
            isRunning = singleton.getMethod("isRunning"),
            setNetworks = singleton.getMethod("setNetworks", String::class.java),
            setNetworkPolicy = singleton.getMethod("setNetworkPolicy", String::class.java),
            getConfiguredNetworks = singleton.getMethod("getConfiguredNetworks"),
            getNetworkPolicy = singleton.getMethod("getNetworkPolicy"),
            defaultNetworkPolicyJson = singleton.getMethod("defaultNetworkPolicyJSON"),
            defaultEngineConfig = singleton.getMethod("defaultEngineConfig", Long::class.javaPrimitiveType),
            closeNetworkSessions = singleton.getMethod("closeNetworkSessions", String::class.java),
            closeSessionById = singleton.getMethod("closeSessionById", String::class.java),
            getMetrics = singleton.getMethod("getMetrics"),
            getActiveConnections = singleton.getMethod("getActiveConnections"),
            getEngineInfo = singleton.getMethod("getEngineInfo"),
            cfgSetTunFd = engineConfig.getMethod("setTunFd", Long::class.javaPrimitiveType),
            cfgSetMtu = engineConfig.getMethod("setMtu", Long::class.javaPrimitiveType),
            cfgSetEnableIpv4 = engineConfig.getMethod("setEnableIpv4", Boolean::class.javaPrimitiveType),
            cfgSetEnableIpv6 = engineConfig.getMethod("setEnableIpv6", Boolean::class.javaPrimitiveType),
            cfgSetNetworkSelectionMode = engineConfig.getMethod("setNetworkSelectionMode", String::class.java),
            cfgSetLogLevel = engineConfig.getMethod("setLogLevel", String::class.java),
            fdSetAllow = flowDecision.getMethod("setAllow", Boolean::class.javaPrimitiveType),
            fdSetSessionId = flowDecision.getMethod("setSessionId", String::class.java),
            fdSetNetworkId = flowDecision.getMethod("setNetworkId", String::class.java),
            fdSetEffectiveDstIp = flowDecision.getMethod("setEffectiveDstIp", String::class.java),
            fdSetUploadBps = flowDecision.getMethod("setUploadBps", Long::class.javaPrimitiveType),
            fdSetDownloadBps = flowDecision.getMethod("setDownloadBps", Long::class.javaPrimitiveType),
            fdSetReason = flowDecision.getMethod("setReason", String::class.java)
        )
    }

    private fun createHostCallbackProxy(
        m: BoundMethods,
        delegate: GoHostCallbackDelegate
    ): Any {
        val loader = m.hostCallbackInterface.classLoader ?: classLoader
        return Proxy.newProxyInstance(loader, arrayOf(m.hostCallbackInterface)) { _, method, args ->
            when (method.name) {
                "allocateFlow" -> {
                    val decision = delegate.allocateFlow(
                        isTcp = args?.getOrNull(0) as? Boolean ?: false,
                        isDns = args?.getOrNull(1) as? Boolean ?: false,
                        srcIp = args?.getOrNull(2) as? String ?: "",
                        srcPort = args?.getOrNull(3) as? Long ?: 0L,
                        dstIp = args?.getOrNull(4) as? String ?: "",
                        dstPort = args?.getOrNull(5) as? Long ?: 0L
                    )
                    toJavaFlowDecision(m, decision)
                }
                "reallocateExcluding" -> {
                    val decision = delegate.reallocateExcluding(
                        isTcp = args?.getOrNull(0) as? Boolean ?: false,
                        isDns = args?.getOrNull(1) as? Boolean ?: false,
                        dstIp = args?.getOrNull(2) as? String ?: "",
                        dstPort = args?.getOrNull(3) as? Long ?: 0L,
                        excludedNetIdsCsv = args?.getOrNull(4) as? String ?: ""
                    )
                    toJavaFlowDecision(m, decision)
                }
                "protectAndBind" -> {
                    delegate.protectAndBind(
                        fd = args?.getOrNull(0) as? Long ?: -1L,
                        networkId = args?.getOrNull(1) as? String ?: "",
                        isTcp = args?.getOrNull(2) as? Boolean ?: false
                    )
                }
                "onFlowEstablished" -> {
                    delegate.onFlowEstablished(
                        sessionId = args?.getOrNull(0) as? String ?: "",
                        networkId = args?.getOrNull(1) as? String ?: ""
                    )
                    null
                }
                "onFlowClosed" -> {
                    delegate.onFlowClosed(
                        sessionId = args?.getOrNull(0) as? String ?: "",
                        networkId = args?.getOrNull(1) as? String ?: "",
                        result = args?.getOrNull(2) as? String ?: "",
                        reason = args?.getOrNull(3) as? String ?: "",
                        bytesSent = args?.getOrNull(4) as? Long ?: 0L,
                        bytesRecv = args?.getOrNull(5) as? Long ?: 0L
                    )
                    null
                }
                "onFlowFailed" -> {
                    delegate.onFlowFailed(
                        networkId = args?.getOrNull(0) as? String ?: "",
                        stage = args?.getOrNull(1) as? String ?: "",
                        reason = args?.getOrNull(2) as? String ?: ""
                    )
                    null
                }
                "onDnsEvent" -> {
                    delegate.onDnsEvent(
                        networkId = args?.getOrNull(0) as? String ?: "",
                        eventType = args?.getOrNull(1) as? String ?: ""
                    )
                    null
                }
                "onLog" -> {
                    delegate.onLog(
                        level = args?.getOrNull(0) as? String ?: "I",
                        message = args?.getOrNull(1) as? String ?: ""
                    )
                    null
                }
                "hashCode" -> System.identityHashCode(delegate)
                "equals" -> false
                "toString" -> "NetMergeGoHostCallbackProxy"
                else -> null
            }
        }
    }

    private fun toJavaFlowDecision(m: BoundMethods, spec: GoFlowDecisionSpec): Any {
        val obj = m.flowDecisionClass.getDeclaredConstructor().newInstance()
        m.fdSetAllow.invoke(obj, spec.allow)
        m.fdSetSessionId.invoke(obj, spec.sessionId)
        m.fdSetNetworkId.invoke(obj, spec.networkId)
        m.fdSetEffectiveDstIp.invoke(obj, spec.effectiveDstIp)
        m.fdSetUploadBps.invoke(obj, spec.uploadBps)
        m.fdSetDownloadBps.invoke(obj, spec.downloadBps)
        m.fdSetReason.invoke(obj, spec.reason)
        return obj
    }

    private fun loadClass(name: String, loader: ClassLoader?, initialize: Boolean = true): Class<*> {
        val resolvedLoader = loader ?: ReflectiveGoEngineNativeBridge::class.java.classLoader
        return Class.forName(name, initialize, resolvedLoader)
    }

    private fun invokeUnwrapping(method: Method, target: Any?, vararg args: Any?): Any? {
        return try {
            method.invoke(target, *args)
        } catch (ex: InvocationTargetException) {
            throw ex.targetException ?: ex
        }
    }

    private fun classifyNativeFailure(t: Throwable): Throwable {
        val cause = if (t is InvocationTargetException) t.targetException ?: t else t
        return when (cause) {
            is GoEngineException -> cause
            is ClassNotFoundException -> GoEngineException(
                code = GoEngineErrorCodes.INTERNAL,
                message = "Go engine AAR classes not bundled (${cause.message ?: CLASS_NETMERGEENGINE}).",
                cause = cause
            )
            is UnsatisfiedLinkError -> GoEngineException(
                code = GoEngineErrorCodes.INTERNAL,
                message = "Go native library libgojni.so failed to load (${cause.message ?: "unsatisfied link"}).",
                cause = cause
            )
            is ExceptionInInitializerError -> GoEngineException(
                code = GoEngineErrorCodes.INTERNAL,
                message = "Go engine static initializer failed (${cause.cause?.message ?: cause.message}).",
                cause = cause
            )
            is NoSuchMethodException -> GoEngineException(
                code = GoEngineErrorCodes.INTERNAL,
                message = "Go engine API mismatch against frozen contract v1.0.0 (${cause.message}).",
                cause = cause
            )
            is LinkageError -> GoEngineException(
                code = GoEngineErrorCodes.INTERNAL,
                message = "Go native linkage failure (${cause.message}).",
                cause = cause
            )
            else -> GoEngineException(
                code = GoEngineErrorCodes.INTERNAL,
                message = cause.message ?: "Unexpected Go engine load failure.",
                cause = cause
            )
        }
    }

    companion object {
        const val CLASS_NETMERGEENGINE = "netmergeengine.Netmergeengine"
        const val CLASS_ENGINE_CONFIG = "netmergeengine.EngineConfig"
        const val CLASS_FLOW_DECISION = "netmergeengine.FlowDecision"
        const val CLASS_HOST_CALLBACK = "netmergeengine.HostCallback"
    }
}

package com.nextgenfix.netmergepro

import android.os.ParcelFileDescriptor
import com.nextgenfix.netmergepro.vpn.engine.go.GoEngineAdapter
import com.nextgenfix.netmergepro.vpn.engine.go.GoEngineErrorCodes
import com.nextgenfix.netmergepro.vpn.engine.go.GoEngineException
import com.nextgenfix.netmergepro.vpn.engine.go.ReflectiveGoEngineNativeBridge
import com.nextgenfix.netmergepro.vpn.engine.go.TunFdOwner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * Phase B2 tests exercising the REAL generated `netmergeengine.*` classes unpacked from
 * `app/libs/netmergeengine-arm64-v8a.aar` and `app/libs/netmergeengine-x86_64.aar`.
 *
 * Scope honesty:
 * - Verifies bytecode presence, class set, method signatures, and frozen constants from the genuine
 *   Phase A1.4 `classes.jar`.
 * - Verifies graceful handling when `libgojni.so` (Android Bionic ELF) cannot be `dlopen`ed on a
 *   glibc Linux host JVM.
 * - Does NOT claim Android runtime `System.loadLibrary("gojni")` succeeded — that requires an
 *   Android device or emulator.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PhaseB2RealAarContractTest {

    private fun loadWithoutInit(name: String): Class<*> =
        Class.forName(name, false, javaClass.classLoader)

    @Test
    fun realAar_containsAll14FrozenNetmergeengineClasses() {
        val expected = listOf(
            "netmergeengine.Netmergeengine",
            "netmergeengine.EngineConfig",
            "netmergeengine.FlowDecision",
            "netmergeengine.HostCallback",
            "netmergeengine.Engine",
            "netmergeengine.MetricsCollector",
            "netmergeengine.SessionRegistry",
            "netmergeengine.PolicyStore",
            "netmergeengine.PacketStack",
            "netmergeengine.EngineInfo",
            "netmergeengine.MetricsSnapshot",
            "netmergeengine.ActiveConnectionInfo",
            "netmergeengine.NetworkDescriptor",
            "netmergeengine.NetworkPolicy"
        )
        expected.forEach { fqcn ->
            val cls = loadWithoutInit(fqcn)
            assertNotNull("Expected bundled class missing: $fqcn", cls)
        }
        assertNotNull(loadWithoutInit("go.Seq"))
        assertNotNull(loadWithoutInit("go.Universe"))
    }

    @Test
    fun realAar_matchesFrozenConstantsAndPhaseVersion() {
        // Parse ConstantValue attributes directly from the real bundled classfile bytecode so
        // we verify exact AAR contract values without triggering Bionic System.loadLibrary("gojni").
        val classBytes = javaClass.classLoader
            ?.getResourceAsStream("netmergeengine/Netmergeengine.class")
            ?.use { it.readBytes() }
            ?: error("netmergeengine/Netmergeengine.class not found on test classpath")
        val constants = readClassConstantValues(classBytes)

        assertEquals("phase-a1.4-foundation-1.0.0", constants["PhaseVersion"])
        assertEquals(576L, constants["MinMTU"])
        assertEquals(1500L, constants["DefaultMTU"])
        assertEquals(9000L, constants["MaxMTU"])

        assertEquals(GoEngineErrorCodes.OK, constants["ErrCodeOk"])
        assertEquals(GoEngineErrorCodes.PROTECT_FAILED, constants["ErrCodeProtectFailed"])
        assertEquals(GoEngineErrorCodes.BIND_FAILED, constants["ErrCodeBindFailed"])
        assertEquals(GoEngineErrorCodes.NO_NETWORK, constants["ErrCodeNoNetwork"])
        assertEquals(GoEngineErrorCodes.INVALID_FD, constants["ErrCodeInvalidFd"])
        assertEquals(GoEngineErrorCodes.INVALID_MTU, constants["ErrCodeInvalidMtu"])
        assertEquals(GoEngineErrorCodes.ALREADY_RUNNING, constants["ErrCodeAlreadyRunning"])
        assertEquals(GoEngineErrorCodes.NOT_IMPLEMENTED, constants["ErrCodeNotImplemented"])
        assertEquals(GoEngineErrorCodes.PANIC, constants["ErrCodePanic"])
        assertEquals(GoEngineErrorCodes.INTERNAL, constants["ErrCodeInternal"])
    }

    private fun readClassConstantValues(bytes: ByteArray): Map<String, Any> {
        val dis = java.io.DataInputStream(java.io.ByteArrayInputStream(bytes))
        val magic = dis.readInt()
        check(magic == 0xCAFEBABE.toInt()) { "Invalid classfile magic" }
        dis.readUnsignedShort() // minor
        dis.readUnsignedShort() // major

        val cpCount = dis.readUnsignedShort()
        val cp = arrayOfNulls<Any>(cpCount)
        var i = 1
        while (i < cpCount) {
            when (val tag = dis.readUnsignedByte()) {
                1 -> cp[i] = dis.readUTF() // Utf8
                3 -> cp[i] = dis.readInt() // Integer
                4 -> cp[i] = dis.readFloat() // Float
                5 -> { cp[i] = dis.readLong(); i++ } // Long (2 slots)
                6 -> { cp[i] = dis.readDouble(); i++ } // Double (2 slots)
                7 -> cp[i] = dis.readUnsignedShort() // Class
                8 -> cp[i] = Pair("String", dis.readUnsignedShort()) // String ref
                9, 10, 11, 12, 17, 18 -> { dis.readUnsignedShort(); dis.readUnsignedShort() }
                15 -> { dis.readUnsignedByte(); dis.readUnsignedShort() }
                16, 19, 20 -> dis.readUnsignedShort()
                else -> error("Unsupported constant pool tag: $tag")
            }
            i++
        }

        dis.readUnsignedShort() // access_flags
        dis.readUnsignedShort() // this_class
        dis.readUnsignedShort() // super_class
        val ifCount = dis.readUnsignedShort()
        repeat(ifCount) { dis.readUnsignedShort() }

        val result = mutableMapOf<String, Any>()
        val fieldCount = dis.readUnsignedShort()
        repeat(fieldCount) {
            dis.readUnsignedShort() // access_flags
            val nameIdx = dis.readUnsignedShort()
            dis.readUnsignedShort() // descriptor_idx
            val fieldName = cp[nameIdx] as String
            val attrCount = dis.readUnsignedShort()
            repeat(attrCount) {
                val attrName = cp[dis.readUnsignedShort()] as String
                val attrLen = dis.readInt()
                if (attrName == "ConstantValue" && attrLen == 2) {
                    val valueIdx = dis.readUnsignedShort()
                    val entry = cp[valueIdx]
                    if (entry is Pair<*, *> && entry.first == "String") {
                        result[fieldName] = cp[entry.second as Int] as String
                    } else if (entry != null) {
                        result[fieldName] = entry
                    }
                } else {
                    dis.skipBytes(attrLen)
                }
            }
        }
        return result
    }

    @Test
    fun realAar_matchesAllMethodsResolvedByReflectiveBridge() {
        val singleton = loadWithoutInit(ReflectiveGoEngineNativeBridge.CLASS_NETMERGEENGINE)
        val engineConfig = loadWithoutInit(ReflectiveGoEngineNativeBridge.CLASS_ENGINE_CONFIG)
        val flowDecision = loadWithoutInit(ReflectiveGoEngineNativeBridge.CLASS_FLOW_DECISION)
        val hostCallback = loadWithoutInit(ReflectiveGoEngineNativeBridge.CLASS_HOST_CALLBACK)

        assertTrue("HostCallback must be an interface", hostCallback.isInterface)

        // Netmergeengine static entry points
        assertEquals(Void.TYPE, singleton.getMethod("start", engineConfig, hostCallback).returnType)
        assertEquals(Void.TYPE, singleton.getMethod("stop").returnType)
        assertEquals(Boolean::class.javaPrimitiveType, singleton.getMethod("isRunning").returnType)
        assertEquals(Void.TYPE, singleton.getMethod("setNetworks", String::class.java).returnType)
        assertEquals(Void.TYPE, singleton.getMethod("setNetworkPolicy", String::class.java).returnType)
        assertEquals(String::class.java, singleton.getMethod("getConfiguredNetworks").returnType)
        assertEquals(String::class.java, singleton.getMethod("getNetworkPolicy").returnType)
        assertEquals(String::class.java, singleton.getMethod("defaultNetworkPolicyJSON").returnType)
        assertEquals(engineConfig, singleton.getMethod("defaultEngineConfig", Long::class.javaPrimitiveType).returnType)
        assertEquals(Long::class.javaPrimitiveType, singleton.getMethod("closeNetworkSessions", String::class.java).returnType)
        assertEquals(Boolean::class.javaPrimitiveType, singleton.getMethod("closeSessionById", String::class.java).returnType)
        assertEquals(String::class.java, singleton.getMethod("getMetrics").returnType)
        assertEquals(String::class.java, singleton.getMethod("getActiveConnections").returnType)
        assertEquals(String::class.java, singleton.getMethod("getEngineInfo").returnType)

        // EngineConfig setters + validate()
        engineConfig.getMethod("setTunFd", Long::class.javaPrimitiveType)
        engineConfig.getMethod("setMtu", Long::class.javaPrimitiveType)
        engineConfig.getMethod("setEnableIpv4", Boolean::class.javaPrimitiveType)
        engineConfig.getMethod("setEnableIpv6", Boolean::class.javaPrimitiveType)
        engineConfig.getMethod("setNetworkSelectionMode", String::class.java)
        engineConfig.getMethod("setLogLevel", String::class.java)
        engineConfig.getMethod("validate")

        // FlowDecision setters
        flowDecision.getMethod("setAllow", Boolean::class.javaPrimitiveType)
        flowDecision.getMethod("setSessionId", String::class.java)
        flowDecision.getMethod("setNetworkId", String::class.java)
        flowDecision.getMethod("setEffectiveDstIp", String::class.java)
        flowDecision.getMethod("setUploadBps", Long::class.javaPrimitiveType)
        flowDecision.getMethod("setDownloadBps", Long::class.javaPrimitiveType)
        flowDecision.getMethod("setReason", String::class.java)

        // HostCallback contract methods
        assertEquals(
            flowDecision,
            hostCallback.getMethod(
                "allocateFlow",
                Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                String::class.java,
                Long::class.javaPrimitiveType,
                String::class.java,
                Long::class.javaPrimitiveType
            ).returnType
        )
        assertEquals(
            flowDecision,
            hostCallback.getMethod(
                "reallocateExcluding",
                Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                String::class.java,
                Long::class.javaPrimitiveType,
                String::class.java
            ).returnType
        )
        assertEquals(
            Long::class.javaPrimitiveType,
            hostCallback.getMethod(
                "protectAndBind",
                Long::class.javaPrimitiveType,
                String::class.java,
                Boolean::class.javaPrimitiveType
            ).returnType
        )
        hostCallback.getMethod("onFlowEstablished", String::class.java, String::class.java)
        hostCallback.getMethod(
            "onFlowClosed",
            String::class.java,
            String::class.java,
            String::class.java,
            String::class.java,
            Long::class.javaPrimitiveType,
            Long::class.javaPrimitiveType
        )
        hostCallback.getMethod("onFlowFailed", String::class.java, String::class.java, String::class.java)
        hostCallback.getMethod("onDnsEvent", String::class.java, String::class.java)
        hostCallback.getMethod("onLog", String::class.java, String::class.java)
    }

    @Test
    fun realAar_reflectiveBridgeAndAdapterFailGracefullyOnHostJvmWithoutCrashing() {
        val tempFile = File.createTempFile("netmerge_b2_test_", ".tmp")
        val original = ParcelFileDescriptor.open(tempFile, ParcelFileDescriptor.MODE_READ_WRITE)
        try {
            val bridge = ReflectiveGoEngineNativeBridge(classLoader = javaClass.classLoader)
            val dupClosed = AtomicInteger(0)
            val adapter = GoEngineAdapter(
                originalTunPfd = original,
                socketProtector = null,
                upstreamProvider = null,
                nativeApi = bridge,
                tunFdDuplicator = {
                    object : TunFdOwner {
                        override val fd: Int = 123
                        override val isClosed: Boolean get() = dupClosed.get() > 0
                        override fun close() { dupClosed.incrementAndGet() }
                    }
                }
            )

            // On a glibc Linux host JVM, System.loadLibrary("gojni") inside Netmergeengine.<clinit>
            // fails cleanly with UnsatisfiedLinkError / ExceptionInInitializerError (wrapped as GoEngineException).
            val logs = java.util.Collections.synchronizedList(mutableListOf<String>())
            com.nextgenfix.netmergepro.vpn.engine.VpnLog.testSink = { _, msg -> logs.add(msg) }
            try {
                val result = adapter.start()
                assertTrue("Expected honest failure on non-Android host JVM", result.isFailure)
                assertTrue(result.exceptionOrNull() is GoEngineException)

                // Repeated stop/detach must stay safe and idempotent.
                adapter.stop()
                adapter.stop()
                adapter.detachHost()

                assertTrue("Real AAR classes must resolve without <clinit>", adapter.lastJavaBindingsResolved)
                assertTrue(adapter.lastEngineStopped)
                assertTrue(logs.any { it.contains("GO_JAVA_BINDINGS_RESOLVED=true") })
                assertTrue(logs.any { it.contains("GO_NATIVE_LIBRARY_LOADED=false") })
                assertTrue(logs.any { it.contains("GO_ENGINE_INITIALIZED=false") })
                assertTrue(logs.any { it.contains("GO_PACKET_STACK_INITIALIZED=false") })
                assertTrue(logs.any { it.contains("GO_PACKET_FORWARDING_ACTIVE=false") })
            } finally {
                com.nextgenfix.netmergepro.vpn.engine.VpnLog.testSink = null
            }

            val status = adapter.status.value
            assertFalse(status.nativeLibraryLoaded)
            assertFalse(status.goEngineInitialized)
            assertFalse(status.packetStackInitialized)
            assertFalse(status.packetForwardingActive)
            assertTrue(status.fallbackToKotlin)
            assertEquals("Kotlin", status.activeBackendLabel)
            assertEquals(0, dupClosed.get())
            assertTrue("Original ParcelFileDescriptor must remain valid", original.fileDescriptor.valid())
        } finally {
            original.close()
            tempFile.delete()
        }
    }
}

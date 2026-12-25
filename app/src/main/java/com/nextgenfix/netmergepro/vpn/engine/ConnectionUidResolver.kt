package com.nextgenfix.netmergepro.vpn.engine

import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.os.Process
import android.system.OsConstants
import com.nextgenfix.netmergepro.model.AppAttributionState
import com.nextgenfix.netmergepro.networking.InstalledAppSource
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * Identity of the Android application that originated a TUN TCP/UDP connection.
 */
data class AppConnectionOwner(
    val uid: Int,
    val packageName: String,
    val appName: String? = null
)

/**
 * Resolves the owning app UID/package for a new IPv4 TCP/UDP flow.
 * Must return null honestly whenever the OS cannot attribute the connection.
 */
interface ConnectionUidResolver {
    fun resolveOwner(
        isTcp: Boolean,
        localIp: ByteArray,
        localPort: Int,
        remoteIp: ByteArray,
        remotePort: Int
    ): AppConnectionOwner?

    fun attributionState(): AppAttributionState = AppAttributionState.NOT_STARTED
    fun attributionNote(): String? = null
}

/**
 * Android API 29+ implementation using `ConnectivityManager.getConnectionOwnerUid()`.
 * Only works reliably when called by the active VpnService UID on supported Android builds.
 * Never fabricates app ownership if the OS throws [SecurityException] or returns [Process.INVALID_UID].
 */
class AndroidConnectionUidResolver(
    private val connectivityManager: ConnectivityManager,
    private val packageManager: PackageManager,
    private val appSource: InstalledAppSource? = null
) : ConnectionUidResolver {

    private val uidPackageCache = ConcurrentHashMap<Int, String>()
    private val packageLabelCache = ConcurrentHashMap<String, String>()
    private val state = AtomicReference(AppAttributionState.NOT_STARTED)
    private val note = AtomicReference<String?>(null)

    override fun resolveOwner(
        isTcp: Boolean,
        localIp: ByteArray,
        localPort: Int,
        remoteIp: ByteArray,
        remotePort: Int
    ): AppConnectionOwner? {
        val protocol = if (isTcp) OsConstants.IPPROTO_TCP else OsConstants.IPPROTO_UDP
        val uid = try {
            val local = InetSocketAddress(Ipv4Address.toInetAddress(localIp), localPort)
            val remote = InetSocketAddress(Ipv4Address.toInetAddress(remoteIp), remotePort)
            connectivityManager.getConnectionOwnerUid(protocol, local, remote)
        } catch (ex: SecurityException) {
            state.set(AppAttributionState.UNAVAILABLE)
            note.set("Android denied getConnectionOwnerUid(): ${ex.message ?: "SecurityException"}")
            return null
        } catch (ex: IllegalArgumentException) {
            if (state.get() == AppAttributionState.NOT_STARTED) {
                state.set(AppAttributionState.UNAVAILABLE)
                note.set("Invalid socket tuple for attribution: ${ex.message ?: "IllegalArgumentException"}")
            }
            return null
        } catch (ex: RuntimeException) {
            state.set(AppAttributionState.UNAVAILABLE)
            note.set("UID attribution unavailable on this device: ${ex.javaClass.simpleName}")
            return null
        }

        if (uid == Process.INVALID_UID || uid <= 0) {
            if (state.get() == AppAttributionState.NOT_STARTED) {
                state.set(AppAttributionState.UNAVAILABLE)
                note.set("Android returned INVALID_UID for connection owner lookup.")
            }
            return null
        }

        val pkg = uidPackageCache[uid] ?: run {
            val resolved = appSource?.resolvePackageForUid(uid) ?: try {
                packageManager.getPackagesForUid(uid)?.firstOrNull()
            } catch (_: RuntimeException) {
                null
            }
            if (resolved != null) uidPackageCache[uid] = resolved
            resolved
        } ?: return null

        val label = packageLabelCache[pkg] ?: run {
            val resolved = try {
                val info = packageManager.getApplicationInfo(pkg, 0)
                packageManager.getApplicationLabel(info)?.toString()?.ifBlank { pkg } ?: pkg
            } catch (_: RuntimeException) {
                pkg
            }
            packageLabelCache[pkg] = resolved
            resolved
        }

        state.set(AppAttributionState.AVAILABLE)
        note.set("Attributed via ConnectivityManager.getConnectionOwnerUid() (API 29+).")
        return AppConnectionOwner(uid = uid, packageName = pkg, appName = label)
    }

    override fun attributionState(): AppAttributionState = state.get()
    override fun attributionNote(): String? = note.get()
}

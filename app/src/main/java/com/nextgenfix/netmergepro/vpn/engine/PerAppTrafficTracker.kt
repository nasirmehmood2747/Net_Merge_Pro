package com.nextgenfix.netmergepro.vpn.engine

import com.nextgenfix.netmergepro.model.NetworkType
import com.nextgenfix.netmergepro.model.PerAppTrafficStats
import kotlin.math.max

/**
 * Thread-safe per-application traffic counter fed strictly by verified [AppConnectionOwner] lookups.
 * Unattributed traffic is counted separately in [unattributedBytes] and never assigned to an app.
 */
class PerAppTrafficTracker {
    private val lock = Any()
    private val records = linkedMapOf<String, MutableAppRecord>()
    private var unattributedBytes: Long = 0L

    private data class MutableAppRecord(
        val packageName: String,
        var appName: String?,
        var uid: Int,
        var bytesSent: Long = 0L,
        var bytesReceived: Long = 0L,
        var activeConnections: Int = 0,
        var successfulConnections: Long = 0L,
        var failedConnections: Long = 0L,
        var lastNetworkType: NetworkType? = null
    )

    fun onSessionOpened(owner: AppConnectionOwner?, networkType: NetworkType?) = synchronized(lock) {
        if (owner == null) return@synchronized
        val rec = getOrCreateLocked(owner)
        rec.activeConnections++
        if (networkType != null) rec.lastNetworkType = networkType
    }

    fun onSessionClosed(owner: AppConnectionOwner?) = synchronized(lock) {
        if (owner == null) return@synchronized
        val rec = records[owner.packageName] ?: return@synchronized
        rec.activeConnections = max(0, rec.activeConnections - 1)
    }

    fun recordConnectionEstablished(owner: AppConnectionOwner?, networkType: NetworkType?) = synchronized(lock) {
        if (owner == null) return@synchronized
        val rec = getOrCreateLocked(owner)
        rec.successfulConnections++
        if (networkType != null) rec.lastNetworkType = networkType
    }

    fun recordConnectionFailed(owner: AppConnectionOwner?) = synchronized(lock) {
        if (owner == null) return@synchronized
        val rec = getOrCreateLocked(owner)
        rec.failedConnections++
    }

    fun recordBytesSent(owner: AppConnectionOwner?, bytes: Int) {
        if (bytes <= 0) return
        synchronized(lock) {
            if (owner == null) {
                unattributedBytes += bytes.toLong()
                return@synchronized
            }
            val rec = getOrCreateLocked(owner)
            rec.bytesSent += bytes.toLong()
        }
    }

    fun recordBytesReceived(owner: AppConnectionOwner?, bytes: Int) {
        if (bytes <= 0) return
        synchronized(lock) {
            if (owner == null) {
                unattributedBytes += bytes.toLong()
                return@synchronized
            }
            val rec = getOrCreateLocked(owner)
            rec.bytesReceived += bytes.toLong()
        }
    }

    fun unattributedBytesSnapshot(): Long = synchronized(lock) { unattributedBytes }

    fun snapshot(): List<PerAppTrafficStats> = synchronized(lock) {
        records.values
            .map { rec ->
                PerAppTrafficStats(
                    packageName = rec.packageName,
                    appName = rec.appName,
                    uid = rec.uid,
                    bytesSent = rec.bytesSent,
                    bytesReceived = rec.bytesReceived,
                    activeConnections = rec.activeConnections,
                    successfulConnections = rec.successfulConnections,
                    failedConnections = rec.failedConnections,
                    lastNetworkType = rec.lastNetworkType
                )
            }
            .sortedByDescending { it.totalBytes }
    }

    fun reset() = synchronized(lock) {
        records.clear()
        unattributedBytes = 0L
    }

    private fun getOrCreateLocked(owner: AppConnectionOwner): MutableAppRecord {
        val existing = records[owner.packageName]
        if (existing != null) {
            existing.uid = owner.uid
            if (!owner.appName.isNullOrBlank()) existing.appName = owner.appName
            return existing
        }
        return MutableAppRecord(
            packageName = owner.packageName,
            appName = owner.appName,
            uid = owner.uid
        ).also { records[owner.packageName] = it }
    }
}

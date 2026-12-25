package com.nextgenfix.netmergepro.vpn.engine

import com.nextgenfix.netmergepro.model.NetworkHealthState
import com.nextgenfix.netmergepro.model.NetworkType
import com.nextgenfix.netmergepro.model.PerNetworkTrafficStats
import kotlin.math.max

/**
 * Thread-safe real per-network traffic accumulator keeping combined totals strictly equal
 * to the sum of per-network counters. Computes throughput from real sliding-window byte deltas
 * and computes utilization percentage honestly as share of total measured bytes (null if 0 B).
 */
class PerNetworkTrafficTracker(
    private val rateWindowMs: Long = DEFAULT_RATE_WINDOW_MS,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private val lock = Any()
    private val records = linkedMapOf<String, MutableNetworkRecord>()

    private data class ByteSample(val timestampMs: Long, val sentDelta: Long, val recvDelta: Long)

    private data class MutableNetworkRecord(
        val networkId: String,
        var networkType: NetworkType,
        var interfaceName: String? = null,
        var isValidated: Boolean = false,
        var isParticipating: Boolean = true,
        var healthState: NetworkHealthState = NetworkHealthState.HEALTHY,
        var healthReason: String? = null,
        var weight: Int = 50,
        var priority: Int = 1,
        var bytesSent: Long = 0L,
        var bytesReceived: Long = 0L,
        var activeTcpConnections: Int = 0,
        var activeUdpSessions: Int = 0,
        var successfulConnections: Long = 0L,
        var failedConnections: Long = 0L,
        var accumulatedConnectedMs: Long = 0L,
        var connectedSinceMs: Long? = null,
        val samples: ArrayDeque<ByteSample> = ArrayDeque()
    )

    private fun updateConnectedTimerLocked(rec: MutableNetworkRecord, isConnectedNow: Boolean, nowMs: Long) {
        val startedAt = rec.connectedSinceMs
        if (isConnectedNow) {
            if (startedAt == null) {
                rec.connectedSinceMs = nowMs
            } else if (nowMs > startedAt) {
                rec.accumulatedConnectedMs += (nowMs - startedAt)
                rec.connectedSinceMs = nowMs
            }
        } else {
            if (startedAt != null && nowMs > startedAt) {
                rec.accumulatedConnectedMs += (nowMs - startedAt)
            }
            rec.connectedSinceMs = null
        }
    }

    fun ensureNetwork(
        networkId: String,
        networkType: NetworkType,
        interfaceName: String? = null,
        isValidated: Boolean = false,
        isParticipating: Boolean = true,
        healthState: NetworkHealthState = NetworkHealthState.HEALTHY,
        healthReason: String? = null,
        weight: Int = 50,
        priority: Int = 1
    ) {
        val now = clockMs()
        synchronized(lock) {
            val rec = records.getOrPut(networkId) {
                MutableNetworkRecord(networkId = networkId, networkType = networkType)
            }
            rec.networkType = networkType
            rec.interfaceName = interfaceName ?: rec.interfaceName
            rec.isValidated = isValidated
            rec.isParticipating = isParticipating
            rec.healthState = healthState
            rec.healthReason = healthReason
            rec.weight = weight
            rec.priority = priority
            val active = isValidated && isParticipating && healthState != NetworkHealthState.UNHEALTHY
            updateConnectedTimerLocked(rec, active, now)
        }
    }

    fun recordBytesSent(networkId: String, networkType: NetworkType, bytes: Int) {
        if (bytes <= 0) return
        val now = clockMs()
        synchronized(lock) {
            val rec = records.getOrPut(networkId) {
                MutableNetworkRecord(networkId = networkId, networkType = networkType)
            }
            rec.networkType = networkType
            rec.bytesSent += bytes.toLong()
            rec.samples.addLast(ByteSample(now, sentDelta = bytes.toLong(), recvDelta = 0L))
            pruneSamplesLocked(rec, now)
        }
    }

    fun recordBytesReceived(networkId: String, networkType: NetworkType, bytes: Int) {
        if (bytes <= 0) return
        val now = clockMs()
        synchronized(lock) {
            val rec = records.getOrPut(networkId) {
                MutableNetworkRecord(networkId = networkId, networkType = networkType)
            }
            rec.networkType = networkType
            rec.bytesReceived += bytes.toLong()
            rec.samples.addLast(ByteSample(now, sentDelta = 0L, recvDelta = bytes.toLong()))
            pruneSamplesLocked(rec, now)
        }
    }

    fun onTcpSessionOpened(networkId: String, networkType: NetworkType) = synchronized(lock) {
        val rec = records.getOrPut(networkId) {
            MutableNetworkRecord(networkId = networkId, networkType = networkType)
        }
        rec.networkType = networkType
        rec.activeTcpConnections++
    }

    fun onTcpSessionClosed(networkId: String) = synchronized(lock) {
        val rec = records[networkId] ?: return@synchronized
        rec.activeTcpConnections = max(0, rec.activeTcpConnections - 1)
    }

    fun onUdpSessionOpened(networkId: String, networkType: NetworkType) = synchronized(lock) {
        val rec = records.getOrPut(networkId) {
            MutableNetworkRecord(networkId = networkId, networkType = networkType)
        }
        rec.networkType = networkType
        rec.activeUdpSessions++
    }

    fun onUdpSessionClosed(networkId: String) = synchronized(lock) {
        val rec = records[networkId] ?: return@synchronized
        rec.activeUdpSessions = max(0, rec.activeUdpSessions - 1)
    }

    fun recordConnectionSucceeded(networkId: String, networkType: NetworkType) = synchronized(lock) {
        val rec = records.getOrPut(networkId) {
            MutableNetworkRecord(networkId = networkId, networkType = networkType)
        }
        rec.networkType = networkType
        rec.successfulConnections++
    }

    fun recordConnectionFailed(networkId: String, networkType: NetworkType) = synchronized(lock) {
        val rec = records.getOrPut(networkId) {
            MutableNetworkRecord(networkId = networkId, networkType = networkType)
        }
        rec.networkType = networkType
        rec.failedConnections++
    }

    fun markNetworkDisconnected(networkId: String) {
        val now = clockMs()
        synchronized(lock) {
            val rec = records[networkId] ?: return
            updateConnectedTimerLocked(rec, false, now)
        }
    }

    fun clearActiveSessions() {
        val now = clockMs()
        synchronized(lock) {
            records.values.forEach {
                it.activeTcpConnections = 0
                it.activeUdpSessions = 0
                updateConnectedTimerLocked(it, false, now)
            }
        }
    }

    fun reset() = synchronized(lock) {
        records.clear()
    }

    fun snapshot(): List<PerNetworkTrafficStats> {
        val now = clockMs()
        return synchronized(lock) {
            val totalCombinedBytes = records.values.sumOf { it.bytesSent + it.bytesReceived }
            val windowSeconds = (rateWindowMs / 1000.0).coerceAtLeast(1.0)

            records.values.map { rec ->
                pruneSamplesLocked(rec, now)
                val sentWindow = rec.samples.sumOf { it.sentDelta }
                val recvWindow = rec.samples.sumOf { it.recvDelta }
                val uploadBps = ((sentWindow * 8.0) / windowSeconds).toLong()
                val downloadBps = ((recvWindow * 8.0) / windowSeconds).toLong()
                val netBytes = rec.bytesSent + rec.bytesReceived
                val utilization = if (totalCombinedBytes > 0L) {
                    (netBytes.toFloat() / totalCombinedBytes.toFloat()) * 100f
                } else {
                    null
                }
                val liveExtraMs = rec.connectedSinceMs?.let { start ->
                    (now - start).coerceAtLeast(0L)
                } ?: 0L
                val totalConnectedMs = rec.accumulatedConnectedMs + liveExtraMs
                PerNetworkTrafficStats(
                    networkId = rec.networkId,
                    networkType = rec.networkType,
                    interfaceName = rec.interfaceName,
                    isValidated = rec.isValidated,
                    isVpn = false,
                    isParticipating = rec.isParticipating,
                    healthState = rec.healthState,
                    healthReason = rec.healthReason,
                    weight = rec.weight,
                    priority = rec.priority,
                    bytesSent = rec.bytesSent,
                    bytesReceived = rec.bytesReceived,
                    activeTcpConnections = rec.activeTcpConnections,
                    activeUdpSessions = rec.activeUdpSessions,
                    successfulConnections = rec.successfulConnections,
                    failedConnections = rec.failedConnections,
                    uploadBps = uploadBps,
                    downloadBps = downloadBps,
                    utilizationPercentage = utilization,
                    connectedDurationMs = totalConnectedMs
                )
            }
        }
    }

    private fun pruneSamplesLocked(rec: MutableNetworkRecord, nowMs: Long) {
        val cutoff = nowMs - rateWindowMs
        while (rec.samples.isNotEmpty() && rec.samples.first().timestampMs < cutoff) {
            rec.samples.removeFirst()
        }
    }

    companion object {
        const val DEFAULT_RATE_WINDOW_MS = 2_000L
    }
}

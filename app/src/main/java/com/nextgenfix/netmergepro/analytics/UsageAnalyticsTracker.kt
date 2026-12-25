package com.nextgenfix.netmergepro.analytics

import com.nextgenfix.netmergepro.model.HourlyUsageBucket
import com.nextgenfix.netmergepro.model.NetworkHealthState
import com.nextgenfix.netmergepro.model.NetworkType
import com.nextgenfix.netmergepro.model.ReliabilityNetworkStats
import com.nextgenfix.netmergepro.model.SessionAnalyticsRecord
import com.nextgenfix.netmergepro.model.TrafficDataPoint
import com.nextgenfix.netmergepro.model.UsageAlertConfig
import com.nextgenfix.netmergepro.model.UsageAlertEvent
import com.nextgenfix.netmergepro.model.UsageAnalyticsSnapshot
import com.nextgenfix.netmergepro.model.VpnEngineMetrics
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId
import java.util.UUID

/**
 * Trigger emitted when a configured daily or monthly VPN-forwarded data threshold is crossed.
 */
data class AlertTriggerResult(
    val event: UsageAlertEvent,
    val shouldNotify: Boolean,
    val shouldAutoDisconnect: Boolean
)

/**
 * Thread-safe real-time analytics rollup tracker.
 *
 * Guarantees zero double-counting by strictly tracking per-network cumulative baselines
 * (`lastSentByNet`, `lastRecvByNet`, etc.) and adding ONLY positive incremental deltas
 * (`current - last`) into the active UTC hourly bucket and active session record.
 *
 * All reliability uptime percentages are calculated solely from measured monitoring intervals.
 */
class UsageAnalyticsTracker(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val zoneIdProvider: () -> ZoneId = { ZoneId.systemDefault() }
) {
    private val lock = Any()

    private val bucketsByKey = linkedMapOf<Pair<Long, NetworkType>, HourlyUsageBucket>()
    private val sessionsList = mutableListOf<SessionAnalyticsRecord>()
    private val reliabilityByType = mutableMapOf<NetworkType, ReliabilityNetworkStats>()
    private val alertHistoryList = mutableListOf<UsageAlertEvent>()
    private val firedAlertKeys = linkedSetOf<String>()
    private val throughputHistory = ArrayDeque<TrafficDataPoint>()

    // Incremental baselines (per session) to guarantee zero double-counting
    private val lastSentByNet = mutableMapOf<String, Long>()
    private val lastRecvByNet = mutableMapOf<String, Long>()
    private val lastConnMsByNet = mutableMapOf<String, Long>()
    private val lastOkByNet = mutableMapOf<String, Long>()
    private val lastFailByNet = mutableMapOf<String, Long>()
    private var lastDnsTimeouts: Long = 0L
    private val seenFailoverKeys = linkedSetOf<String>()
    private var lastReliabilitySampleMs: Long? = null
    private var lastSpeedSampleMs: Long = 0L
    private var sessionInterruptions: Long = 0L

    @Volatile
    private var retentionDays: Int = DEFAULT_RETENTION_DAYS

    private var activeSession: SessionAnalyticsRecord? = null

    fun setRetentionDays(days: Int) {
        val clamped = days.coerceIn(1, DEFAULT_RETENTION_DAYS)
        synchronized(lock) {
            retentionDays = clamped
            pruneAndEmitLocked()
        }
    }

    private val _snapshot = MutableStateFlow(UsageAnalyticsSnapshot())
    val snapshot: StateFlow<UsageAnalyticsSnapshot> = _snapshot.asStateFlow()

    private val _vpnThroughputHistory60s = MutableStateFlow<List<TrafficDataPoint>>(emptyList())
    val vpnThroughputHistory60s: StateFlow<List<TrafficDataPoint>> = _vpnThroughputHistory60s.asStateFlow()

    fun seed(persisted: UsageAnalyticsSnapshot) {
        synchronized(lock) {
            // Merge persisted buckets with any already-collected in-memory buckets without overwriting live deltas.
            persisted.hourlyBuckets.forEach { b ->
                val key = b.epochHourStartMs to b.networkType
                val existing = bucketsByKey[key]
                bucketsByKey[key] = if (existing == null) {
                    b
                } else {
                    existing.copy(
                        bytesSent = existing.bytesSent + b.bytesSent,
                        bytesReceived = existing.bytesReceived + b.bytesReceived,
                        connectedDurationMs = existing.connectedDurationMs + b.connectedDurationMs,
                        successfulConnections = existing.successfulConnections + b.successfulConnections,
                        failedConnections = existing.failedConnections + b.failedConnections,
                        dnsTimeouts = existing.dnsTimeouts + b.dnsTimeouts,
                        failoverEvents = existing.failoverEvents + b.failoverEvents,
                        speedSampleCount = existing.speedSampleCount + b.speedSampleCount,
                        maxDownloadBps = maxOf(existing.maxDownloadBps, b.maxDownloadBps),
                        maxUploadBps = maxOf(existing.maxUploadBps, b.maxUploadBps),
                        sumDownloadBps = existing.sumDownloadBps + b.sumDownloadBps,
                        sumUploadBps = existing.sumUploadBps + b.sumUploadBps
                    )
                }
            }
            val existingSessionIds = sessionsList.map { it.sessionId }.toSet()
            persisted.sessions.forEach { s ->
                if (s.sessionId !in existingSessionIds) sessionsList.add(s)
            }
            persisted.reliabilityByType.forEach { r ->
                val cur = reliabilityByType[r.networkType]
                reliabilityByType[r.networkType] = if (cur == null) {
                    r
                } else {
                    ReliabilityNetworkStats(
                        networkType = r.networkType,
                        measuredDurationMs = cur.measuredDurationMs + r.measuredDurationMs,
                        availableDurationMs = cur.availableDurationMs + r.availableDurationMs,
                        lossEvents = cur.lossEvents + r.lossEvents,
                        recoveryEvents = cur.recoveryEvents + r.recoveryEvents,
                        connectFailures = cur.connectFailures + r.connectFailures,
                        dnsTimeouts = cur.dnsTimeouts + r.dnsTimeouts,
                        failoverEvents = cur.failoverEvents + r.failoverEvents
                    )
                }
            }
            val existingAlertIds = alertHistoryList.map { it.id }.toSet()
            persisted.alertHistory.forEach { a ->
                if (a.id !in existingAlertIds) alertHistoryList.add(a)
            }
            firedAlertKeys.addAll(persisted.firedAlertKeys)
            sessionInterruptions += persisted.sessionInterruptions
            pruneAndEmitLocked()
        }
    }

    fun startSession(sessionId: String = UUID.randomUUID().toString()) {
        val now = clockMs()
        synchronized(lock) {
            lastSentByNet.clear()
            lastRecvByNet.clear()
            lastConnMsByNet.clear()
            lastOkByNet.clear()
            lastFailByNet.clear()
            lastDnsTimeouts = 0L
            seenFailoverKeys.clear()
            lastReliabilitySampleMs = now
            lastSpeedSampleMs = 0L
            throughputHistory.clear()
            _vpnThroughputHistory60s.value = emptyList()

            activeSession = SessionAnalyticsRecord(
                sessionId = sessionId,
                startedAtEpochMs = now,
                endedAtEpochMs = null,
                durationMs = 0L,
                endReason = "Active"
            )
            pruneAndEmitLocked()
        }
    }

    /**
     * Ingests a real [VpnEngineMetrics] snapshot, computing incremental per-network deltas
     * and rolling them into UTC hourly buckets, active session, reliability counters, and
     * the 60-second VPN-forwarded speed chart. Returns any newly triggered threshold alerts.
     */
    fun onMetricsSnapshot(
        metrics: VpnEngineMetrics,
        alertConfig: UsageAlertConfig = UsageAlertConfig(),
        availableNetworkTypes: Set<NetworkType>? = null
    ): List<AlertTriggerResult> {
        val now = clockMs()
        val hourStart = UsageAnalyticsSnapshot.floorToUtcHour(now)
        val triggeredAlerts = mutableListOf<AlertTriggerResult>()

        synchronized(lock) {
            // Update active session duration
            val session = activeSession
            var sessSentDelta = 0L
            var sessRecvDelta = 0L
            var sessWifiDelta = 0L
            var sessMobileDelta = 0L
            var sessEthernetDelta = 0L
            var sessOkDelta = 0L
            var sessFailDelta = 0L

            // 1. Per-network incremental deltas (strictly zero double-counting)
            metrics.perNetworkStats.forEach { stat ->
                val netId = stat.networkId
                val sentDelta = (stat.bytesSent - (lastSentByNet[netId] ?: 0L)).coerceAtLeast(0L)
                val recvDelta = (stat.bytesReceived - (lastRecvByNet[netId] ?: 0L)).coerceAtLeast(0L)
                val connMsDelta = (stat.connectedDurationMs - (lastConnMsByNet[netId] ?: 0L)).coerceAtLeast(0L)
                val okDelta = (stat.successfulConnections - (lastOkByNet[netId] ?: 0L)).coerceAtLeast(0L)
                val failDelta = (stat.failedConnections - (lastFailByNet[netId] ?: 0L)).coerceAtLeast(0L)

                lastSentByNet[netId] = maxOf(lastSentByNet[netId] ?: 0L, stat.bytesSent)
                lastRecvByNet[netId] = maxOf(lastRecvByNet[netId] ?: 0L, stat.bytesReceived)
                lastConnMsByNet[netId] = maxOf(lastConnMsByNet[netId] ?: 0L, stat.connectedDurationMs)
                lastOkByNet[netId] = maxOf(lastOkByNet[netId] ?: 0L, stat.successfulConnections)
                lastFailByNet[netId] = maxOf(lastFailByNet[netId] ?: 0L, stat.failedConnections)

                if (sentDelta > 0L || recvDelta > 0L || connMsDelta > 0L || okDelta > 0L || failDelta > 0L) {
                    val key = hourStart to stat.networkType
                    val cur = bucketsByKey[key] ?: HourlyUsageBucket(hourStart, stat.networkType)
                    bucketsByKey[key] = cur.copy(
                        bytesSent = cur.bytesSent + sentDelta,
                        bytesReceived = cur.bytesReceived + recvDelta,
                        connectedDurationMs = cur.connectedDurationMs + connMsDelta,
                        successfulConnections = cur.successfulConnections + okDelta,
                        failedConnections = cur.failedConnections + failDelta
                    )
                }

                if (failDelta > 0L) {
                    val r = reliabilityByType[stat.networkType] ?: ReliabilityNetworkStats(stat.networkType)
                    reliabilityByType[stat.networkType] = r.copy(connectFailures = r.connectFailures + failDelta)
                }

                val netBytesDelta = sentDelta + recvDelta
                sessSentDelta += sentDelta
                sessRecvDelta += recvDelta
                when (stat.networkType) {
                    NetworkType.WIFI -> sessWifiDelta += netBytesDelta
                    NetworkType.MOBILE -> sessMobileDelta += netBytesDelta
                    NetworkType.ETHERNET -> sessEthernetDelta += netBytesDelta
                }
                sessOkDelta += okDelta
                sessFailDelta += failDelta
            }

            // 2. DNS timeout delta attributed to current selected upstream network type (if known)
            val dnsDelta = (metrics.dnsTimeouts - lastDnsTimeouts).coerceAtLeast(0L)
            if (dnsDelta > 0L) {
                lastDnsTimeouts = metrics.dnsTimeouts
                val targetType = metrics.selectedUpstream?.networkType
                    ?: metrics.perNetworkStats.firstOrNull { it.isValidated }?.networkType
                    ?: NetworkType.WIFI
                val key = hourStart to targetType
                val cur = bucketsByKey[key] ?: HourlyUsageBucket(hourStart, targetType)
                bucketsByKey[key] = cur.copy(dnsTimeouts = cur.dnsTimeouts + dnsDelta)
                val r = reliabilityByType[targetType] ?: ReliabilityNetworkStats(targetType)
                reliabilityByType[targetType] = r.copy(dnsTimeouts = r.dnsTimeouts + dnsDelta)
            }

            // 3. Failover event delta (deduplicated by signature so newest-first order and ring-buffer wrap work cleanly)
            var failoverDelta = 0
            metrics.failoverEvents.forEach { ev ->
                val sig = "${ev.timestampEpochMs}:${ev.networkId}:${ev.fromState}->${ev.toState}:${ev.reason}"
                if (seenFailoverKeys.add(sig)) {
                    failoverDelta++
                    while (seenFailoverKeys.size > MAX_SEEN_FAILOVER_KEYS) {
                        val oldest = seenFailoverKeys.firstOrNull() ?: break
                        seenFailoverKeys.remove(oldest)
                    }
                    val key = hourStart to ev.networkType
                    val cur = bucketsByKey[key] ?: HourlyUsageBucket(hourStart, ev.networkType)
                    bucketsByKey[key] = cur.copy(failoverEvents = cur.failoverEvents + 1L)
                    val r = reliabilityByType[ev.networkType] ?: ReliabilityNetworkStats(ev.networkType)
                    val isRecovery = ev.toState == NetworkHealthState.HEALTHY && ev.fromState != NetworkHealthState.HEALTHY
                    reliabilityByType[ev.networkType] = r.copy(
                        failoverEvents = r.failoverEvents + 1L,
                        recoveryEvents = r.recoveryEvents + if (isRecovery) 1L else 0L
                    )
                }
            }

            // 4. Measured reliability monitoring interval (never fake 100% when unmeasured)
            val prevRelMs = lastReliabilitySampleMs
            if (prevRelMs != null && now > prevRelMs) {
                val intervalMs = (now - prevRelMs).coerceAtMost(MAX_RELIABILITY_STEP_MS)
                val activeTypes = availableNetworkTypes ?: metrics.perNetworkStats
                    .filter { it.isValidated && it.isParticipating && it.healthState != NetworkHealthState.UNHEALTHY }
                    .map { it.networkType }
                    .toSet()
                NetworkType.entries.forEach { type ->
                    val r = reliabilityByType[type] ?: ReliabilityNetworkStats(type)
                    reliabilityByType[type] = r.copy(
                        measuredDurationMs = r.measuredDurationMs + intervalMs,
                        availableDurationMs = r.availableDurationMs + if (type in activeTypes) intervalMs else 0L
                    )
                }
            }
            lastReliabilitySampleMs = now

            // 5. Real 60-second VPN-forwarded throughput sample (throttled to ~1s)
            val shouldSampleSpeed = lastSpeedSampleMs == 0L || (now - lastSpeedSampleMs) >= SPEED_SAMPLE_MIN_INTERVAL_MS
            if (shouldSampleSpeed) {
                lastSpeedSampleMs = now
                val totalDlBps = metrics.totalDownloadBps.coerceAtLeast(0L)
                val totalUlBps = metrics.totalUploadBps.coerceAtLeast(0L)
                throughputHistory.addLast(
                    TrafficDataPoint(
                        timestampEpochMs = now,
                        downloadBps = totalDlBps,
                        uploadBps = totalUlBps
                    )
                )
                val cutoff = now - SPEED_HISTORY_WINDOW_MS
                while (throughputHistory.isNotEmpty() && throughputHistory.first().timestampEpochMs < cutoff) {
                    throughputHistory.removeFirst()
                }
                _vpnThroughputHistory60s.value = throughputHistory.toList()

                // Roll real per-network speed samples into current UTC hour bucket
                metrics.perNetworkStats.forEach { stat ->
                    if (stat.downloadBps > 0L || stat.uploadBps > 0L) {
                        val key = hourStart to stat.networkType
                        val cur = bucketsByKey[key] ?: HourlyUsageBucket(hourStart, stat.networkType)
                        bucketsByKey[key] = cur.copy(
                            speedSampleCount = cur.speedSampleCount + 1L,
                            maxDownloadBps = maxOf(cur.maxDownloadBps, stat.downloadBps),
                            maxUploadBps = maxOf(cur.maxUploadBps, stat.uploadBps),
                            sumDownloadBps = cur.sumDownloadBps + stat.downloadBps,
                            sumUploadBps = cur.sumUploadBps + stat.uploadBps
                        )
                    }
                }
            }

            // 6. Update active session record
            if (session != null) {
                activeSession = session.copy(
                    durationMs = (now - session.startedAtEpochMs).coerceAtLeast(0L),
                    bytesSent = session.bytesSent + sessSentDelta,
                    bytesReceived = session.bytesReceived + sessRecvDelta,
                    wifiBytes = session.wifiBytes + sessWifiDelta,
                    mobileBytes = session.mobileBytes + sessMobileDelta,
                    ethernetBytes = session.ethernetBytes + sessEthernetDelta,
                    successfulConnections = session.successfulConnections + sessOkDelta,
                    failedConnections = session.failedConnections + sessFailDelta,
                    dnsTimeouts = session.dnsTimeouts + dnsDelta,
                    failoverCount = session.failoverCount + failoverDelta.toLong()
                )
            }

            // 7. Evaluate daily & monthly data limit alerts (deduplicated per period+threshold)
            triggeredAlerts.addAll(evaluateLimitsLocked(alertConfig, now))

            pruneAndEmitLocked()
        }

        return triggeredAlerts
    }

    fun recordNetworkLoss(networkType: NetworkType) {
        synchronized(lock) {
            val r = reliabilityByType[networkType] ?: ReliabilityNetworkStats(networkType)
            reliabilityByType[networkType] = r.copy(lossEvents = r.lossEvents + 1L)
            pruneAndEmitLocked()
        }
    }

    fun recordNetworkRecovery(networkType: NetworkType) {
        synchronized(lock) {
            val r = reliabilityByType[networkType] ?: ReliabilityNetworkStats(networkType)
            reliabilityByType[networkType] = r.copy(recoveryEvents = r.recoveryEvents + 1L)
            pruneAndEmitLocked()
        }
    }

    fun endSession(endReason: String = "User Stopped", isInterruption: Boolean = false) {
        val now = clockMs()
        synchronized(lock) {
            if (isInterruption) {
                sessionInterruptions++
            }
            val current = activeSession
            if (current != null) {
                val finished = current.copy(
                    endedAtEpochMs = now,
                    durationMs = (now - current.startedAtEpochMs).coerceAtLeast(0L),
                    interruptions = current.interruptions + if (isInterruption) 1L else 0L,
                    endReason = endReason
                )
                sessionsList.removeAll { it.sessionId == finished.sessionId }
                sessionsList.add(0, finished)
                activeSession = null
            }
            lastReliabilitySampleMs = null
            pruneAndEmitLocked()
        }
    }

    fun clearAllHistory() {
        synchronized(lock) {
            bucketsByKey.clear()
            sessionsList.clear()
            reliabilityByType.clear()
            alertHistoryList.clear()
            firedAlertKeys.clear()
            sessionInterruptions = 0L
            pruneAndEmitLocked()
        }
    }

    fun clearAlertHistory() {
        synchronized(lock) {
            alertHistoryList.clear()
            firedAlertKeys.clear()
            pruneAndEmitLocked()
        }
    }

    fun currentSnapshot(): UsageAnalyticsSnapshot = _snapshot.value

    private fun evaluateLimitsLocked(
        rawConfig: UsageAlertConfig,
        nowEpochMs: Long
    ): List<AlertTriggerResult> {
        val config = rawConfig.normalized()
        if (config.dailyLimitBytes == null && config.monthlyLimitBytes == null) return emptyList()

        val zone = zoneIdProvider()
        val today = Instant.ofEpochMilli(nowEpochMs).atZone(zone).toLocalDate()
        val month = YearMonth.from(today)
        val buckets = bucketsByKey.values.toList()
        val results = mutableListOf<AlertTriggerResult>()

        config.dailyLimitBytes?.let { limit ->
            val used = AnalyticsAggregator.todayUsageBytes(buckets, nowEpochMs, zone)
            val pct = ((used.toDouble() / limit.toDouble()) * 100.0).toInt()
            config.warningThresholdPercents.forEach { threshold ->
                if (pct >= threshold) {
                    val key = "daily:$today:$threshold"
                    if (firedAlertKeys.add(key)) {
                        val shouldDisconnect = config.autoDisconnectOnLimit && threshold >= 100
                        val action = when {
                            shouldDisconnect -> "Notified & auto-stopped VPN"
                            config.notificationsEnabled -> "Alert recorded & notified"
                            else -> "Alert recorded"
                        }
                        val event = UsageAlertEvent(
                            id = UUID.randomUUID().toString(),
                            timestampEpochMs = nowEpochMs,
                            scopeLabel = "Daily",
                            thresholdPercent = threshold,
                            usedBytes = used,
                            limitBytes = limit,
                            actionTaken = action
                        )
                        alertHistoryList.add(0, event)
                        results.add(
                            AlertTriggerResult(
                                event = event,
                                shouldNotify = config.notificationsEnabled,
                                shouldAutoDisconnect = shouldDisconnect
                            )
                        )
                    }
                }
            }
        }

        config.monthlyLimitBytes?.let { limit ->
            val used = AnalyticsAggregator.currentMonthUsageBytes(buckets, nowEpochMs, zone)
            val pct = ((used.toDouble() / limit.toDouble()) * 100.0).toInt()
            config.warningThresholdPercents.forEach { threshold ->
                if (pct >= threshold) {
                    val key = "monthly:$month:$threshold"
                    if (firedAlertKeys.add(key)) {
                        val shouldDisconnect = config.autoDisconnectOnLimit && threshold >= 100
                        val action = when {
                            shouldDisconnect -> "Notified & auto-stopped VPN"
                            config.notificationsEnabled -> "Alert recorded & notified"
                            else -> "Alert recorded"
                        }
                        val event = UsageAlertEvent(
                            id = UUID.randomUUID().toString(),
                            timestampEpochMs = nowEpochMs,
                            scopeLabel = "Monthly",
                            thresholdPercent = threshold,
                            usedBytes = used,
                            limitBytes = limit,
                            actionTaken = action
                        )
                        alertHistoryList.add(0, event)
                        results.add(
                            AlertTriggerResult(
                                event = event,
                                shouldNotify = config.notificationsEnabled,
                                shouldAutoDisconnect = shouldDisconnect
                            )
                        )
                    }
                }
            }
        }

        return results
    }

    private fun pruneAndEmitLocked() {
        val cutoffMs = clockMs() - retentionDays.toLong() * MS_PER_DAY
        bucketsByKey.keys.removeAll { it.first < cutoffMs }
        sessionsList.removeAll { (it.endedAtEpochMs ?: it.startedAtEpochMs) < cutoffMs }
        alertHistoryList.removeAll { it.timestampEpochMs < cutoffMs }

        val combinedSessions = buildList {
            activeSession?.let { add(it) }
            addAll(sessionsList)
        }
        val built = UsageAnalyticsSnapshot(
            hourlyBuckets = bucketsByKey.values.toList(),
            sessions = combinedSessions,
            reliabilityByType = NetworkType.entries.map { type ->
                reliabilityByType[type] ?: ReliabilityNetworkStats(type)
            },
            alertHistory = alertHistoryList.toList(),
            firedAlertKeys = firedAlertKeys.toSet(),
            sessionInterruptions = sessionInterruptions
        ).bounded()

        // Keep backing maps bounded too
        if (bucketsByKey.size > UsageAnalyticsSnapshot.MAX_HOURLY_BUCKETS) {
            val allowed = built.hourlyBuckets.map { it.epochHourStartMs to it.networkType }.toSet()
            bucketsByKey.keys.retainAll(allowed)
        }
        if (sessionsList.size > UsageAnalyticsSnapshot.MAX_SESSIONS) {
            val keep = sessionsList.sortedByDescending { it.startedAtEpochMs }.take(UsageAnalyticsSnapshot.MAX_SESSIONS)
            sessionsList.clear()
            sessionsList.addAll(keep)
        }
        if (alertHistoryList.size > UsageAnalyticsSnapshot.MAX_ALERT_EVENTS) {
            val keep = alertHistoryList.sortedByDescending { it.timestampEpochMs }.take(UsageAnalyticsSnapshot.MAX_ALERT_EVENTS)
            alertHistoryList.clear()
            alertHistoryList.addAll(keep)
        }
        if (firedAlertKeys.size > UsageAnalyticsSnapshot.MAX_FIRED_KEYS) {
            val keep = firedAlertKeys.toList().takeLast(UsageAnalyticsSnapshot.MAX_FIRED_KEYS)
            firedAlertKeys.clear()
            firedAlertKeys.addAll(keep)
        }

        _snapshot.value = built
    }

    companion object {
        const val SPEED_HISTORY_WINDOW_MS = 60_000L
        const val SPEED_SAMPLE_MIN_INTERVAL_MS = 1_000L
        const val MAX_RELIABILITY_STEP_MS = 30_000L
        const val DEFAULT_RETENTION_DAYS = 30
        private const val MAX_SEEN_FAILOVER_KEYS = 256
        private const val MS_PER_DAY = 86_400_000L
    }
}

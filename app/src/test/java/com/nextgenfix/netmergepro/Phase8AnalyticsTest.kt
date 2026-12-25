package com.nextgenfix.netmergepro

import com.nextgenfix.netmergepro.analytics.AnalyticsAggregator
import com.nextgenfix.netmergepro.analytics.CsvAnalyticsExporter
import com.nextgenfix.netmergepro.analytics.UsageAnalyticsTracker
import com.nextgenfix.netmergepro.model.AnalyticsCodec
import com.nextgenfix.netmergepro.model.AnalyticsGranularity
import com.nextgenfix.netmergepro.model.AnalyticsRange
import com.nextgenfix.netmergepro.model.FailoverEvent
import com.nextgenfix.netmergepro.model.HourlyUsageBucket
import com.nextgenfix.netmergepro.model.NetworkHealthState
import com.nextgenfix.netmergepro.model.NetworkType
import com.nextgenfix.netmergepro.model.PerNetworkTrafficStats
import com.nextgenfix.netmergepro.model.ReliabilityNetworkStats
import com.nextgenfix.netmergepro.model.SessionAnalyticsRecord
import com.nextgenfix.netmergepro.model.UsageAlertConfig
import com.nextgenfix.netmergepro.model.UsageAlertConfigCodec
import com.nextgenfix.netmergepro.model.UsageAlertEvent
import com.nextgenfix.netmergepro.model.UsageAnalyticsSnapshot
import com.nextgenfix.netmergepro.model.VpnEngineMetrics
import com.nextgenfix.netmergepro.vpn.engine.PerNetworkTrafficTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class Phase8AnalyticsTest {

    @Test
    fun perNetworkTracker_measuresBytesRatesShareAndConnectedDuration() {
        var nowMs = 1_700_000_000_000L
        val tracker = PerNetworkTrafficTracker(rateWindowMs = 2_000L, clockMs = { nowMs })

        // Wi-Fi connects and participates
        tracker.ensureNetwork("net_wifi", NetworkType.WIFI, isValidated = true, isParticipating = true)
        tracker.ensureNetwork("net_cell", NetworkType.MOBILE, isValidated = true, isParticipating = true)

        nowMs += 500L
        tracker.recordBytesSent("net_wifi", NetworkType.WIFI, 1_000)
        tracker.recordBytesReceived("net_wifi", NetworkType.WIFI, 3_000)
        tracker.recordConnectionSucceeded("net_wifi", NetworkType.WIFI)

        tracker.recordBytesSent("net_cell", NetworkType.MOBILE, 1_000)
        tracker.recordBytesReceived("net_cell", NetworkType.MOBILE, 1_000)
        tracker.recordConnectionFailed("net_cell", NetworkType.MOBILE)

        // Advance another 1s, then mark cellular disconnected
        nowMs += 1_000L
        tracker.markNetworkDisconnected("net_cell")

        // Advance 2s more: Wi-Fi keeps counting duration; Cellular stops; rate window expires older samples
        nowMs += 2_000L
        val snap = tracker.snapshot()
        val wifi = snap.first { it.networkId == "net_wifi" }
        val cell = snap.first { it.networkId == "net_cell" }

        assertEquals(1_000L, wifi.bytesSent)
        assertEquals(3_000L, wifi.bytesReceived)
        assertEquals(1_000L, cell.bytesSent)
        assertEquals(1_000L, cell.bytesReceived)
        assertEquals(1L, wifi.successfulConnections)
        assertEquals(1L, cell.failedConnections)
        assertEquals(3_500L, wifi.connectedDurationMs)
        assertEquals(1_500L, cell.connectedDurationMs)

        // Shares sum to 100% (4000 / 6000 and 2000 / 6000)
        assertEquals(66.67f, wifi.utilizationPercentage ?: 0f, 0.1f)
        assertEquals(33.33f, cell.utilizationPercentage ?: 0f, 0.1f)

        // Rate window (2s) expired since 2000ms elapsed after samples? Check exact cutoff: 3500 - 2000 = 1500 > 500
        assertEquals(0L, wifi.downloadBps)
        assertEquals(0L, wifi.uploadBps)

        // Fresh 500 bytes/2s = 2000 bps
        tracker.recordBytesReceived("net_wifi", NetworkType.WIFI, 500)
        val freshWifi = tracker.snapshot().first { it.networkId == "net_wifi" }
        assertEquals(2_000L, freshWifi.downloadBps)
    }

    @Test
    fun analyticsTracker_usesIncrementalDeltasAndNeverDoubleCounts() {
        var nowMs = ZonedDateTime.of(2026, 12, 24, 10, 15, 0, 0, ZoneId.of("UTC")).toInstant().toEpochMilli()
        val tracker = UsageAnalyticsTracker(clockMs = { nowMs }, zoneIdProvider = { ZoneId.of("UTC") })
        tracker.startSession("sess_1")

        // First cumulative metrics emission
        val m1 = VpnEngineMetrics(
            isRunning = true,
            dnsTimeouts = 1L,
            totalDownloadBps = 40_000L,
            totalUploadBps = 10_000L,
            perNetworkStats = listOf(
                PerNetworkTrafficStats(
                    networkId = "wifi1",
                    networkType = NetworkType.WIFI,
                    isValidated = true,
                    bytesSent = 500L,
                    bytesReceived = 1_500L,
                    successfulConnections = 2L,
                    failedConnections = 0L,
                    uploadBps = 10_000L,
                    downloadBps = 40_000L,
                    connectedDurationMs = 5_000L
                )
            )
        )
        tracker.onMetricsSnapshot(m1, availableNetworkTypes = setOf(NetworkType.WIFI))

        // Repeat IDENTICAL cumulative snapshot (must add ZERO duplicate bytes!)
        nowMs += 2_000L
        tracker.onMetricsSnapshot(m1, availableNetworkTypes = setOf(NetworkType.WIFI))

        // Third snapshot adds +300 sent, +700 recv on Wi-Fi and introduces Ethernet
        nowMs += 2_000L
        val m3 = m1.copy(
            dnsTimeouts = 3L,
            failoverEvents = listOf(
                FailoverEvent(nowMs, "wifi1", NetworkType.WIFI, NetworkHealthState.HEALTHY, NetworkHealthState.DEGRADED, "timeout")
            ),
            perNetworkStats = listOf(
                m1.perNetworkStats[0].copy(
                    bytesSent = 800L,
                    bytesReceived = 2_200L,
                    successfulConnections = 4L,
                    connectedDurationMs = 9_000L
                ),
                PerNetworkTrafficStats(
                    networkId = "eth1",
                    networkType = NetworkType.ETHERNET,
                    isValidated = true,
                    bytesSent = 200L,
                    bytesReceived = 800L,
                    successfulConnections = 1L,
                    connectedDurationMs = 2_000L
                )
            )
        )
        tracker.onMetricsSnapshot(m3, availableNetworkTypes = setOf(NetworkType.WIFI, NetworkType.ETHERNET))
        tracker.endSession(endReason = "User Stopped", isInterruption = false)

        val snap = tracker.currentSnapshot()
        val wifiBucket = snap.hourlyBuckets.first { it.networkType == NetworkType.WIFI }
        val ethBucket = snap.hourlyBuckets.first { it.networkType == NetworkType.ETHERNET }

        assertEquals(800L, wifiBucket.bytesSent)
        assertEquals(2_200L, wifiBucket.bytesReceived)
        assertEquals(4L, wifiBucket.successfulConnections)
        assertEquals(9_000L, wifiBucket.connectedDurationMs)
        assertEquals(3L, wifiBucket.dnsTimeouts)
        assertEquals(1L, wifiBucket.failoverEvents)

        assertEquals(200L, ethBucket.bytesSent)
        assertEquals(800L, ethBucket.bytesReceived)
        assertEquals(1L, ethBucket.successfulConnections)

        val sess = snap.sessions.first { it.sessionId == "sess_1" }
        assertEquals(1_000L, sess.bytesSent)
        assertEquals(3_000L, sess.bytesReceived)
        assertEquals(3_000L, sess.wifiBytes)
        assertEquals(0L, sess.mobileBytes)
        assertEquals(1_000L, sess.ethernetBytes)
        assertEquals(3L, sess.dnsTimeouts)
        assertEquals(1L, sess.failoverCount)
        assertEquals("User Stopped", sess.endReason)
        assertEquals(4_000L, sess.durationMs)
    }

    @Test
    fun analyticsCodec_andAlertConfigCodec_roundTripAndResilience() {
        val hour = UsageAnalyticsSnapshot.floorToUtcHour(1_735_000_000_000L)
        val original = UsageAnalyticsSnapshot(
            hourlyBuckets = listOf(
                HourlyUsageBucket(
                    epochHourStartMs = hour,
                    networkType = NetworkType.WIFI,
                    bytesSent = 1_234L,
                    bytesReceived = 5_678L,
                    connectedDurationMs = 60_000L,
                    successfulConnections = 12L,
                    failedConnections = 1L,
                    dnsTimeouts = 2L,
                    failoverEvents = 1L,
                    speedSampleCount = 5L,
                    maxDownloadBps = 200_000L,
                    maxUploadBps = 50_000L,
                    sumDownloadBps = 500_000L,
                    sumUploadBps = 125_000L
                )
            ),
            sessions = listOf(
                SessionAnalyticsRecord(
                    sessionId = "s-1\twith\ttab",
                    startedAtEpochMs = hour,
                    endedAtEpochMs = hour + 60_000L,
                    durationMs = 60_000L,
                    bytesSent = 1_234L,
                    bytesReceived = 5_678L,
                    wifiBytes = 6_912L,
                    endReason = "User Stopped, Clean"
                )
            ),
            reliabilityByType = listOf(
                ReliabilityNetworkStats(NetworkType.WIFI, measuredDurationMs = 10_000L, availableDurationMs = 9_000L, lossEvents = 1L, recoveryEvents = 1L)
            ),
            alertHistory = listOf(
                UsageAlertEvent("a1", hour, "Daily", 90, 900L, 1000L, "Alert recorded")
            ),
            firedAlertKeys = setOf("daily:2026-12-24:90"),
            sessionInterruptions = 2L
        )

        val encoded = AnalyticsCodec.encode(original) + "\nGARBAGE_LINE\t123\nH\tBAD\tTYPE"
        val decoded = AnalyticsCodec.decode(encoded)

        assertEquals(1, decoded.hourlyBuckets.size)
        assertEquals(original.hourlyBuckets[0], decoded.hourlyBuckets[0])
        assertEquals(1, decoded.sessions.size)
        assertEquals("s-1\twith\ttab", decoded.sessions[0].sessionId)
        assertEquals("User Stopped, Clean", decoded.sessions[0].endReason)
        assertEquals(90.0f, decoded.reliabilityByType.first { it.networkType == NetworkType.WIFI }.uptimePercent ?: 0f, 0.01f)
        assertEquals(setOf("daily:2026-12-24:90"), decoded.firedAlertKeys)
        assertEquals(2L, decoded.sessionInterruptions)

        // Alert config defaults autoDisconnectOnLimit = false
        val defaultCfg = UsageAlertConfig()
        assertFalse(defaultCfg.autoDisconnectOnLimit)
        val cfg = UsageAlertConfig(
            dailyLimitBytes = 2_000_000_000L,
            monthlyLimitBytes = 50_000_000_000L,
            warningThresholdPercents = listOf(75, 90, 100),
            notificationsEnabled = true,
            autoDisconnectOnLimit = false
        )
        assertEquals(cfg, UsageAlertConfigCodec.decode(UsageAlertConfigCodec.encode(cfg)))
    }

    @Test
    fun analyticsCodec_enforcesBoundedCaps() {
        val startHour = UsageAnalyticsSnapshot.floorToUtcHour(1_700_000_000_000L)
        val manyBuckets = (0 until 800).map { i ->
            HourlyUsageBucket(startHour + i * UsageAnalyticsSnapshot.HOUR_MS, NetworkType.WIFI, bytesSent = i.toLong())
        }
        val manySessions = (0 until 150).map { i ->
            SessionAnalyticsRecord("s$i", startedAtEpochMs = startHour + i * 1_000L)
        }
        val decoded = AnalyticsCodec.decode(
            AnalyticsCodec.encode(UsageAnalyticsSnapshot(hourlyBuckets = manyBuckets, sessions = manySessions))
        )
        assertEquals(UsageAnalyticsSnapshot.MAX_HOURLY_BUCKETS, decoded.hourlyBuckets.size)
        assertEquals(UsageAnalyticsSnapshot.MAX_SESSIONS, decoded.sessions.size)
    }

    @Test
    fun timezoneAggregation_respectsLocalMidnightBoundaries() {
        // 2026-12-24T02:00:00Z is:
        //  - Dec 24 in UTC
        //  - Dec 23 18:00 in America/Los_Angeles (UTC-8)
        //  - Dec 24 07:00 in Asia/Karachi (UTC+5)
        val ts = Instant.parse("2026-12-24T02:00:00Z").toEpochMilli()
        val bucket = HourlyUsageBucket(ts, NetworkType.WIFI, bytesSent = 100L, bytesReceived = 400L)

        val utcDaily = AnalyticsAggregator.aggregate(listOf(bucket), AnalyticsGranularity.DAILY, ZoneId.of("UTC"))
        val laDaily = AnalyticsAggregator.aggregate(listOf(bucket), AnalyticsGranularity.DAILY, ZoneId.of("America/Los_Angeles"))
        val pkDaily = AnalyticsAggregator.aggregate(listOf(bucket), AnalyticsGranularity.DAILY, ZoneId.of("Asia/Karachi"))

        assertEquals("D_2026-12-24", utcDaily.single().key)
        assertEquals("D_2026-12-23", laDaily.single().key)
        assertEquals("D_2026-12-24", pkDaily.single().key)

        // Custom date filter respects local date
        val laMatch = AnalyticsAggregator.filterBuckets(
            listOf(bucket),
            AnalyticsRange.CUSTOM,
            nowEpochMs = ts,
            zoneId = ZoneId.of("America/Los_Angeles"),
            customStartDate = LocalDate.of(2026, 12, 23),
            customEndDate = LocalDate.of(2026, 12, 23)
        )
        assertEquals(1, laMatch.size)

        val laMiss = AnalyticsAggregator.filterBuckets(
            listOf(bucket),
            AnalyticsRange.CUSTOM,
            nowEpochMs = ts,
            zoneId = ZoneId.of("America/Los_Angeles"),
            customStartDate = LocalDate.of(2026, 12, 24),
            customEndDate = LocalDate.of(2026, 12, 24)
        )
        assertEquals(0, laMiss.size)

        // Monthly / weekly grouping
        val monthly = AnalyticsAggregator.aggregate(listOf(bucket), AnalyticsGranularity.MONTHLY, ZoneId.of("UTC"))
        assertEquals("M_2026-12", monthly.single().key)
        val weekly = AnalyticsAggregator.aggregate(listOf(bucket), AnalyticsGranularity.WEEKLY, ZoneId.of("UTC"))
        assertEquals(1, weekly.size)
        assertTrue(weekly.single().label.startsWith("W"))
    }

    @Test
    fun usageLimits_deduplicateThresholdsAndRespectAutoDisconnectDefault() {
        var nowMs = Instant.parse("2026-12-24T12:00:00Z").toEpochMilli()
        val tracker = UsageAnalyticsTracker(clockMs = { nowMs }, zoneIdProvider = { ZoneId.of("UTC") })
        tracker.startSession("limit_test")

        val cfg = UsageAlertConfig(
            dailyLimitBytes = 1_000L,
            monthlyLimitBytes = 10_000L,
            warningThresholdPercents = listOf(75, 90, 100),
            notificationsEnabled = true,
            autoDisconnectOnLimit = false
        )

        // Reach 80% -> triggers 75% ONLY, no auto-disconnect
        val t1 = tracker.onMetricsSnapshot(
            VpnEngineMetrics(
                isRunning = true,
                perNetworkStats = listOf(PerNetworkTrafficStats("w1", NetworkType.WIFI, bytesSent = 300L, bytesReceived = 500L))
            ),
            alertConfig = cfg
        )
        assertEquals(1, t1.size)
        assertEquals(75, t1[0].event.thresholdPercent)
        assertTrue(t1[0].shouldNotify)
        assertFalse(t1[0].shouldAutoDisconnect)

        // Still 80% -> must NOT duplicate 75% alert
        nowMs += 1_000L
        val t2 = tracker.onMetricsSnapshot(
            VpnEngineMetrics(
                isRunning = true,
                perNetworkStats = listOf(PerNetworkTrafficStats("w1", NetworkType.WIFI, bytesSent = 300L, bytesReceived = 500L))
            ),
            alertConfig = cfg
        )
        assertTrue(t2.isEmpty())

        // Cross 100% with autoDisconnect=false -> fires 90% and 100%, autoDisconnect stays false
        nowMs += 1_000L
        val t3 = tracker.onMetricsSnapshot(
            VpnEngineMetrics(
                isRunning = true,
                perNetworkStats = listOf(PerNetworkTrafficStats("w1", NetworkType.WIFI, bytesSent = 500L, bytesReceived = 600L))
            ),
            alertConfig = cfg
        )
        assertEquals(listOf(90, 100), t3.map { it.event.thresholdPercent })
        assertTrue(t3.none { it.shouldAutoDisconnect })

        // Cross monthly limit with autoDisconnect=true -> triggers autoDisconnect at 100%
        val monthlyCfg = cfg.copy(autoDisconnectOnLimit = true)
        nowMs += 1_000L
        val t4 = tracker.onMetricsSnapshot(
            VpnEngineMetrics(
                isRunning = true,
                perNetworkStats = listOf(PerNetworkTrafficStats("w1", NetworkType.WIFI, bytesSent = 5_000L, bytesReceived = 6_000L))
            ),
            alertConfig = monthlyCfg
        )
        assertTrue(t4.any { it.event.scopeLabel == "Monthly" && it.event.thresholdPercent == 100 && it.shouldAutoDisconnect })
    }

    @Test
    fun reliabilityUptime_returnsNullWhenUnmeasuredAndTracksRealEvents() {
        val unmeasured = ReliabilityNetworkStats(NetworkType.ETHERNET)
        assertNull(unmeasured.uptimePercent)

        var nowMs = 1_700_000_000_000L
        val tracker = UsageAnalyticsTracker(clockMs = { nowMs })
        tracker.startSession("rel_s1")

        // 10s with Wi-Fi available, then 10s with Wi-Fi unavailable -> 50.0% uptime
        nowMs += 10_000L
        tracker.onMetricsSnapshot(VpnEngineMetrics(isRunning = true), availableNetworkTypes = setOf(NetworkType.WIFI))
        tracker.recordNetworkLoss(NetworkType.WIFI)
        nowMs += 10_000L
        tracker.onMetricsSnapshot(VpnEngineMetrics(isRunning = true), availableNetworkTypes = emptySet())
        tracker.recordNetworkRecovery(NetworkType.WIFI)
        tracker.endSession(endReason = "TUN Error", isInterruption = true)

        val snap = tracker.currentSnapshot()
        val wifiRel = snap.reliabilityByType.first { it.networkType == NetworkType.WIFI }
        assertEquals(20_000L, wifiRel.measuredDurationMs)
        assertEquals(10_000L, wifiRel.availableDurationMs)
        assertEquals(50.0f, wifiRel.uptimePercent ?: -1f, 0.01f)
        assertEquals(1L, wifiRel.lossEvents)
        assertEquals(1L, wifiRel.recoveryEvents)
        assertEquals(1L, snap.sessionInterruptions)
    }

    @Test
    fun csvExporter_rendersLocalTimezoneAndEscapesSpecialChars() {
        val ts = Instant.parse("2026-12-24T10:00:00Z").toEpochMilli()
        val snap = UsageAnalyticsSnapshot(
            hourlyBuckets = listOf(
                HourlyUsageBucket(ts, NetworkType.MOBILE, bytesSent = 111L, bytesReceived = 222L, connectedDurationMs = 12_000L, successfulConnections = 3L, failedConnections = 1L, dnsTimeouts = 2L, failoverEvents = 1L)
            ),
            sessions = listOf(
                SessionAnalyticsRecord("s1", ts, ts + 5_000L, 5_000L, bytesSent = 111L, bytesReceived = 222L, endReason = "Stop, \"manual\"")
            )
        )
        val csv = CsvAnalyticsExporter.exportSnapshotCsv(snap, ZoneId.of("UTC"))
        assertTrue(csv.startsWith(CsvAnalyticsExporter.HOURLY_HEADER))
        assertTrue(csv.contains("2026-12-24 10:00:00 UTC,HourlyBucket,MOBILE,111,222,12,3,1,2,1"))
        assertTrue(csv.contains("\"Session(Stop, \"\"manual\"\")\""))
        assertEquals("\"a,b\"", CsvAnalyticsExporter.escapeCsv("a,b"))
        assertEquals("plain", CsvAnalyticsExporter.escapeCsv("plain"))
    }

    @Test
    fun concurrentUpdates_areThreadSafeWithoutLostIncrements() {
        val tracker = PerNetworkTrafficTracker()
        val threads = 8
        val iterationsPerThread = 500
        val pool = Executors.newFixedThreadPool(threads)
        val latch = CountDownLatch(threads)

        repeat(threads) { idx ->
            pool.execute {
                try {
                    repeat(iterationsPerThread) {
                        val type = if (idx % 2 == 0) NetworkType.WIFI else NetworkType.MOBILE
                        val netId = if (idx % 2 == 0) "w_conc" else "m_conc"
                        tracker.recordBytesSent(netId, type, 10)
                        tracker.recordBytesReceived(netId, type, 20)
                    }
                } finally {
                    latch.countDown()
                }
            }
        }

        assertTrue(latch.await(10, TimeUnit.SECONDS))
        pool.shutdown()

        val snap = tracker.snapshot()
        assertEquals((threads * iterationsPerThread * 10).toLong(), snap.sumOf { it.bytesSent })
        assertEquals((threads * iterationsPerThread * 20).toLong(), snap.sumOf { it.bytesReceived })
        assertNotNull(snap.firstOrNull()?.utilizationPercentage)
    }
}

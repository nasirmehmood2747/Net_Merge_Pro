package com.nextgenfix.netmergepro

import com.nextgenfix.netmergepro.model.DataWarningThreshold
import com.nextgenfix.netmergepro.model.LoadBalancingMode
import com.nextgenfix.netmergepro.model.MonitoringInterval
import com.nextgenfix.netmergepro.model.NetworkType
import com.nextgenfix.netmergepro.model.ThemeMode
import com.nextgenfix.netmergepro.ui.components.MetricFormatter
import org.junit.Assert.assertEquals
import org.junit.Test

class NetMergeUnitTest {

    @Test
    fun metricFormatter_handlesUnavailableValues() {
        assertEquals("--.- Mbps", MetricFormatter.formatSpeedMbps(null, "--.- Mbps"))
        assertEquals("-- MB", MetricFormatter.formatBytes(null, "-- MB"))
    }

    @Test
    fun metricFormatter_formatsThroughputBytesAndDuration() {
        assertEquals("12.5 Mbps", MetricFormatter.formatSpeedMbps(12_500_000L, "--.- Mbps"))
        assertEquals("2.0 MB", MetricFormatter.formatBytes(2_097_152L, "-- MB"))
        assertEquals("01:02:03", MetricFormatter.formatDuration(3723L))
    }

    @Test
    fun preferenceEnums_fallbackSafely() {
        assertEquals(ThemeMode.DARK, ThemeMode.fromKey("unknown"))
        assertEquals(LoadBalancingMode.SMART, LoadBalancingMode.fromKey("invalid"))
        assertEquals(NetworkType.WIFI, NetworkType.fromKey(null))
        assertEquals(MonitoringInterval.SEC_1, MonitoringInterval.fromMillis(999L))
        assertEquals(DataWarningThreshold.OFF, DataWarningThreshold.fromGb(-1))
    }
}

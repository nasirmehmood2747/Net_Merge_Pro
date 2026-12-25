package com.nextgenfix.netmergepro.ui.statistics

import android.graphics.drawable.Drawable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.nextgenfix.netmergepro.analytics.AggregatedUsagePoint
import com.nextgenfix.netmergepro.analytics.AnalyticsAggregator
import com.nextgenfix.netmergepro.analytics.CsvAnalyticsExporter
import com.nextgenfix.netmergepro.analytics.HistoricalNetworkShare
import com.nextgenfix.netmergepro.data.repository.NetworkRepository
import com.nextgenfix.netmergepro.data.repository.PreferencesRepository
import com.nextgenfix.netmergepro.model.AnalyticsGranularity
import com.nextgenfix.netmergepro.model.AnalyticsRange
import com.nextgenfix.netmergepro.model.AnalyticsTab
import com.nextgenfix.netmergepro.model.LoadBalancingMode
import com.nextgenfix.netmergepro.model.MonitoringInterval
import com.nextgenfix.netmergepro.model.NetworkInterfaceStatus
import com.nextgenfix.netmergepro.model.NetworkType
import com.nextgenfix.netmergepro.model.ReliabilityNetworkStats
import com.nextgenfix.netmergepro.model.SchedulingMode
import com.nextgenfix.netmergepro.model.TrafficDataPoint
import com.nextgenfix.netmergepro.model.TrafficSummary
import com.nextgenfix.netmergepro.model.UpstreamDiagnosticReport
import com.nextgenfix.netmergepro.model.UsageAlertConfig
import com.nextgenfix.netmergepro.model.UsageAnalyticsSnapshot
import com.nextgenfix.netmergepro.model.VpnEngineMetrics
import com.nextgenfix.netmergepro.model.VpnStatus
import com.nextgenfix.netmergepro.networking.InstalledAppSource
import com.nextgenfix.netmergepro.service.VpnManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.ZoneId

data class StatisticsFilterState(
    val selectedTab: AnalyticsTab = AnalyticsTab.LIVE,
    val selectedRange: AnalyticsRange = AnalyticsRange.DAYS_7,
    val granularity: AnalyticsGranularity = AnalyticsGranularity.DAILY,
    val customStartDate: LocalDate = LocalDate.now().minusDays(6),
    val customEndDate: LocalDate = LocalDate.now(),
    val statusBanner: String? = null
)

data class StatisticsUiState(
    val selectedTab: AnalyticsTab = AnalyticsTab.LIVE,
    val selectedRange: AnalyticsRange = AnalyticsRange.DAYS_7,
    val granularity: AnalyticsGranularity = AnalyticsGranularity.DAILY,
    val customStartDate: LocalDate = LocalDate.now().minusDays(6),
    val customEndDate: LocalDate = LocalDate.now(),
    val zoneIdLabel: String = ZoneId.systemDefault().id,
    val trafficSummary: TrafficSummary = TrafficSummary(),
    val interfaces: List<NetworkInterfaceStatus> = NetworkType.entries.map {
        NetworkInterfaceStatus(type = it)
    },
    val vpnThroughputHistory60s: List<TrafficDataPoint> = emptyList(),
    val vpnStatus: VpnStatus = VpnStatus.DISCONNECTED,
    val vpnConnectedSinceEpochMs: Long? = null,
    val vpnEngineMetrics: VpnEngineMetrics = VpnEngineMetrics(),
    val diagnosticReport: UpstreamDiagnosticReport = UpstreamDiagnosticReport(),
    val configuredMode: LoadBalancingMode = LoadBalancingMode.SMART,
    val schedulingMode: SchedulingMode = SchedulingMode.BALANCED,
    val monitoringInterval: MonitoringInterval = MonitoringInterval.SEC_1,
    val analyticsSnapshot: UsageAnalyticsSnapshot = UsageAnalyticsSnapshot(),
    val aggregatedPoints: List<AggregatedUsagePoint> = emptyList(),
    val networkShares: List<HistoricalNetworkShare> = emptyList(),
    val reliabilityByType: List<ReliabilityNetworkStats> = NetworkType.entries.map { ReliabilityNetworkStats(it) },
    val rangeTotalBytes: Long = 0L,
    val rangePeakDownloadBps: Long = 0L,
    val rangePeakUploadBps: Long = 0L,
    val todayUsageBytes: Long = 0L,
    val monthUsageBytes: Long = 0L,
    val usageAlertConfig: UsageAlertConfig = UsageAlertConfig(),
    val statusBanner: String? = null
)

class StatisticsViewModel(
    private val networkRepository: NetworkRepository,
    private val preferencesRepository: PreferencesRepository,
    private val vpnManager: VpnManager? = null,
    private val installedAppSource: InstalledAppSource? = null,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val zoneIdProvider: () -> ZoneId = { ZoneId.systemDefault() }
) : ViewModel() {

    private val filterState = MutableStateFlow(StatisticsFilterState())

    private val liveAnalyticsFlow = vpnManager?.liveAnalyticsSnapshot
        ?: MutableStateFlow<UsageAnalyticsSnapshot?>(null)
    private val vpnHistoryFlow = vpnManager?.vpnThroughputHistory60s
        ?: MutableStateFlow(emptyList())

    private val coreDataFlow = combine(
        networkRepository.trafficSummary,
        networkRepository.networkInterfaces,
        vpnHistoryFlow,
        networkRepository.vpnState,
        networkRepository.vpnEngineMetrics
    ) { summary, interfaces, vpnHist, vpnState, engineMetrics ->
        CoreStats(summary, interfaces, vpnHist, vpnState.status, vpnState.connectedSinceEpochMs, engineMetrics)
    }

    private val persistedFlow = combine(
        networkRepository.diagnosticReport,
        preferencesRepository.preferences,
        preferencesRepository.analyticsSnapshot,
        liveAnalyticsFlow,
        filterState
    ) { diag, prefs, persistedSnap, liveSnap, filter ->
        PersistedStats(diag, prefs, persistedSnap, liveSnap, filter)
    }

    val uiState: StateFlow<StatisticsUiState> = combine(coreDataFlow, persistedFlow) { core, persisted ->
        val zoneId = zoneIdProvider()
        val now = clockMs()
        val effectiveSnapshot = persisted.liveSnap ?: persisted.persistedSnap
        val filter = persisted.filter

        val filteredBuckets = AnalyticsAggregator.filterBuckets(
            buckets = effectiveSnapshot.hourlyBuckets,
            range = filter.selectedRange,
            nowEpochMs = now,
            zoneId = zoneId,
            customStartDate = filter.customStartDate,
            customEndDate = filter.customEndDate
        )
        val aggregated = AnalyticsAggregator.aggregate(
            buckets = filteredBuckets,
            granularity = filter.granularity,
            zoneId = zoneId
        )
        val shares = AnalyticsAggregator.networkShares(filteredBuckets)
        val reliability = AnalyticsAggregator.ensureAllReliabilityTypes(effectiveSnapshot.reliabilityByType)
        val todayBytes = AnalyticsAggregator.todayUsageBytes(effectiveSnapshot.hourlyBuckets, now, zoneId)
        val monthBytes = AnalyticsAggregator.currentMonthUsageBytes(effectiveSnapshot.hourlyBuckets, now, zoneId)

        StatisticsUiState(
            selectedTab = filter.selectedTab,
            selectedRange = filter.selectedRange,
            granularity = filter.granularity,
            customStartDate = filter.customStartDate,
            customEndDate = filter.customEndDate,
            zoneIdLabel = zoneId.id,
            trafficSummary = core.summary,
            interfaces = core.interfaces,
            vpnThroughputHistory60s = core.vpnHistory,
            vpnStatus = core.vpnStatus,
            vpnConnectedSinceEpochMs = core.vpnConnectedSince,
            vpnEngineMetrics = core.engineMetrics,
            diagnosticReport = persisted.diag,
            configuredMode = persisted.prefs.loadBalancingMode,
            schedulingMode = persisted.prefs.schedulingMode,
            monitoringInterval = persisted.prefs.monitoringInterval,
            analyticsSnapshot = effectiveSnapshot,
            aggregatedPoints = aggregated,
            networkShares = shares,
            reliabilityByType = reliability,
            rangeTotalBytes = filteredBuckets.sumOf { it.totalBytes },
            rangePeakDownloadBps = filteredBuckets.maxOfOrNull { it.maxDownloadBps } ?: 0L,
            rangePeakUploadBps = filteredBuckets.maxOfOrNull { it.maxUploadBps } ?: 0L,
            todayUsageBytes = todayBytes,
            monthUsageBytes = monthBytes,
            usageAlertConfig = persisted.prefs.usageAlertConfig,
            statusBanner = filter.statusBanner
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = StatisticsUiState()
    )

    fun selectTab(tab: AnalyticsTab) {
        filterState.value = filterState.value.copy(selectedTab = tab)
    }

    fun selectRange(range: AnalyticsRange) {
        val defaultGranularity = when (range) {
            AnalyticsRange.HOUR_24 -> AnalyticsGranularity.HOURLY
            AnalyticsRange.DAYS_7 -> AnalyticsGranularity.DAILY
            AnalyticsRange.DAYS_30 -> AnalyticsGranularity.DAILY
            AnalyticsRange.MONTH -> AnalyticsGranularity.DAILY
            AnalyticsRange.CUSTOM -> filterState.value.granularity
        }
        filterState.value = filterState.value.copy(
            selectedRange = range,
            granularity = defaultGranularity
        )
    }

    fun selectGranularity(granularity: AnalyticsGranularity) {
        filterState.value = filterState.value.copy(granularity = granularity)
    }

    fun setCustomDateRange(start: LocalDate, end: LocalDate) {
        val orderedStart = if (start <= end) start else end
        val orderedEnd = if (start <= end) end else start
        filterState.value = filterState.value.copy(
            selectedRange = AnalyticsRange.CUSTOM,
            customStartDate = orderedStart,
            customEndDate = orderedEnd
        )
    }

    fun saveUsageAlertConfig(config: UsageAlertConfig, confirmationMessage: String) {
        viewModelScope.launch {
            preferencesRepository.saveUsageAlertConfig(config.normalized())
            filterState.value = filterState.value.copy(statusBanner = confirmationMessage)
        }
    }

    fun clearAnalyticsHistory(confirmationMessage: String) {
        viewModelScope.launch {
            preferencesRepository.clearAnalyticsHistory()
            vpnManager?.updateLiveAnalyticsSnapshot(UsageAnalyticsSnapshot())
            filterState.value = filterState.value.copy(statusBanner = confirmationMessage)
        }
    }

    fun clearAlertHistory(confirmationMessage: String) {
        viewModelScope.launch {
            preferencesRepository.clearAlertHistory()
            val current = uiState.value.analyticsSnapshot
            vpnManager?.updateLiveAnalyticsSnapshot(
                current.copy(alertHistory = emptyList(), firedAlertKeys = emptySet())
            )
            filterState.value = filterState.value.copy(statusBanner = confirmationMessage)
        }
    }

    fun showBanner(message: String) {
        filterState.value = filterState.value.copy(statusBanner = message)
    }

    fun clearBanner() {
        filterState.value = filterState.value.copy(statusBanner = null)
    }

    fun buildCsvExportContent(): String {
        val state = uiState.value
        val zoneId = zoneIdProvider()
        val filteredBuckets = AnalyticsAggregator.filterBuckets(
            buckets = state.analyticsSnapshot.hourlyBuckets,
            range = state.selectedRange,
            nowEpochMs = clockMs(),
            zoneId = zoneId,
            customStartDate = state.customStartDate,
            customEndDate = state.customEndDate
        )
        return CsvAnalyticsExporter.exportSnapshotCsv(
            snapshot = state.analyticsSnapshot,
            zoneId = zoneId,
            filteredBuckets = filteredBuckets
        )
    }

    fun loadAppIcon(packageName: String): Drawable? =
        installedAppSource?.loadAppIcon(packageName)

    fun runUpstreamDiagnostics() {
        viewModelScope.launch {
            networkRepository.runUpstreamDiagnostics()
        }
    }

    private data class CoreStats(
        val summary: TrafficSummary,
        val interfaces: List<NetworkInterfaceStatus>,
        val vpnHistory: List<TrafficDataPoint>,
        val vpnStatus: VpnStatus,
        val vpnConnectedSince: Long?,
        val engineMetrics: VpnEngineMetrics
    )

    private data class PersistedStats(
        val diag: UpstreamDiagnosticReport,
        val prefs: com.nextgenfix.netmergepro.model.NetMergePreferences,
        val persistedSnap: UsageAnalyticsSnapshot,
        val liveSnap: UsageAnalyticsSnapshot?,
        val filter: StatisticsFilterState
    )

    companion object {
        fun factory(
            networkRepository: NetworkRepository,
            preferencesRepository: PreferencesRepository,
            vpnManager: VpnManager? = null,
            installedAppSource: InstalledAppSource? = null
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return StatisticsViewModel(
                    networkRepository = networkRepository,
                    preferencesRepository = preferencesRepository,
                    vpnManager = vpnManager,
                    installedAppSource = installedAppSource
                ) as T
            }
        }
    }
}

package com.nextgenfix.netmergepro

import android.service.quicksettings.Tile
import androidx.test.core.app.ApplicationProvider
import com.nextgenfix.netmergepro.model.AppRoutingConfig
import com.nextgenfix.netmergepro.model.FailoverSensitivity
import com.nextgenfix.netmergepro.model.LogLevel
import com.nextgenfix.netmergepro.model.NetMergePreferences
import com.nextgenfix.netmergepro.model.RetentionDays
import com.nextgenfix.netmergepro.model.ThemeMode
import com.nextgenfix.netmergepro.model.TrafficRulesConfig
import com.nextgenfix.netmergepro.model.UsageAlertConfig
import com.nextgenfix.netmergepro.model.VpnStatus
import com.nextgenfix.netmergepro.service.NetMergeTileService
import com.nextgenfix.netmergepro.service.QuickSettingsTileLogic
import com.nextgenfix.netmergepro.service.VpnNotificationHelper
import com.nextgenfix.netmergepro.ui.navigation.NetMergeDestination
import com.nextgenfix.netmergepro.ui.navigation.ROUTE_INFO_SUPPORT
import com.nextgenfix.netmergepro.ui.settings.SettingsViewModel
import com.nextgenfix.netmergepro.vpn.engine.VpnLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase9IntegrationTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        VpnLog.logLevel = LogLevel.STANDARD
        VpnLog.clearBuffer()
    }

    @After
    fun tearDown() {
        VpnLog.logLevel = LogLevel.STANDARD
        VpnLog.clearBuffer()
        Dispatchers.resetMain()
    }

    private fun app(): NetMergeProApplication =
        ApplicationProvider.getApplicationContext()

    @Test
    fun navigationDestinationsAreUniqueAndMatchTopLevelContract() {
        val destinations = NetMergeDestination.entries
        assertEquals(5, destinations.size)
        assertEquals(5, destinations.map { it.route }.toSet().size)
        assertEquals(5, destinations.map { it.testTag }.toSet().size)
        assertFalse(destinations.any { it.route == ROUTE_INFO_SUPPORT })
    }

    @Test
    fun themeAndDynamicColorPersistRoundTrip() = runTest {
        val repo = app().container.preferencesRepository
        repo.setThemeMode(ThemeMode.DARK)
        repo.setDynamicColorEnabled(true)

        val stored = repo.preferences.first()
        assertEquals(ThemeMode.DARK, stored.themeMode)
        assertTrue(stored.dynamicColorEnabled)

        repo.setDynamicColorEnabled(false)
        repo.setThemeMode(ThemeMode.SYSTEM)
        val updated = repo.preferences.first()
        assertEquals(ThemeMode.SYSTEM, updated.themeMode)
        assertFalse(updated.dynamicColorEnabled)
    }

    @Test
    fun allPhase9SettingsPersistAcrossReads() = runTest {
        val repo = app().container.preferencesRepository
        repo.setCompactDashboard(true)
        repo.setAutoReconnectEnabled(true)
        repo.setNotificationsEnabled(false)
        repo.setShowTrafficInNotification(false)
        repo.setCustomDnsPrimary("1.1.1.1")
        repo.setFailoverSensitivity(FailoverSensitivity.FAST)
        repo.setStatsRetentionDays(RetentionDays.DAYS_14)
        repo.setLogLevel(LogLevel.VERBOSE)

        val prefs = repo.preferences.first()
        assertTrue(prefs.compactDashboard)
        assertTrue(prefs.autoReconnectEnabled)
        assertFalse(prefs.notificationsEnabled)
        assertFalse(prefs.showTrafficInNotification)
        assertEquals("1.1.1.1", prefs.customDnsPrimary)
        assertEquals(FailoverSensitivity.FAST, prefs.failoverSensitivity)
        assertEquals(RetentionDays.DAYS_14, prefs.statsRetentionDays)
        assertEquals(LogLevel.VERBOSE, prefs.logLevel)
    }

    @Test
    fun settingsViewModelValidatesCustomIpv4DnsStrictly() = runTest {
        val repo = app().container.preferencesRepository
        val vm = SettingsViewModel(repo)

        assertFalse(vm.setCustomDnsPrimary("999.1.1.1"))
        assertFalse(vm.setCustomDnsPrimary("not-an-ip"))
        assertFalse(vm.setCustomDnsPrimary("2001:db8::1"))
        assertTrue(vm.setCustomDnsPrimary("8.8.8.8"))
        testDispatcher.scheduler.advanceUntilIdle()
        val saved = kotlinx.coroutines.withContext(Dispatchers.Default) {
            withTimeout(2_000) {
                repo.preferences.first { it.customDnsPrimary == "8.8.8.8" }
            }
        }
        assertEquals("8.8.8.8", saved.customDnsPrimary)

        assertTrue(vm.setCustomDnsPrimary("   "))
        testDispatcher.scheduler.advanceUntilIdle()
        val cleared = kotlinx.coroutines.withContext(Dispatchers.Default) {
            withTimeout(2_000) {
                repo.preferences.first { it.customDnsPrimary == "" }
            }
        }
        assertEquals("", cleared.customDnsPrimary)
    }

    @Test
    fun onboardingCompletionAndReplayTogglePersist() = runTest {
        val repo = app().container.preferencesRepository
        val vm = SettingsViewModel(repo)

        repo.setOnboardingCompleted(false)
        assertFalse(repo.preferences.first().onboardingCompleted)

        repo.setOnboardingCompleted(true)
        assertTrue(repo.preferences.first().onboardingCompleted)

        vm.replayOnboarding()
        testDispatcher.scheduler.advanceUntilIdle()
        val replayed = kotlinx.coroutines.withContext(Dispatchers.Default) {
            withTimeout(2_000) {
                repo.preferences.first { !it.onboardingCompleted }
            }
        }
        assertFalse(replayed.onboardingCompleted)
    }

    @Test
    fun vpnConsentIntentUsesOfficialPlatformPreparationPath() {
        val container = app().container
        // On fresh Robolectric context without granted VPN permission, prepareVpnConsentIntent()
        // delegates to VpnService.prepare() without throwing or faking bypass.
        val intent = container.networkRepository.prepareVpnConsentIntent()
        // Either null (already granted in test env) or a valid Intent targeting system consent UI.
        if (intent != null) {
            assertNotEquals("", intent.toString())
        }
        assertEquals(
            "com.nextgenfix.netmergepro.extra.START_VPN_FROM_TILE",
            NetMergeTileService.EXTRA_START_VPN_FROM_TILE
        )
    }

    @Test
    fun notificationFormatterHonorsUpstreamAndTrafficToggle() {
        val defaultText = "Tunnel active"

        assertEquals(
            defaultText,
            VpnNotificationHelper.formatConnectedText(
                defaultText = defaultText,
                upstreamLabel = null,
                rxBytes = null,
                txBytes = null,
                showTraffic = true
            )
        )

        val withTraffic = VpnNotificationHelper.formatConnectedText(
            defaultText = defaultText,
            upstreamLabel = "Wi-Fi",
            rxBytes = 2048L,
            txBytes = 1024L,
            showTraffic = true
        )
        assertTrue(withTraffic.contains("Wi-Fi"))
        assertTrue(withTraffic.contains("↓ 2 KB"))
        assertTrue(withTraffic.contains("↑ 1 KB"))

        val withoutTraffic = VpnNotificationHelper.formatConnectedText(
            defaultText = defaultText,
            upstreamLabel = "Cellular",
            rxBytes = 2048L,
            txBytes = 1024L,
            showTraffic = false
        )
        assertEquals("Cellular", withoutTraffic)
    }

    @Test
    fun quickSettingsTileLogicMapsEveryVpnStatusAccurately() {
        assertEquals(Tile.STATE_ACTIVE, QuickSettingsTileLogic.resolveTileState(VpnStatus.CONNECTED))
        assertEquals(Tile.STATE_ACTIVE, QuickSettingsTileLogic.resolveTileState(VpnStatus.STARTING))
        assertEquals(Tile.STATE_UNAVAILABLE, QuickSettingsTileLogic.resolveTileState(VpnStatus.ERROR))
        assertEquals(Tile.STATE_INACTIVE, QuickSettingsTileLogic.resolveTileState(VpnStatus.DISCONNECTED))
        assertEquals(Tile.STATE_INACTIVE, QuickSettingsTileLogic.resolveTileState(VpnStatus.STOPPING))
        assertEquals(Tile.STATE_INACTIVE, QuickSettingsTileLogic.resolveTileState(VpnStatus.REQUESTING_PERMISSION))

        assertTrue(QuickSettingsTileLogic.shouldStopOnClick(VpnStatus.CONNECTED))
        assertTrue(QuickSettingsTileLogic.shouldStopOnClick(VpnStatus.STARTING))
        assertFalse(QuickSettingsTileLogic.shouldStopOnClick(VpnStatus.DISCONNECTED))
        assertFalse(QuickSettingsTileLogic.shouldStopOnClick(VpnStatus.ERROR))
    }

    @Test
    fun diagnosticLogFiltersByLevelBoundsBufferAndExportsMetadataOnly() {
        VpnLog.logLevel = LogLevel.MINIMAL
        VpnLog.d("debug-hidden")
        VpnLog.i("info-hidden")
        VpnLog.w("warn-visible")
        VpnLog.e("err-visible")
        assertEquals(2, VpnLog.recentEntries().size)

        VpnLog.logLevel = LogLevel.STANDARD
        VpnLog.d("debug-still-hidden")
        VpnLog.i("info-visible")
        assertEquals(3, VpnLog.recentEntries().size)

        VpnLog.logLevel = LogLevel.VERBOSE
        repeat(300) { i -> VpnLog.d("entry-$i") }
        assertEquals(250, VpnLog.recentEntries().size)

        val export = VpnLog.exportDiagnosticText(appVersion = "1.0.0", buildStage = "Phase 9")
        assertTrue(export.contains("NetMergePro Diagnostic Log"))
        assertTrue(export.contains("no packet payloads, URLs, or passwords"))
        assertTrue(export.contains("entry-299"))
        assertFalse(export.contains("warn-visible"))

        VpnLog.clearBuffer()
        assertTrue(VpnLog.recentEntries().isEmpty())
    }

    @Test
    fun phase9DefaultsPreserveExistingModuleContracts() {
        val defaults = NetMergePreferences()
        assertFalse(defaults.dynamicColorEnabled)
        assertFalse(defaults.onboardingCompleted)
        assertFalse(defaults.compactDashboard)
        assertFalse(defaults.autoReconnectEnabled)
        assertTrue(defaults.notificationsEnabled)
        assertTrue(defaults.showTrafficInNotification)
        assertEquals("", defaults.customDnsPrimary)
        assertEquals(FailoverSensitivity.BALANCED, defaults.failoverSensitivity)
        assertEquals(RetentionDays.DAYS_30, defaults.statsRetentionDays)
        assertEquals(LogLevel.STANDARD, defaults.logLevel)

        // Ensure Phase 6–8 config contracts instantiate cleanly alongside Phase 9 prefs.
        assertEquals(AppRoutingConfig(), defaults.appRoutingConfig)
        assertEquals(TrafficRulesConfig(), defaults.trafficRulesConfig)
        assertEquals(UsageAlertConfig(), defaults.usageAlertConfig)
    }
}

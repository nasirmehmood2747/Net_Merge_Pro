package com.nextgenfix.netmergepro.ui.navigation

import android.Manifest
import android.app.Activity
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.nextgenfix.netmergepro.AppContainer
import com.nextgenfix.netmergepro.R
import com.nextgenfix.netmergepro.model.AnalyticsTab
import com.nextgenfix.netmergepro.service.VpnNotificationHelper
import com.nextgenfix.netmergepro.ui.apps.AppRoutingScreen
import com.nextgenfix.netmergepro.ui.apps.AppRoutingViewModel
import com.nextgenfix.netmergepro.ui.dashboard.DashboardScreen
import com.nextgenfix.netmergepro.ui.dashboard.DashboardViewModel
import com.nextgenfix.netmergepro.ui.info.InfoSupportScreen
import com.nextgenfix.netmergepro.ui.onboarding.OnboardingScreen
import com.nextgenfix.netmergepro.ui.settings.SettingsScreen
import com.nextgenfix.netmergepro.ui.settings.SettingsViewModel
import com.nextgenfix.netmergepro.ui.statistics.StatisticsScreen
import com.nextgenfix.netmergepro.ui.statistics.StatisticsViewModel
import com.nextgenfix.netmergepro.ui.theme.NetMergeTheme
import com.nextgenfix.netmergepro.ui.traffic.TrafficControlScreen
import com.nextgenfix.netmergepro.ui.traffic.TrafficControlTab
import com.nextgenfix.netmergepro.ui.traffic.TrafficControlViewModel
import com.nextgenfix.netmergepro.vpn.engine.VpnLog
import kotlinx.coroutines.launch
import java.time.LocalDate

const val ROUTE_INFO_SUPPORT = "info_support"

@Composable
fun NetMergeAppShell(
    appContainer: AppContainer,
    navController: NavHostController = rememberNavController(),
    startVpnFromTileRequested: Boolean = false,
    onConsumeTileVpnRequest: () -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val preferences by appContainer.preferencesRepository.preferences
        .collectAsStateWithLifecycle(initialValue = null)

    var showOnboardingReplay by remember { mutableStateOf(false) }
    var pendingStatsTab by remember { mutableStateOf<AnalyticsTab?>(null) }
    var pendingTrafficTab by remember { mutableStateOf<TrafficControlTab?>(null) }
    var infoStatusBanner by remember { mutableStateOf<String?>(null) }
    var onboardingVpnGranted by remember {
        mutableStateOf(appContainer.networkRepository.prepareVpnConsentIntent() == null)
    }

    val deniedMsg = stringResource(id = R.string.vpn_permission_denied_message)
    val logExportOkMsg = stringResource(id = R.string.info_logs_exported)
    val logExportFailMsg = stringResource(id = R.string.info_logs_export_failed)
    val buildStage = stringResource(id = R.string.app_build_stage)

    val vpnConsentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            onboardingVpnGranted = true
            appContainer.networkRepository.startVpn()
        } else {
            onboardingVpnGranted = appContainer.networkRepository.prepareVpnConsentIntent() == null
            appContainer.networkRepository.onVpnPermissionDenied(deniedMsg)
        }
    }

    val launchVpnFlow: () -> Unit = {
        val consentIntent = appContainer.networkRepository.prepareVpnConsentIntent()
        if (consentIntent != null) {
            appContainer.networkRepository.onVpnRequestingPermission()
            vpnConsentLauncher.launch(consentIntent)
        } else {
            onboardingVpnGranted = true
            appContainer.networkRepository.startVpn()
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        appContainer.networkRepository.onNotificationPermissionResult(granted)
        launchVpnFlow()
    }

    val handleStartVpnClick: () -> Unit = {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !VpnNotificationHelper.hasNotificationPermission(context)
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            appContainer.networkRepository.onNotificationPermissionResult(true)
            launchVpnFlow()
        }
    }

    val onboardingVpnConsentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        onboardingVpnGranted = result.resultCode == Activity.RESULT_OK ||
            appContainer.networkRepository.prepareVpnConsentIntent() == null
    }

    LaunchedEffect(startVpnFromTileRequested) {
        if (startVpnFromTileRequested) {
            onConsumeTileVpnRequest()
            handleStartVpnClick()
        }
    }

    val loadedPrefs = preferences
    val showingOnboarding = (loadedPrefs != null && !loadedPrefs.onboardingCompleted) || showOnboardingReplay

    if (showingOnboarding) {
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            contentWindowInsets = WindowInsets.safeDrawing
        ) { innerPadding ->
            OnboardingScreen(
                isVpnPermissionGranted = onboardingVpnGranted,
                onRequestVpnPermission = {
                    val consentIntent = appContainer.networkRepository.prepareVpnConsentIntent()
                    if (consentIntent != null) {
                        onboardingVpnConsentLauncher.launch(consentIntent)
                    } else {
                        onboardingVpnGranted = true
                    }
                },
                onComplete = {
                    showOnboardingReplay = false
                    scope.launch { appContainer.preferencesRepository.setOnboardingCompleted(true) }
                },
                onSkip = {
                    showOnboardingReplay = false
                    scope.launch { appContainer.preferencesRepository.setOnboardingCompleted(true) }
                },
                modifier = Modifier.padding(innerPadding)
            )
        }
        return
    }

    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route ?: NetMergeDestination.DASHBOARD.route
    val showTopLevelChrome = currentRoute != ROUTE_INFO_SUPPORT

    val navigateTo: (NetMergeDestination) -> Unit = { destination ->
        navController.navigate(destination.route) {
            popUpTo(navController.graph.findStartDestination().id) {
                saveState = true
            }
            launchSingleTop = true
            restoreState = true
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useNavigationRail = maxWidth >= 600.dp

        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            contentWindowInsets = WindowInsets.safeDrawing,
            bottomBar = {
                if (!useNavigationRail && showTopLevelChrome) {
                    NetMergeBottomNavigationBar(
                        currentRoute = currentRoute,
                        onNavigate = navigateTo
                    )
                }
            }
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (useNavigationRail && showTopLevelChrome) {
                    NetMergeNavigationRail(
                        currentRoute = currentRoute,
                        onNavigate = navigateTo
                    )
                    VerticalDivider(color = NetMergeTheme.colors.cardBorder, thickness = 1.dp)
                }

                NavHost(
                    navController = navController,
                    startDestination = NetMergeDestination.DASHBOARD.route,
                    enterTransition = { fadeIn(animationSpec = tween(180)) },
                    exitTransition = { fadeOut(animationSpec = tween(140)) },
                    modifier = Modifier.weight(1f)
                ) {
                    composable(NetMergeDestination.DASHBOARD.route) {
                        val dashboardViewModel: DashboardViewModel = viewModel(
                            factory = DashboardViewModel.factory(
                                networkRepository = appContainer.networkRepository,
                                preferencesRepository = appContainer.preferencesRepository
                            )
                        )
                        val uiState by dashboardViewModel.uiState.collectAsStateWithLifecycle()

                        DashboardScreen(
                            uiState = uiState,
                            onStartMerging = handleStartVpnClick,
                            onStopMerging = dashboardViewModel::onStopVpn,
                            onDismissPhaseOneDialog = dashboardViewModel::onDismissPhaseOneDialog,
                            onNetworkParticipationChanged = dashboardViewModel::onNetworkParticipationChanged,
                            onLoadBalancingModeSelected = dashboardViewModel::onLoadBalancingModeSelected,
                            onPriorityNetworkSelected = dashboardViewModel::onPriorityNetworkSelected,
                            onNavigateToSettings = { navigateTo(NetMergeDestination.SETTINGS) },
                            onUpstreamTypeSelected = dashboardViewModel::onUpstreamTypeSelected,
                            onSchedulingModeSelected = dashboardViewModel::onSchedulingModeSelected,
                            onNavigateToNetworks = {
                                pendingStatsTab = AnalyticsTab.NETWORKS
                                navigateTo(NetMergeDestination.STATISTICS)
                            },
                            onNavigateToRules = {
                                pendingTrafficTab = TrafficControlTab.RULES
                                navigateTo(NetMergeDestination.TRAFFIC)
                            },
                            onNavigateToActiveConnections = {
                                pendingTrafficTab = TrafficControlTab.ACTIVE
                                navigateTo(NetMergeDestination.TRAFFIC)
                            },
                            onNavigateToHistory = {
                                pendingTrafficTab = TrafficControlTab.HISTORY
                                navigateTo(NetMergeDestination.TRAFFIC)
                            }
                        )
                    }

                    composable(NetMergeDestination.APPS.route) {
                        val appRoutingViewModel: AppRoutingViewModel = viewModel(
                            factory = AppRoutingViewModel.factory(
                                appSource = appContainer.installedAppSource,
                                preferencesRepository = appContainer.preferencesRepository,
                                networkRepository = appContainer.networkRepository
                            )
                        )
                        val uiState by appRoutingViewModel.uiState.collectAsStateWithLifecycle()
                        AppRoutingScreen(
                            uiState = uiState,
                            onSearchQueryChanged = appRoutingViewModel::onSearchQueryChanged,
                            onFilterModeSelected = appRoutingViewModel::onFilterModeSelected,
                            onVpnRoutingModeSelected = appRoutingViewModel::onVpnRoutingModeSelected,
                            onToggleAppRouting = appRoutingViewModel::onToggleAppRouting,
                            onNetworkPreferenceSelected = appRoutingViewModel::onNetworkPreferenceSelected,
                            onSaveAndApply = appRoutingViewModel::onRequestSaveAndApply,
                            onConfirmReconnect = appRoutingViewModel::onConfirmSaveAndReconnect,
                            onConfirmSaveLater = appRoutingViewModel::onConfirmSaveForNextStart,
                            onDismissReconnectDialog = appRoutingViewModel::onDismissReconnectDialog,
                            onResetDefaults = appRoutingViewModel::onResetDefaults,
                            onCleanupUninstalled = appRoutingViewModel::onCleanupUninstalledRules,
                            onReloadApps = appRoutingViewModel::loadInstalledApps,
                            onClearBanner = appRoutingViewModel::clearBanner,
                            loadIcon = appRoutingViewModel::loadAppIcon
                        )
                    }

                    composable(NetMergeDestination.TRAFFIC.route) {
                        val trafficViewModel: TrafficControlViewModel = viewModel(
                            factory = TrafficControlViewModel.factory(
                                preferencesRepository = appContainer.preferencesRepository,
                                vpnManager = appContainer.vpnManager
                            )
                        )
                        LaunchedEffect(pendingTrafficTab) {
                            pendingTrafficTab?.let { tab ->
                                trafficViewModel.selectTab(tab)
                                pendingTrafficTab = null
                            }
                        }
                        val uiState by trafficViewModel.uiState.collectAsStateWithLifecycle()
                        TrafficControlScreen(
                            uiState = uiState,
                            onSelectTab = trafficViewModel::selectTab,
                            onOpenCreateRule = trafficViewModel::openCreateRule,
                            onOpenEditRule = trafficViewModel::openEditRule,
                            onDismissRuleEditor = trafficViewModel::dismissRuleEditor,
                            onSaveRule = trafficViewModel::saveRule,
                            onDeleteRule = trafficViewModel::deleteRule,
                            onToggleRuleEnabled = trafficViewModel::toggleRuleEnabled,
                            onMoveRuleUp = trafficViewModel::moveRuleUp,
                            onMoveRuleDown = trafficViewModel::moveRuleDown,
                            onSetCategoryPriority = trafficViewModel::setCategoryPriority,
                            onSetCategoryBandwidthLimit = trafficViewModel::setCategoryBandwidthLimit,
                            onSetGlobalBandwidthLimit = trafficViewModel::setGlobalBandwidthLimit,
                            onRemoveAppOverride = trafficViewModel::removeAppOverride,
                            onActiveProtocolChanged = trafficViewModel::updateActiveProtocolFilter,
                            onActiveNetworkChanged = trafficViewModel::updateActiveNetworkFilter,
                            onActiveQueryChanged = trafficViewModel::updateActiveQuery,
                            onCloseActiveConnection = trafficViewModel::closeActiveConnection,
                            onHistoryProtocolChanged = trafficViewModel::updateHistoryProtocolFilter,
                            onHistoryNetworkChanged = trafficViewModel::updateHistoryNetworkFilter,
                            onHistoryResultChanged = trafficViewModel::updateHistoryResultFilter,
                            onHistoryQueryChanged = trafficViewModel::updateHistoryQuery,
                            onClearHistory = trafficViewModel::clearHistory,
                            onClearBanner = trafficViewModel::clearBanner
                        )
                    }

                    composable(NetMergeDestination.STATISTICS.route) {
                        val statisticsViewModel: StatisticsViewModel = viewModel(
                            factory = StatisticsViewModel.factory(
                                networkRepository = appContainer.networkRepository,
                                preferencesRepository = appContainer.preferencesRepository,
                                vpnManager = appContainer.vpnManager,
                                installedAppSource = appContainer.installedAppSource
                            )
                        )
                        LaunchedEffect(pendingStatsTab) {
                            pendingStatsTab?.let { tab ->
                                statisticsViewModel.selectTab(tab)
                                pendingStatsTab = null
                            }
                        }
                        val uiState by statisticsViewModel.uiState.collectAsStateWithLifecycle()
                        val exportOkMsg = stringResource(id = R.string.stats_export_success)
                        val exportFailMsg = stringResource(id = R.string.stats_export_failed)
                        val alertsSavedMsg = stringResource(id = R.string.stats_alerts_saved)
                        val historyClearedMsg = stringResource(id = R.string.stats_history_cleared)
                        val alertsClearedMsg = stringResource(id = R.string.stats_alerts_cleared)

                        val csvExportLauncher = rememberLauncherForActivityResult(
                            contract = ActivityResultContracts.CreateDocument("text/csv")
                        ) { uri ->
                            if (uri != null) {
                                try {
                                    val csv = statisticsViewModel.buildCsvExportContent()
                                    context.contentResolver.openOutputStream(uri)?.use { out ->
                                        out.write(csv.toByteArray(Charsets.UTF_8))
                                    } ?: error("Output stream unavailable")
                                    statisticsViewModel.showBanner(exportOkMsg)
                                } catch (_: Exception) {
                                    statisticsViewModel.showBanner(exportFailMsg)
                                }
                            }
                        }

                        StatisticsScreen(
                            uiState = uiState,
                            onSelectTab = statisticsViewModel::selectTab,
                            onSelectRange = statisticsViewModel::selectRange,
                            onSelectGranularity = statisticsViewModel::selectGranularity,
                            onCustomRangeChanged = statisticsViewModel::setCustomDateRange,
                            onSaveUsageAlertConfig = { config ->
                                statisticsViewModel.saveUsageAlertConfig(config, alertsSavedMsg)
                            },
                            onClearHistory = {
                                statisticsViewModel.clearAnalyticsHistory(historyClearedMsg)
                            },
                            onClearAlertHistory = {
                                statisticsViewModel.clearAlertHistory(alertsClearedMsg)
                            },
                            onExportCsv = {
                                val fileName = "netmergepro_analytics_${LocalDate.now()}.csv"
                                csvExportLauncher.launch(fileName)
                            },
                            onValidationError = statisticsViewModel::showBanner,
                            onClearBanner = statisticsViewModel::clearBanner,
                            onRunDiagnostics = statisticsViewModel::runUpstreamDiagnostics,
                            loadAppIcon = statisticsViewModel::loadAppIcon
                        )
                    }

                    composable(NetMergeDestination.SETTINGS.route) {
                        val settingsViewModel: SettingsViewModel = viewModel(
                            factory = SettingsViewModel.factory(
                                preferencesRepository = appContainer.preferencesRepository
                            )
                        )
                        val prefsState by settingsViewModel.preferences.collectAsStateWithLifecycle()
                        SettingsScreen(
                            preferences = prefsState,
                            onThemeModeSelected = settingsViewModel::setThemeMode,
                            onNetworkEnabledChanged = settingsViewModel::setNetworkEnabled,
                            onMonitoringIntervalSelected = settingsViewModel::setMonitoringInterval,
                            onDataWarningThresholdSelected = settingsViewModel::setDataWarningThreshold,
                            onBatterySaverChanged = settingsViewModel::setBatterySaverEnabled,
                            onNetworkWeightChanged = settingsViewModel::setNetworkWeight,
                            onNetworkPriorityChanged = settingsViewModel::setNetworkPriority,
                            onDynamicColorChanged = settingsViewModel::setDynamicColorEnabled,
                            onCompactDashboardChanged = settingsViewModel::setCompactDashboard,
                            onReplayOnboarding = {
                                settingsViewModel.replayOnboarding()
                                showOnboardingReplay = true
                            },
                            onSchedulingModeSelected = settingsViewModel::setSchedulingMode,
                            onFailoverSensitivitySelected = settingsViewModel::setFailoverSensitivity,
                            onAutoReconnectChanged = settingsViewModel::setAutoReconnectEnabled,
                            onNotificationsEnabledChanged = settingsViewModel::setNotificationsEnabled,
                            onShowTrafficInNotificationChanged = settingsViewModel::setShowTrafficInNotification,
                            onCustomDnsSaved = settingsViewModel::setCustomDnsPrimary,
                            onStatsRetentionSelected = settingsViewModel::setStatsRetentionDays,
                            onLogLevelSelected = settingsViewModel::setLogLevel,
                            onOpenDataAlerts = {
                                pendingStatsTab = AnalyticsTab.ALERTS
                                navigateTo(NetMergeDestination.STATISTICS)
                            },
                            onOpenPrivacyAndSupport = {
                                infoStatusBanner = null
                                navController.navigate(ROUTE_INFO_SUPPORT) {
                                    launchSingleTop = true
                                }
                            }
                        )
                    }

                    composable(ROUTE_INFO_SUPPORT) {
                        val logExportLauncher = rememberLauncherForActivityResult(
                            contract = ActivityResultContracts.CreateDocument("text/plain")
                        ) { uri ->
                            if (uri != null) {
                                try {
                                    val text = VpnLog.exportDiagnosticText(buildStage = buildStage)
                                    context.contentResolver.openOutputStream(uri)?.use { out ->
                                        out.write(text.toByteArray(Charsets.UTF_8))
                                    } ?: error("Output stream unavailable")
                                    infoStatusBanner = logExportOkMsg
                                } catch (_: Exception) {
                                    infoStatusBanner = logExportFailMsg
                                }
                            }
                        }

                        InfoSupportScreen(
                            onBack = { navController.popBackStack() },
                            onExportLogs = {
                                val fileName = "netmergepro_diagnostics_${LocalDate.now()}.txt"
                                logExportLauncher.launch(fileName)
                            },
                            statusMessage = infoStatusBanner,
                            onClearStatusMessage = { infoStatusBanner = null }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun NetMergeBottomNavigationBar(
    currentRoute: String,
    onNavigate: (NetMergeDestination) -> Unit
) {
    androidx.compose.foundation.layout.Column {
        HorizontalDivider(color = NetMergeTheme.colors.cardBorder, thickness = 1.dp)
        NavigationBar(
            containerColor = MaterialTheme.colorScheme.surface,
            tonalElevation = 0.dp
        ) {
            NetMergeDestination.entries.forEach { destination ->
                val isSelected = currentRoute == destination.route
                NavigationBarItem(
                    selected = isSelected,
                    onClick = { onNavigate(destination) },
                    icon = {
                        Icon(
                            imageVector = if (isSelected) {
                                destination.selectedIcon
                            } else {
                                destination.unselectedIcon
                            },
                            contentDescription = stringResource(id = destination.labelRes)
                        )
                    },
                    label = {
                        Text(
                            text = stringResource(id = destination.labelRes),
                            style = MaterialTheme.typography.labelMedium
                        )
                    },
                    colors = NavigationBarItemDefaults.colors(
                        selectedIconColor = MaterialTheme.colorScheme.secondary,
                        selectedTextColor = MaterialTheme.colorScheme.onSurface,
                        indicatorColor = MaterialTheme.colorScheme.secondaryContainer,
                        unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant
                    ),
                    modifier = Modifier.testTag(destination.testTag)
                )
            }
        }
    }
}

@Composable
private fun NetMergeNavigationRail(
    currentRoute: String,
    onNavigate: (NetMergeDestination) -> Unit
) {
    NavigationRail(
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        NetMergeDestination.entries.forEach { destination ->
            val isSelected = currentRoute == destination.route
            NavigationRailItem(
                selected = isSelected,
                onClick = { onNavigate(destination) },
                icon = {
                    Icon(
                        imageVector = if (isSelected) {
                            destination.selectedIcon
                        } else {
                            destination.unselectedIcon
                        },
                        contentDescription = stringResource(id = destination.labelRes)
                    )
                },
                label = {
                    Text(
                        text = stringResource(id = destination.labelRes),
                        style = MaterialTheme.typography.labelMedium
                    )
                },
                colors = NavigationRailItemDefaults.colors(
                    selectedIconColor = MaterialTheme.colorScheme.secondary,
                    selectedTextColor = MaterialTheme.colorScheme.onSurface,
                    indicatorColor = MaterialTheme.colorScheme.secondaryContainer,
                    unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant
                ),
                modifier = Modifier.testTag(destination.testTag)
            )
        }
    }
}

package com.nextgenfix.netmergepro

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nextgenfix.netmergepro.model.NetMergePreferences
import com.nextgenfix.netmergepro.service.NetMergeTileService
import com.nextgenfix.netmergepro.ui.navigation.NetMergeAppShell
import com.nextgenfix.netmergepro.ui.theme.NetMergeProTheme

class MainActivity : ComponentActivity() {

    private lateinit var appContainer: AppContainer
    private var startVpnFromTileRequested by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        appContainer = (application as NetMergeProApplication).container
        consumeTileExtra(intent)

        setContent {
            val preferences by appContainer.preferencesRepository.preferences
                .collectAsStateWithLifecycle(initialValue = NetMergePreferences())

            NetMergeProTheme(
                themeMode = preferences.themeMode,
                dynamicColor = preferences.dynamicColorEnabled
            ) {
                NetMergeAppShell(
                    appContainer = appContainer,
                    startVpnFromTileRequested = startVpnFromTileRequested,
                    onConsumeTileVpnRequest = { startVpnFromTileRequested = false }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        consumeTileExtra(intent)
    }

    private fun consumeTileExtra(intent: Intent?) {
        if (intent?.getBooleanExtra(NetMergeTileService.EXTRA_START_VPN_FROM_TILE, false) == true) {
            intent.removeExtra(NetMergeTileService.EXTRA_START_VPN_FROM_TILE)
            startVpnFromTileRequested = true
        }
    }

    override fun onStart() {
        super.onStart()
        appContainer.networkManager.startMonitoring()
    }

    override fun onStop() {
        if (!appContainer.vpnManager.vpnState.value.isActiveOrTransitioning) {
            appContainer.networkManager.stopMonitoring()
        }
        super.onStop()
    }
}

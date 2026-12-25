package com.nextgenfix.netmergepro.service

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.nextgenfix.netmergepro.MainActivity
import com.nextgenfix.netmergepro.NetMergeProApplication
import com.nextgenfix.netmergepro.R
import com.nextgenfix.netmergepro.model.VpnStatus
import com.nextgenfix.netmergepro.vpn.engine.VpnLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Pure decision helper for [NetMergeTileService] so Quick Settings behavior can be
 * thoroughly unit-tested without requiring system UI binder calls.
 */
object QuickSettingsTileLogic {
    fun resolveTileState(status: VpnStatus): Int = when (status) {
        VpnStatus.CONNECTED, VpnStatus.STARTING -> Tile.STATE_ACTIVE
        VpnStatus.ERROR -> Tile.STATE_UNAVAILABLE
        VpnStatus.DISCONNECTED, VpnStatus.REQUESTING_PERMISSION, VpnStatus.STOPPING -> Tile.STATE_INACTIVE
    }

    fun shouldStopOnClick(status: VpnStatus): Boolean =
        status == VpnStatus.CONNECTED || status == VpnStatus.STARTING
}

/**
 * Android Quick Settings Tile for starting/stopping the NetMergePro VPN.
 * Users must manually add this tile from the Android Quick Settings editor.
 * Always routes consent-required starts through [MainActivity] so Android's
 * official VPN consent dialog is never bypassed.
 */
class NetMergeTileService : TileService() {

    private var tileScope: CoroutineScope? = null
    private var observerJob: Job? = null

    override fun onStartListening() {
        super.onStartListening()
        val manager = appContainerOrNull()?.vpnManager ?: run {
            applyTile(VpnStatus.DISCONNECTED)
            return
        }
        applyTile(manager.vpnState.value.status)

        observerJob?.cancel()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        tileScope = scope
        observerJob = scope.launch {
            manager.vpnState.collect { state ->
                applyTile(state.status)
            }
        }
    }

    override fun onStopListening() {
        observerJob?.cancel()
        observerJob = null
        tileScope?.cancel()
        tileScope = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        val manager = appContainerOrNull()?.vpnManager ?: return
        val status = manager.vpnState.value.status

        if (QuickSettingsTileLogic.shouldStopOnClick(status)) {
            VpnLog.i("Quick Settings tile requested STOP_VPN")
            manager.stopVpn()
            return
        }

        val consentIntent = manager.prepareVpnIntent()
        if (consentIntent != null) {
            VpnLog.i("Quick Settings tile requires VPN consent; launching MainActivity")
            launchMainActivity(startFromTile = true)
            return
        }

        VpnLog.i("Quick Settings tile requested START_VPN")
        val result = manager.startVpn()
        if (result !is com.nextgenfix.netmergepro.model.VpnCommandResult.Dispatched &&
            result !is com.nextgenfix.netmergepro.model.VpnCommandResult.AlreadyRunning
        ) {
            launchMainActivity(startFromTile = true)
        }
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun launchMainActivity(startFromTile: Boolean) {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_START_VPN_FROM_TILE, startFromTile)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pendingIntent = android.app.PendingIntent.getActivity(
                this,
                TILE_REQUEST_CODE,
                intent,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
            )
            startActivityAndCollapse(pendingIntent)
        } else {
            // API < 34 lacks the PendingIntent overload; Intent overload is only called on API 29-33.
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun applyTile(status: VpnStatus) {
        val tile = qsTile ?: return
        tile.label = getString(R.string.qs_tile_label)
        tile.state = QuickSettingsTileLogic.resolveTileState(status)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = when (status) {
                VpnStatus.CONNECTED -> getString(R.string.qs_tile_active)
                VpnStatus.STARTING -> getString(R.string.vpn_btn_starting)
                VpnStatus.STOPPING -> getString(R.string.vpn_btn_stopping)
                VpnStatus.REQUESTING_PERMISSION -> getString(R.string.qs_tile_permission_needed)
                VpnStatus.ERROR -> getString(R.string.qs_tile_error)
                VpnStatus.DISCONNECTED -> getString(R.string.qs_tile_inactive)
            }
        }
        tile.updateTile()
    }

    private fun appContainerOrNull() =
        (application as? NetMergeProApplication)?.container

    companion object {
        const val EXTRA_START_VPN_FROM_TILE = "com.nextgenfix.netmergepro.extra.START_VPN_FROM_TILE"
        private const val TILE_REQUEST_CODE = 404
    }
}

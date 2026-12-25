package com.nextgenfix.netmergepro.service

import android.content.Context
import android.content.Intent
import android.net.VpnService
import androidx.core.content.ContextCompat
import com.nextgenfix.netmergepro.model.ActiveConnectionInfo
import com.nextgenfix.netmergepro.model.GoEngineStatus
import com.nextgenfix.netmergepro.model.NetworkType
import com.nextgenfix.netmergepro.model.VpnCommandResult
import com.nextgenfix.netmergepro.model.VpnEngineMetrics
import com.nextgenfix.netmergepro.model.VpnState
import com.nextgenfix.netmergepro.model.VpnStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Coordinates VPN consent, start/stop commands, and real [VpnState] updates
 * between [NetworkVpnService], repositories, and ViewModels.
 *
 * Owned by [com.nextgenfix.netmergepro.AppContainer] — no global mutable static state.
 */
class VpnManager(
    private val context: Context,
    private val vpnPreparer: (Context) -> Intent? = { ctx -> VpnService.prepare(ctx) },
    private val serviceStarter: (Context, Intent) -> Unit = { ctx, intent ->
        ContextCompat.startForegroundService(ctx, intent)
    },
    private val serviceStopper: (Context, Intent) -> Unit = { ctx, intent ->
        ctx.startService(intent)
    },
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private val lock = Any()
    private val _vpnState = MutableStateFlow(VpnState())
    val vpnState: StateFlow<VpnState> = _vpnState.asStateFlow()

    private val _engineMetrics = MutableStateFlow(VpnEngineMetrics())
    val engineMetrics: StateFlow<VpnEngineMetrics> = _engineMetrics.asStateFlow()

    private val _activeConnections = MutableStateFlow<List<ActiveConnectionInfo>>(emptyList())
    val activeConnections: StateFlow<List<ActiveConnectionInfo>> = _activeConnections.asStateFlow()

    private val _vpnThroughputHistory60s = MutableStateFlow<List<com.nextgenfix.netmergepro.model.TrafficDataPoint>>(emptyList())
    val vpnThroughputHistory60s: StateFlow<List<com.nextgenfix.netmergepro.model.TrafficDataPoint>> = _vpnThroughputHistory60s.asStateFlow()

    private val _liveAnalyticsSnapshot = MutableStateFlow<com.nextgenfix.netmergepro.model.UsageAnalyticsSnapshot?>(null)
    val liveAnalyticsSnapshot: StateFlow<com.nextgenfix.netmergepro.model.UsageAnalyticsSnapshot?> = _liveAnalyticsSnapshot.asStateFlow()

    private val _goEngineStatus = MutableStateFlow(GoEngineStatus())
    val goEngineStatus: StateFlow<GoEngineStatus> = _goEngineStatus.asStateFlow()

    @Volatile
    private var sessionCloser: ((String) -> Boolean)? = null

    fun updatePreferredUpstreamType(type: NetworkType?) {
        _engineMetrics.update { it.copy(preferredUpstreamType = type) }
    }

    internal fun updateEngineMetrics(metrics: VpnEngineMetrics) {
        val currentPref = _engineMetrics.value.preferredUpstreamType
        _engineMetrics.value = metrics.copy(preferredUpstreamType = currentPref)
    }

    internal fun updateGoEngineStatus(status: GoEngineStatus) {
        _goEngineStatus.value = status
    }

    internal fun updateActiveConnections(connections: List<ActiveConnectionInfo>) {
        _activeConnections.value = connections
    }

    internal fun updateVpnThroughputHistory(samples: List<com.nextgenfix.netmergepro.model.TrafficDataPoint>) {
        _vpnThroughputHistory60s.value = samples
    }

    internal fun updateLiveAnalyticsSnapshot(snapshot: com.nextgenfix.netmergepro.model.UsageAnalyticsSnapshot?) {
        _liveAnalyticsSnapshot.value = snapshot
    }

    internal fun setSessionCloser(closer: ((String) -> Boolean)?) {
        sessionCloser = closer
    }

    /**
     * Requests safe closure of an eligible active TCP/UDP session in the running VPN engine.
     */
    fun closeActiveConnection(sessionId: String): Boolean {
        return sessionCloser?.invoke(sessionId) ?: false
    }

    internal fun resetEngineMetricsOnStop() {
        val currentPref = _engineMetrics.value.preferredUpstreamType
        _engineMetrics.value = _engineMetrics.value.copy(
            isRunning = false,
            activeTcpConnections = 0,
            activeUdpSessions = 0,
            preferredUpstreamType = currentPref
        )
        _activeConnections.value = emptyList()
        sessionCloser = null
    }

    /**
     * Returns an Android VPN consent [Intent] when user approval is needed,
     * or null if VPN permission is already granted.
     */
    fun prepareVpnIntent(): Intent? {
        return try {
            vpnPreparer(context)
        } catch (ex: RuntimeException) {
            setErrorState(ex.message ?: "Unable to prepare VPN permission.")
            null
        }
    }

    fun onRequestingPermission() {
        synchronized(lock) {
            _vpnState.update {
                it.copy(
                    status = VpnStatus.REQUESTING_PERMISSION,
                    errorMessage = null
                )
            }
        }
    }

    fun onPermissionDenied(message: String = "VPN permission was denied.") {
        synchronized(lock) {
            _vpnState.update {
                it.copy(
                    status = VpnStatus.DISCONNECTED,
                    sessionName = null,
                    interfaceAddress = null,
                    connectedSinceEpochMs = null,
                    errorMessage = message
                )
            }
        }
    }

    fun onPermissionRevoked(message: String = "VPN permission was revoked by the system or another VPN app.") {
        synchronized(lock) {
            _vpnState.update {
                it.copy(
                    status = VpnStatus.ERROR,
                    sessionName = null,
                    interfaceAddress = null,
                    connectedSinceEpochMs = null,
                    errorMessage = message
                )
            }
        }
    }

    fun onNotificationPermissionResult(granted: Boolean) {
        synchronized(lock) {
            _vpnState.update {
                it.copy(notificationPermissionDenied = !granted)
            }
        }
    }

    fun clearError() {
        synchronized(lock) {
            _vpnState.update { current ->
                if (current.status == VpnStatus.ERROR) {
                    current.copy(status = VpnStatus.DISCONNECTED, errorMessage = null)
                } else {
                    current.copy(errorMessage = null)
                }
            }
        }
    }

    /**
     * Starts [NetworkVpnService] only after confirming VPN permission is granted.
     */
    fun startVpn(): VpnCommandResult {
        synchronized(lock) {
            val current = _vpnState.value.status
            if (current == VpnStatus.CONNECTED || current == VpnStatus.STARTING) {
                return VpnCommandResult.AlreadyRunning
            }
            if (current == VpnStatus.STOPPING) {
                return VpnCommandResult.Failed("VPN is currently stopping. Please wait.")
            }
        }

        val consentIntent = try {
            vpnPreparer(context)
        } catch (ex: RuntimeException) {
            val msg = ex.message ?: "Failed to check VPN permission."
            setErrorState(msg)
            return VpnCommandResult.Failed(msg)
        }

        if (consentIntent != null) {
            onRequestingPermission()
            return VpnCommandResult.PermissionRequired
        }

        synchronized(lock) {
            _vpnState.update {
                it.copy(
                    status = VpnStatus.STARTING,
                    errorMessage = null
                )
            }
        }

        val startIntent = Intent(context, NetworkVpnService::class.java).apply {
            action = NetworkVpnService.ACTION_START
        }

        return try {
            serviceStarter(context, startIntent)
            VpnCommandResult.Dispatched
        } catch (ex: Exception) {
            val msg = ex.message ?: "Unable to start VPN foreground service."
            setErrorState(msg)
            VpnCommandResult.Failed(msg)
        }
    }

    /**
     * Stops [NetworkVpnService] safely, guarding against repeated stop requests.
     */
    fun stopVpn(): VpnCommandResult {
        synchronized(lock) {
            val current = _vpnState.value.status
            if (current == VpnStatus.DISCONNECTED || current == VpnStatus.REQUESTING_PERMISSION) {
                _vpnState.update {
                    it.copy(
                        status = VpnStatus.DISCONNECTED,
                        sessionName = null,
                        interfaceAddress = null,
                        connectedSinceEpochMs = null
                    )
                }
                return VpnCommandResult.AlreadyStopped
            }
            if (current == VpnStatus.STOPPING) {
                return VpnCommandResult.AlreadyStopped
            }
            _vpnState.update {
                it.copy(
                    status = VpnStatus.STOPPING,
                    errorMessage = null
                )
            }
        }

        val stopIntent = Intent(context, NetworkVpnService::class.java).apply {
            action = NetworkVpnService.ACTION_STOP
        }

        return try {
            serviceStopper(context, stopIntent)
            VpnCommandResult.Dispatched
        } catch (_: Exception) {
            // If service is already dead or cannot be delivered, reset cleanly so UI is not stuck.
            onServiceStopped()
            VpnCommandResult.AlreadyStopped
        }
    }

    // ---- Service lifecycle callbacks (invoked exclusively by NetworkVpnService) ----

    internal fun onServiceStarting() {
        synchronized(lock) {
            _vpnState.update {
                it.copy(
                    status = VpnStatus.STARTING,
                    errorMessage = null
                )
            }
        }
    }

    internal fun onServiceConnected(sessionName: String, interfaceAddress: String) {
        synchronized(lock) {
            _vpnState.update {
                it.copy(
                    status = VpnStatus.CONNECTED,
                    sessionName = sessionName,
                    interfaceAddress = interfaceAddress,
                    errorMessage = null,
                    connectedSinceEpochMs = clockMs()
                )
            }
        }
    }

    internal fun onServiceStopping() {
        synchronized(lock) {
            _vpnState.update {
                it.copy(status = VpnStatus.STOPPING)
            }
        }
    }

    internal fun onServiceStopped() {
        synchronized(lock) {
            _vpnState.update {
                it.copy(
                    status = VpnStatus.DISCONNECTED,
                    sessionName = null,
                    interfaceAddress = null,
                    connectedSinceEpochMs = null
                )
            }
        }
        resetEngineMetricsOnStop()
    }

    internal fun onServiceError(message: String) {
        setErrorState(message)
    }

    /**
     * Handles unexpected service destruction without clobbering an explicit ERROR message.
     */
    internal fun onServiceDestroyed() {
        synchronized(lock) {
            val current = _vpnState.value
            if (current.status == VpnStatus.STARTING ||
                current.status == VpnStatus.CONNECTED ||
                current.status == VpnStatus.STOPPING
            ) {
                _vpnState.value = current.copy(
                    status = VpnStatus.DISCONNECTED,
                    sessionName = null,
                    interfaceAddress = null,
                    connectedSinceEpochMs = null
                )
            }
        }
        resetEngineMetricsOnStop()
    }

    private fun setErrorState(message: String) {
        synchronized(lock) {
            _vpnState.update {
                it.copy(
                    status = VpnStatus.ERROR,
                    sessionName = null,
                    interfaceAddress = null,
                    connectedSinceEpochMs = null,
                    errorMessage = message
                )
            }
        }
        _engineMetrics.update {
            it.copy(
                isRunning = false,
                activeTcpConnections = 0,
                activeUdpSessions = 0,
                lastError = message
            )
        }
    }
}

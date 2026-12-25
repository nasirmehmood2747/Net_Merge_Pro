package com.nextgenfix.netmergepro

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import com.nextgenfix.netmergepro.model.VpnCommandResult
import com.nextgenfix.netmergepro.model.VpnStatus
import com.nextgenfix.netmergepro.service.NetworkVpnService
import com.nextgenfix.netmergepro.service.VpnManager
import com.nextgenfix.netmergepro.service.VpnNotificationHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VpnInfrastructureTest {

    private fun app(): NetMergeProApplication =
        ApplicationProvider.getApplicationContext()

    @Test
    fun vpnManager_requiresPermissionBeforeStartingService() {
        var serviceStartCalls = 0
        val manager = VpnManager(
            context = app(),
            vpnPreparer = { Intent("android.net.vpn.REQUEST_CONSENT") },
            serviceStarter = { _, _ -> serviceStartCalls++ },
            serviceStopper = { _, _ -> }
        )

        assertEquals(VpnStatus.DISCONNECTED, manager.vpnState.value.status)

        val result = manager.startVpn()
        assertEquals(VpnCommandResult.PermissionRequired, result)
        assertEquals(VpnStatus.REQUESTING_PERMISSION, manager.vpnState.value.status)
        assertEquals(0, serviceStartCalls)

        manager.onPermissionDenied("User declined VPN")
        assertEquals(VpnStatus.DISCONNECTED, manager.vpnState.value.status)
        assertEquals("User declined VPN", manager.vpnState.value.errorMessage)
    }

    @Test
    fun vpnManager_handlesStartConnectDuplicateStartAndRepeatedStop() {
        var startIntentAction: String? = null
        var startCalls = 0
        var stopIntentAction: String? = null
        var stopCalls = 0

        val manager = VpnManager(
            context = app(),
            vpnPreparer = { null }, // Already granted
            serviceStarter = { _, intent ->
                startCalls++
                startIntentAction = intent.action
            },
            serviceStopper = { _, intent ->
                stopCalls++
                stopIntentAction = intent.action
            },
            clockMs = { 99_000L }
        )

        val startResult = manager.startVpn()
        assertEquals(VpnCommandResult.Dispatched, startResult)
        assertEquals(NetworkVpnService.ACTION_START, startIntentAction)
        assertEquals(VpnStatus.STARTING, manager.vpnState.value.status)
        assertEquals(1, startCalls)

        // Duplicate start while STARTING must be ignored.
        assertEquals(VpnCommandResult.AlreadyRunning, manager.startVpn())
        assertEquals(1, startCalls)

        // Service only transitions to CONNECTED once TUN is established.
        manager.onServiceConnected(
            sessionName = NetworkVpnService.SESSION_NAME,
            interfaceAddress = NetworkVpnService.TUN_INTERFACE_CIDR
        )
        assertEquals(VpnStatus.CONNECTED, manager.vpnState.value.status)
        assertEquals(NetworkVpnService.TUN_INTERFACE_CIDR, manager.vpnState.value.interfaceAddress)
        assertEquals(99_000L, manager.vpnState.value.connectedSinceEpochMs)

        // Duplicate start while CONNECTED must be ignored.
        assertEquals(VpnCommandResult.AlreadyRunning, manager.startVpn())
        assertEquals(1, startCalls)

        // Stop dispatches ACTION_STOP once.
        assertEquals(VpnCommandResult.Dispatched, manager.stopVpn())
        assertEquals(NetworkVpnService.ACTION_STOP, stopIntentAction)
        assertEquals(VpnStatus.STOPPING, manager.vpnState.value.status)
        assertEquals(1, stopCalls)

        // Repeated stop while STOPPING is ignored.
        assertEquals(VpnCommandResult.AlreadyStopped, manager.stopVpn())
        assertEquals(1, stopCalls)

        manager.onServiceStopped()
        assertEquals(VpnStatus.DISCONNECTED, manager.vpnState.value.status)
        assertNull(manager.vpnState.value.interfaceAddress)

        // Repeated stop after DISCONNECTED is ignored.
        assertEquals(VpnCommandResult.AlreadyStopped, manager.stopVpn())
        assertEquals(1, stopCalls)
    }

    @Test
    fun vpnManager_handlesStartFailureRevocationAndNotificationDenial() {
        val manager = VpnManager(
            context = app(),
            vpnPreparer = { null },
            serviceStarter = { _, _ -> throw IllegalStateException("Foreground service blocked") },
            serviceStopper = { _, _ -> }
        )

        manager.onNotificationPermissionResult(granted = false)
        assertTrue(manager.vpnState.value.notificationPermissionDenied)

        val result = manager.startVpn()
        assertTrue(result is VpnCommandResult.Failed)
        assertEquals(VpnStatus.ERROR, manager.vpnState.value.status)
        assertEquals("Foreground service blocked", manager.vpnState.value.errorMessage)

        // Unexpected destroy must NOT wipe out an explicit ERROR message.
        manager.onServiceDestroyed()
        assertEquals(VpnStatus.ERROR, manager.vpnState.value.status)

        manager.onPermissionRevoked("Revoked by system")
        assertEquals(VpnStatus.ERROR, manager.vpnState.value.status)
        assertEquals("Revoked by system", manager.vpnState.value.errorMessage)
    }

    @Test
    fun networkVpnService_handlesPermissionDeniedAndNullTunEstablishment() {
        val manager = app().container.vpnManager
        manager.clearError()

        val controller = Robolectric.buildService(NetworkVpnService::class.java)
        val service = controller.create().get()
        service.foregroundPromoter = { _, _ -> }

        // Case 1: Permission missing when service receives ACTION_START.
        service.permissionGrantedCheck = { false }
        service.tunEstablisher = { throw AssertionError("Should not establish without permission") }

        val startIntent = Intent(app(), NetworkVpnService::class.java).apply {
            action = NetworkVpnService.ACTION_START
        }
        service.onStartCommand(startIntent, 0, 1)
        assertEquals(VpnStatus.ERROR, manager.vpnState.value.status)
        assertNotNull(manager.vpnState.value.errorMessage)

        // Case 2: Permission granted, upstream exists, but Builder.establish() returns null.
        val stubUpstream = stubUpstreamProvider()
        service.permissionGrantedCheck = { true }
        service.upstreamProviderOverride = stubUpstream
        service.tunEstablisher = { null }
        service.onStartCommand(startIntent, 0, 2)
        assertEquals(VpnStatus.ERROR, manager.vpnState.value.status)
        assertTrue(manager.vpnState.value.errorMessage!!.contains("null"))

        // Case 3: No active upstream network -> fails fast before establishing TUN routes.
        service.upstreamProviderOverride = object : com.nextgenfix.netmergepro.vpn.engine.UpstreamNetworkProvider {
            override fun currentUpstream() = null
        }
        service.tunEstablisher = { throw AssertionError("Should not establish TUN without upstream") }
        service.onStartCommand(startIntent, 0, 3)
        assertEquals(VpnStatus.ERROR, manager.vpnState.value.status)
        assertTrue(manager.vpnState.value.errorMessage!!.contains("upstream", ignoreCase = true))

        controller.destroy()
    }

    @Test
    fun networkVpnService_rollsBackTunWhenForwardingEngineFailsToStart() {
        val manager = app().container.vpnManager
        manager.clearError()

        val controller = Robolectric.buildService(NetworkVpnService::class.java)
        val service = controller.create().get()
        val pipe = ParcelFileDescriptor.createPipe()
        val fakeTun = pipe[0]
        pipe[1].close()
        var stopCalled = false

        service.foregroundPromoter = { _, _ -> }
        service.permissionGrantedCheck = { true }
        service.upstreamProviderOverride = stubUpstreamProvider()
        service.tunEstablisher = { fakeTun }
        service.engineFactory = { _, _, _ ->
            object : com.nextgenfix.netmergepro.vpn.engine.VpnForwardingEngineContract {
                override val metrics = kotlinx.coroutines.flow.MutableStateFlow(
                    com.nextgenfix.netmergepro.model.VpnEngineMetrics()
                )
                override fun start() = Result.failure<Unit>(IllegalStateException("Engine init boom"))
                override fun stop() {
                    stopCalled = true
                }
                override fun onUpstreamNetworkLost(networkId: String) {}
                override fun onUpstreamChanged(summary: com.nextgenfix.netmergepro.model.UpstreamNetworkSummary?) {}
            }
        }

        val startIntent = Intent(app(), NetworkVpnService::class.java).apply {
            action = NetworkVpnService.ACTION_START
        }
        service.onStartCommand(startIntent, 0, 1)

        assertEquals(VpnStatus.ERROR, manager.vpnState.value.status)
        assertTrue(manager.vpnState.value.errorMessage!!.contains("Engine init boom"))
        assertTrue("Engine stop must run during rollback", stopCalled)
        assertFalse("TUN FD must be closed during rollback to remove routes", fakeTun.fileDescriptor.valid())

        controller.destroy()
    }

    @Test
    fun networkVpnService_establishesTunPreventsDuplicatesCleansUpAndHandlesRevoke() {
        val manager = app().container.vpnManager
        manager.clearError()

        val controller = Robolectric.buildService(NetworkVpnService::class.java)
        val service = controller.create().get()
        var establishCalls = 0
        var engineStarts = 0
        var engineStops = 0
        val pipe = ParcelFileDescriptor.createPipe()
        val fakeTun = pipe[0]
        pipe[1].close()

        val fakeMetrics = kotlinx.coroutines.flow.MutableStateFlow(
            com.nextgenfix.netmergepro.model.VpnEngineMetrics()
        )
        service.foregroundPromoter = { _, _ -> }
        service.permissionGrantedCheck = { true }
        service.upstreamProviderOverride = stubUpstreamProvider()
        service.tunEstablisher = {
            establishCalls++
            fakeTun
        }
        service.engineFactory = { _, _, _ ->
            object : com.nextgenfix.netmergepro.vpn.engine.VpnForwardingEngineContract {
                override val metrics = fakeMetrics
                override fun start(): Result<Unit> {
                    engineStarts++
                    fakeMetrics.value = fakeMetrics.value.copy(isRunning = true, packetsReceived = 5L)
                    return Result.success(Unit)
                }
                override fun stop() {
                    engineStops++
                    fakeMetrics.value = fakeMetrics.value.copy(isRunning = false)
                }
                override fun onUpstreamNetworkLost(networkId: String) {}
                override fun onUpstreamChanged(summary: com.nextgenfix.netmergepro.model.UpstreamNetworkSummary?) {}
            }
        }

        val startIntent = Intent(app(), NetworkVpnService::class.java).apply {
            action = NetworkVpnService.ACTION_START
        }
        val stopIntent = Intent(app(), NetworkVpnService::class.java).apply {
            action = NetworkVpnService.ACTION_STOP
        }

        service.onStartCommand(startIntent, 0, 1)
        assertEquals(VpnStatus.CONNECTED, manager.vpnState.value.status)
        assertEquals(NetworkVpnService.TUN_INTERFACE_CIDR, manager.vpnState.value.interfaceAddress)
        assertEquals(1, establishCalls)
        assertEquals(1, engineStarts)

        // Repeated start while already established must not recreate TUN or engine.
        service.onStartCommand(startIntent, 0, 2)
        assertEquals(1, establishCalls)
        assertEquals(1, engineStarts)

        // Stop closes descriptor, stops engine, and resets state cleanly.
        service.onStartCommand(stopIntent, 0, 3)
        assertEquals(VpnStatus.DISCONNECTED, manager.vpnState.value.status)
        assertEquals(1, engineStops)
        assertFalse(fakeTun.fileDescriptor.valid())

        // Repeated stop is safe.
        service.onStartCommand(stopIntent, 0, 4)
        assertEquals(VpnStatus.DISCONNECTED, manager.vpnState.value.status)

        // Test process recreation with null intent stays DISCONNECTED.
        service.onStartCommand(null, 0, 5)
        assertEquals(VpnStatus.DISCONNECTED, manager.vpnState.value.status)

        // Test onRevoke transitions cleanly to ERROR.
        service.onRevoke()
        assertEquals(VpnStatus.ERROR, manager.vpnState.value.status)

        controller.destroy()
    }

    @Test
    fun notificationHelper_createsChannelAndShowsStopActionOnlyWhileActive() {
        val context = app()
        VpnNotificationHelper.ensureChannel(context)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        assertNotNull(nm.getNotificationChannel(VpnNotificationHelper.CHANNEL_ID))

        val connectedNotif = VpnNotificationHelper.buildNotification(context, VpnStatus.CONNECTED)
        assertEquals(1, connectedNotif.actions?.size ?: 0)
        assertEquals("Stop", connectedNotif.actions?.first()?.title)

        val stoppedNotif = VpnNotificationHelper.buildNotification(context, VpnStatus.DISCONNECTED)
        assertEquals(0, stoppedNotif.actions?.size ?: 0)
    }

    private fun stubUpstreamProvider(): com.nextgenfix.netmergepro.vpn.engine.UpstreamNetworkProvider {
        val summary = com.nextgenfix.netmergepro.model.UpstreamNetworkSummary(
            networkId = "net-wifi-1",
            networkType = com.nextgenfix.netmergepro.model.NetworkType.WIFI,
            interfaceName = "wlan0",
            ipv4DnsServers = listOf("8.8.8.8"),
            isValidated = true,
            isDefaultNetwork = true
        )
        val binding = com.nextgenfix.netmergepro.vpn.engine.UpstreamBinding(
            summary = summary,
            tcpBinder = {},
            udpBinder = {}
        )
        return object : com.nextgenfix.netmergepro.vpn.engine.UpstreamNetworkProvider {
            override fun currentUpstream() = binding
        }
    }
}

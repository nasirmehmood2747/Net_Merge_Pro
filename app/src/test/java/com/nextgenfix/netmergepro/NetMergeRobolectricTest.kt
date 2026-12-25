package com.nextgenfix.netmergepro

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.test.core.app.ApplicationProvider
import com.nextgenfix.netmergepro.model.ConnectionState
import com.nextgenfix.netmergepro.model.LoadBalancingMode
import com.nextgenfix.netmergepro.model.MergeEngineState
import com.nextgenfix.netmergepro.model.NetworkType
import com.nextgenfix.netmergepro.model.ThemeMode
import com.nextgenfix.netmergepro.networking.AndroidNetworkMonitor
import com.nextgenfix.netmergepro.networking.EngineControlResult
import com.nextgenfix.netmergepro.networking.NetworkManager
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NetMergeRobolectricTest {

    private fun app(): NetMergeProApplication =
        ApplicationProvider.getApplicationContext()

    @Test
    fun appNameMatchesNetMergePro() {
        assertEquals("NetMergePro", app().getString(R.string.app_name))
    }

    @Test
    fun phaseOneEngineRemainsUnavailable() = runTest {
        val container = app().container
        assertEquals(
            MergeEngineState.PHASE1_UNAVAILABLE,
            container.networkRepository.engineState.value
        )
        val startResult = container.networkRepository.requestStartMerging()
        assertTrue(startResult is EngineControlResult.Unavailable)
    }

    @Test
    fun preferencesPersistThemeAndMode() = runTest {
        val container = app().container

        container.preferencesRepository.setThemeMode(ThemeMode.LIGHT)
        container.preferencesRepository.setLoadBalancingMode(LoadBalancingMode.STABILITY)

        val stored = container.preferencesRepository.preferences.first()
        assertEquals(ThemeMode.LIGHT, stored.themeMode)
        assertEquals(LoadBalancingMode.STABILITY, stored.loadBalancingMode)
    }

    @Test
    fun androidNetworkMonitor_detectsWifiAndUpdatesStateFlowAndDisconnects() = runTest {
        val context = app()
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val shadowCm = shadowOf(cm)

        val activeNetwork = cm.activeNetwork
        val capabilities = ShadowNetworkCapabilities.newInstance()
        val shadowCaps = shadowOf(capabilities)
        shadowCaps.addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        shadowCaps.addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowCaps.addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        if (activeNetwork != null) {
            shadowCm.setNetworkCapabilities(activeNetwork, capabilities)
        }

        val monitor = AndroidNetworkMonitor(
            context = context,
            clockMs = { 12345L },
            ioDispatcher = UnconfinedTestDispatcher(testScheduler)
        )
        val manager = NetworkManager(monitor)

        // Calling start twice must not register duplicate callbacks.
        manager.startMonitoring()
        manager.startMonitoring()

        val initialInterfaces = manager.interfaceStatuses.first()
        val initialSummary = manager.trafficSummary.first()

        if (activeNetwork != null) {
            val wifi = initialInterfaces.first { it.type == NetworkType.WIFI }
            assertEquals(ConnectionState.CONNECTED, wifi.connectionState)
            assertTrue(wifi.hasInternetCapability)
            assertTrue(wifi.isInternetValidated)
            assertEquals(1, initialSummary.activeNetworkCount)
            assertNull(wifi.downloadBps)
            assertNull(wifi.uploadBps)
        }

        // Simulate Wi-Fi losing internet capability -> AVAILABLE (not DISCONNECTED yet).
        if (activeNetwork != null) {
            val noInternetCaps = ShadowNetworkCapabilities.newInstance()
            shadowOf(noInternetCaps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            shadowCm.setNetworkCapabilities(activeNetwork, noInternetCaps)
            manager.refresh()

            val afterCapDrop = manager.interfaceStatuses.first()
            val wifiAvailable = afterCapDrop.first { it.type == NetworkType.WIFI }
            assertEquals(ConnectionState.AVAILABLE, wifiAvailable.connectionState)

            // Simulate full disconnect by removing all networks from ConnectivityManager.
            shadowCm.clearAllNetworks()
            manager.refresh()

            val afterDisconnect = manager.interfaceStatuses.first()
            val wifiAfter = afterDisconnect.first { it.type == NetworkType.WIFI }
            assertEquals(ConnectionState.DISCONNECTED, wifiAfter.connectionState)
            assertEquals(0, manager.trafficSummary.first().activeNetworkCount)
        }

        manager.stopMonitoring()
    }

    @Test
    fun androidNetworkMonitor_handlesStopIdempotently() = runTest {
        val monitor = AndroidNetworkMonitor(
            context = app(),
            ioDispatcher = UnconfinedTestDispatcher(testScheduler)
        )
        val manager = NetworkManager(monitor)
        manager.startMonitoring()
        manager.stopMonitoring()
        manager.stopMonitoring()
        assertTrue(manager.interfaceStatuses.first().size == NetworkType.entries.size)
    }
}

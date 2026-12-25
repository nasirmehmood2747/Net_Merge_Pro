package com.nextgenfix.netmergepro

import android.telephony.TelephonyManager
import com.nextgenfix.netmergepro.model.ConnectionState
import com.nextgenfix.netmergepro.model.DetectedNetwork
import com.nextgenfix.netmergepro.model.NetworkType
import com.nextgenfix.netmergepro.networking.NetworkClassifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkDetectionUnitTest {

    @Test
    fun classifyTransportFlags_identifiesWifiCellularEthernetAndIgnoresPureVpn() {
        assertEquals(
            NetworkType.WIFI,
            NetworkClassifier.classifyTransportFlags(hasWifi = true, hasCellular = false, hasEthernet = false)
        )
        assertEquals(
            NetworkType.MOBILE,
            NetworkClassifier.classifyTransportFlags(hasWifi = false, hasCellular = true, hasEthernet = false)
        )
        assertEquals(
            NetworkType.ETHERNET,
            NetworkClassifier.classifyTransportFlags(hasWifi = false, hasCellular = false, hasEthernet = true)
        )
        assertNull(
            NetworkClassifier.classifyTransportFlags(
                hasWifi = false,
                hasCellular = false,
                hasEthernet = false,
                isVpn = true
            )
        )
        assertNull(
            NetworkClassifier.classifyTransportFlags(
                hasWifi = true,
                hasCellular = false,
                hasEthernet = false,
                isVpn = true
            )
        )
        assertNull(
            NetworkClassifier.classifyTransportFlags(
                hasWifi = false,
                hasCellular = true,
                hasEthernet = false,
                isVpn = true
            )
        )
        assertNull(
            NetworkClassifier.classifyTransportFlags(
                hasWifi = false,
                hasCellular = false,
                hasEthernet = true,
                isVpn = true
            )
        )
    }

    @Test
    fun resolveConnectionState_distinguishesCapabilityFromValidation() {
        assertEquals(
            ConnectionState.CONNECTED,
            NetworkClassifier.resolveConnectionState(
                hasInternetCapability = true,
                isInternetValidated = true
            )
        )
        assertEquals(
            ConnectionState.CONNECTED_NO_INTERNET,
            NetworkClassifier.resolveConnectionState(
                hasInternetCapability = true,
                isInternetValidated = false
            )
        )
        assertEquals(
            ConnectionState.AVAILABLE,
            NetworkClassifier.resolveConnectionState(
                hasInternetCapability = false,
                isInternetValidated = false
            )
        )
    }

    @Test
    fun sanitizeSsid_handlesPrivacyRestrictionsAndQuotes() {
        val (valid, validRestricted) = NetworkClassifier.sanitizeSsid("\"Office-5G\"")
        assertEquals("Office-5G", valid)
        assertFalse(validRestricted)

        val (hidden, hiddenRestricted) = NetworkClassifier.sanitizeSsid("<unknown ssid>")
        assertNull(hidden)
        assertTrue(hiddenRestricted)

        val (empty, emptyRestricted) = NetworkClassifier.sanitizeSsid("")
        assertNull(empty)
        assertFalse(emptyRestricted)

        val (missing, missingRestricted) = NetworkClassifier.sanitizeSsid(null)
        assertNull(missing)
        assertFalse(missingRestricted)
    }

    @Test
    fun formatCellularTechnology_mapsKnownTypesAndReturnsNullForUnknown() {
        assertEquals("5G NR", NetworkClassifier.formatCellularTechnology(TelephonyManager.NETWORK_TYPE_NR))
        assertEquals("4G / LTE", NetworkClassifier.formatCellularTechnology(TelephonyManager.NETWORK_TYPE_LTE))
        assertEquals("3G", NetworkClassifier.formatCellularTechnology(TelephonyManager.NETWORK_TYPE_UMTS))
        assertNull(NetworkClassifier.formatCellularTechnology(TelephonyManager.NETWORK_TYPE_UNKNOWN))
    }

    @Test
    fun aggregateMultipleSimultaneousNetworks_countsOnlyValidatedAsActive() {
        val wifi = DetectedNetwork(
            networkId = "100",
            networkType = NetworkType.WIFI,
            connectionState = ConnectionState.CONNECTED,
            hasInternetCapability = true,
            isInternetValidated = true,
            isDefaultNetwork = true,
            interfaceName = "wlan0",
            ssid = "StudioWiFi",
            linkSpeedMbps = 866,
            lastUpdatedEpochMs = 10L
        )
        val mobile = DetectedNetwork(
            networkId = "101",
            networkType = NetworkType.MOBILE,
            connectionState = ConnectionState.CONNECTED_NO_INTERNET,
            hasInternetCapability = true,
            isInternetValidated = false,
            isDefaultNetwork = false,
            interfaceName = "rmnet_data0",
            carrierName = null,
            networkTechnology = null,
            lastUpdatedEpochMs = 20L
        )
        val ethernet = DetectedNetwork(
            networkId = "102",
            networkType = NetworkType.ETHERNET,
            connectionState = ConnectionState.AVAILABLE,
            hasInternetCapability = false,
            isInternetValidated = false,
            isDefaultNetwork = false,
            interfaceName = "eth0",
            lastUpdatedEpochMs = 30L
        )

        val aggregated = NetworkClassifier.aggregateInterfaceStatuses(listOf(wifi, mobile, ethernet))
        val summary = NetworkClassifier.buildTrafficSummary(aggregated)

        assertEquals(3, aggregated.size)
        assertEquals(1, summary.activeNetworkCount)
        assertEquals(1, summary.connectedNoInternetCount)
        assertEquals(ConnectionState.CONNECTED, summary.overallState)
        assertNull(summary.downloadBps)
        assertNull(summary.uploadBps)

        val wifiUi = aggregated.first { it.type == NetworkType.WIFI }
        assertTrue(wifiUi.isDefaultNetwork)
        assertEquals("StudioWiFi", wifiUi.ssid)
        assertEquals("wlan0", wifiUi.interfaceName)

        val mobileUi = aggregated.first { it.type == NetworkType.MOBILE }
        assertFalse(mobileUi.isDefaultNetwork)
        assertNull(mobileUi.carrierName)
        assertNull(mobileUi.networkTechnology)
        assertEquals(ConnectionState.CONNECTED_NO_INTERNET, mobileUi.connectionState)

        val ethUi = aggregated.first { it.type == NetworkType.ETHERNET }
        assertEquals(ConnectionState.AVAILABLE, ethUi.connectionState)
        assertEquals("eth0", ethUi.interfaceName)
    }

    @Test
    fun aggregateDisconnectionAndRestoration_updatesStateAccurately() {
        val disconnected = NetworkClassifier.aggregateInterfaceStatuses(emptyList())
        val disconnectedSummary = NetworkClassifier.buildTrafficSummary(disconnected)
        assertEquals(0, disconnectedSummary.activeNetworkCount)
        assertEquals(ConnectionState.DISCONNECTED, disconnectedSummary.overallState)
        assertTrue(disconnected.all { it.connectionState == ConnectionState.DISCONNECTED })

        val restoredEth = DetectedNetwork(
            networkId = "205",
            networkType = NetworkType.ETHERNET,
            connectionState = ConnectionState.CONNECTED,
            hasInternetCapability = true,
            isInternetValidated = true,
            isDefaultNetwork = true,
            interfaceName = "eth0",
            lastUpdatedEpochMs = 50L
        )
        val restored = NetworkClassifier.aggregateInterfaceStatuses(listOf(restoredEth))
        val restoredSummary = NetworkClassifier.buildTrafficSummary(restored)
        assertEquals(1, restoredSummary.activeNetworkCount)
        assertEquals(ConnectionState.CONNECTED, restoredSummary.overallState)
        assertEquals(
            ConnectionState.CONNECTED,
            restored.first { it.type == NetworkType.ETHERNET }.connectionState
        )
    }

    @Test
    fun aggregatePermissionRequired_propagatesHonestState() {
        val interfaces = NetworkClassifier.aggregateInterfaceStatuses(
            detectedNetworks = emptyList(),
            globalErrorState = ConnectionState.PERMISSION_REQUIRED
        )
        val summary = NetworkClassifier.buildTrafficSummary(
            interfaces = interfaces,
            globalErrorState = ConnectionState.PERMISSION_REQUIRED
        )
        assertEquals(ConnectionState.PERMISSION_REQUIRED, summary.overallState)
        assertTrue(interfaces.all { it.connectionState == ConnectionState.PERMISSION_REQUIRED })
        assertEquals(0, summary.activeNetworkCount)
    }
}

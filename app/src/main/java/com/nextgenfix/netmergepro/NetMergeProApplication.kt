package com.nextgenfix.netmergepro

import android.app.Application
import android.content.Context
import com.nextgenfix.netmergepro.data.preferences.NetMergePreferencesDataSource
import com.nextgenfix.netmergepro.data.preferences.netMergeDataStore
import com.nextgenfix.netmergepro.data.repository.DefaultNetworkRepository
import com.nextgenfix.netmergepro.data.repository.DefaultPreferencesRepository
import com.nextgenfix.netmergepro.data.repository.NetworkRepository
import com.nextgenfix.netmergepro.data.repository.PreferencesRepository
import com.nextgenfix.netmergepro.networking.AndroidInstalledAppSource
import com.nextgenfix.netmergepro.networking.AndroidNetworkMonitor
import com.nextgenfix.netmergepro.networking.InstalledAppSource
import com.nextgenfix.netmergepro.networking.LoadBalancerEngine
import com.nextgenfix.netmergepro.networking.NetworkManager
import com.nextgenfix.netmergepro.networking.NetworkMonitor
import com.nextgenfix.netmergepro.networking.PhaseOneLoadBalancerEngine
import com.nextgenfix.netmergepro.service.VpnManager

/**
 * Simple manual dependency container keeping a single DataStore, network monitor,
 * and VPN manager across the entire app lifecycle.
 */
class AppContainer(context: Context) {
    private val appContext = context.applicationContext

    private val preferencesDataSource: NetMergePreferencesDataSource by lazy {
        NetMergePreferencesDataSource(appContext.netMergeDataStore)
    }

    val preferencesRepository: PreferencesRepository by lazy {
        DefaultPreferencesRepository(preferencesDataSource)
    }

    private val networkMonitor: NetworkMonitor by lazy {
        AndroidNetworkMonitor(appContext)
    }

    val networkManager: NetworkManager by lazy {
        NetworkManager(networkMonitor)
    }

    val vpnManager: VpnManager by lazy {
        VpnManager(appContext)
    }

    val installedAppSource: InstalledAppSource by lazy {
        AndroidInstalledAppSource(appContext)
    }

    private val loadBalancerEngine: LoadBalancerEngine by lazy {
        PhaseOneLoadBalancerEngine()
    }

    val networkRepository: NetworkRepository by lazy {
        DefaultNetworkRepository(
            networkManager = networkManager,
            vpnManager = vpnManager,
            loadBalancerEngine = loadBalancerEngine,
            preferencesRepository = preferencesRepository
        )
    }
}

/**
 * Application entry point owning the singleton [AppContainer].
 */
class NetMergeProApplication : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
    }
}

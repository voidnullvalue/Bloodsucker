package com.bloodsucker.home

import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import android.util.Log
import com.bloodsucker.home.data.HomeRepository

class BloodsuckerApp : Application() {
    val repository by lazy { HomeRepository(this) }

    private var defaultNetwork: Network? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    override fun onCreate() {
        super.onCreate()
        val appRepository = repository
        val connectivity = getSystemService(ConnectivityManager::class.java) ?: return
        defaultNetwork = connectivity.activeNetwork
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (defaultNetwork != network) {
                    defaultNetwork = network
                    appRepository.onNetworkAvailable()
                }
            }

            override fun onLost(network: Network) {
                // Android may report the old default network lost after the new
                // default network is already available. Do not retire the new link.
                if (defaultNetwork == network) {
                    defaultNetwork = null
                    appRepository.onNetworkLost()
                }
            }
        }

        try {
            connectivity.registerDefaultNetworkCallback(callback)
            networkCallback = callback
        } catch (failure: RuntimeException) {
            Log.w("BloodsuckerNetwork", "Unable to register network callback; MQTT retry loop remains active", failure)
        }
    }
}

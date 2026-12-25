package com.nuvio.app.features.player

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.first

/** Only register while a failed player is waiting for Android to validate its default route. */
internal actual object PlaybackConnectivity : RecoveryNetwork {
    private val manager get() = PlayerSettingsStorage.applicationContext()
        ?.getSystemService(ConnectivityManager::class.java)

    override fun online(): Boolean {
        val service = manager ?: return !isNetworkOffline()
        val caps = service.getNetworkCapabilities(service.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    override suspend fun awaitOnline() {
        val service = manager ?: return
        callbackFlow {
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    if (online()) trySend(Unit)
                }
            }
            service.registerDefaultNetworkCallback(callback)
            if (online()) trySend(Unit)
            awaitClose { service.unregisterNetworkCallback(callback) }
        }.first()
    }
}

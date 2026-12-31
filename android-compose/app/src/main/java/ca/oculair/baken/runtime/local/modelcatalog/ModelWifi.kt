package ca.oculair.baken.runtime.local.modelcatalog

import android.content.Context
import android.net.ConnectivityManager
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.first

internal fun Context.wifiNetwork(): android.net.Network? {
    val manager = getSystemService(ConnectivityManager::class.java) ?: return null
    return manager.activeNetwork?.takeIf {
        val caps = manager.getNetworkCapabilities(it)
        caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true &&
            caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }
}

internal suspend fun Context.awaitModelWifi() {
    val manager = getSystemService(ConnectivityManager::class.java) ?: kotlinx.coroutines.awaitCancellation()
    callbackFlow<Unit> {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: android.net.Network, caps: android.net.NetworkCapabilities) {
                if (wifiNetwork() != null) trySend(Unit)
            }
        }
        manager.registerDefaultNetworkCallback(callback)
        if (wifiNetwork() != null) trySend(Unit)
        awaitClose { manager.unregisterNetworkCallback(callback) }
    }.first()
}

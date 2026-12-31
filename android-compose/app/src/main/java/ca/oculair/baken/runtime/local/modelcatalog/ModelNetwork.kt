package ca.oculair.baken.runtime.local.modelcatalog

import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.first
import android.content.Context
import android.net.ConnectivityManager
import android.net.ConnectivityManager.NetworkCallback
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET
import android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED
import android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN

/** Observe both layers, but always open the download on the active route, never around the VPN. */
internal class ModelNetwork(private val changed: () -> Unit) : NetworkCallback() {
    override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) = changed()
    override fun onLost(network: Network) = changed()

    companion object {
        fun route(context: Context): Network? {
            val manager = context.getSystemService(ConnectivityManager::class.java) ?: return null
            val active = manager.activeNetwork ?: return null
            val caps = manager.getNetworkCapabilities(active) ?: return null
            val links = if (caps.needsUnderlay()) manager.links() else emptyList()
            return active.takeIf { accepts(caps, links) }
        }

        private fun NetworkCapabilities.needsUnderlay() =
            !hasCapability(NET_CAPABILITY_NOT_METERED) && hasTransport(NetworkCapabilities.TRANSPORT_VPN)

        fun accepts(active: NetworkCapabilities, links: List<NetworkCapabilities>): Boolean {
            if (!active.needsUnderlay()) return active.hasCapability(NET_CAPABILITY_NOT_METERED)
            val matching = links.filter { link ->
                link.hasCapability(NET_CAPABILITY_NOT_VPN) && link.hasCapability(NET_CAPABILITY_INTERNET) &&
                    transports.any { active.hasTransport(it) && link.hasTransport(it) }
            }
            return matching.isNotEmpty() && matching.all { it.hasCapability(NET_CAPABILITY_NOT_METERED) }
        }

        private val transports = listOf(
            NetworkCapabilities.TRANSPORT_WIFI,
            NetworkCapabilities.TRANSPORT_CELLULAR,
            NetworkCapabilities.TRANSPORT_ETHERNET,
        )

        @Suppress("DEPRECATION")
        private fun ConnectivityManager.links() = allNetworks.mapNotNull { getNetworkCapabilities(it) }
    }

    internal suspend fun Context.awaitModelWifi() {
        val manager = getSystemService(ConnectivityManager::class.java) ?: kotlinx.coroutines.awaitCancellation()
        callbackFlow<Unit> {
            val check: () -> Unit = { if (ModelNetwork.route(this@awaitModelWifi) != null) trySend(Unit) }
            val active = ModelNetwork(check)
            val underlying = ModelNetwork(check)
            manager.registerDefaultNetworkCallback(active)
            try {
                manager.registerNetworkCallback(android.net.NetworkRequest.Builder().build(), underlying)
                check()
                awaitClose { manager.unregisterNetworkCallback(underlying) }
            } finally {
                manager.unregisterNetworkCallback(active)
            }
        }.first()
    }
}

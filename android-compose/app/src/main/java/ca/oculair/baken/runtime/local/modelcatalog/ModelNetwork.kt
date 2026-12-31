package ca.oculair.baken.runtime.local.modelcatalog

import android.content.Context
import android.net.ConnectivityManager
import android.net.ConnectivityManager.NetworkCallback
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET
import android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED
import android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN
import android.os.Build

/** Observe both layers, but always open the download on the active route, never around the VPN. */
internal class ModelNetwork(private val changed: () -> Unit) : NetworkCallback() {
    override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) = changed()
    override fun onLost(network: Network) = changed()

    companion object {
        fun route(context: Context): Network? {
            val manager = context.getSystemService(ConnectivityManager::class.java) ?: return null
            val active = manager.activeNetwork ?: return null
            val caps = manager.getNetworkCapabilities(active) ?: return null
            val vpn = !caps.hasCapability(NET_CAPABILITY_NOT_VPN)
            val costs = if (vpn) manager.underlyingCosts(caps) else emptyList()
            return active.takeIf { accepts(vpn, caps.hasCapability(NET_CAPABILITY_NOT_METERED), costs) }
        }

        fun accepts(vpn: Boolean, free: Boolean, underlying: List<Boolean>): Boolean =
            if (vpn && underlying.isNotEmpty()) underlying.all { it } else free

        @Suppress("DEPRECATION")
        private fun ConnectivityManager.underlyingCosts(caps: NetworkCapabilities): List<Boolean> {
            val routes = if (Build.VERSION.SDK_INT >= 31) caps.underlyingNetworks else null
            // Older Android hides VPN associations. Do not guess between differently priced links.
            return (routes ?: allNetworks.toList()).mapNotNull { getNetworkCapabilities(it) }
                .filter { it.hasCapability(NET_CAPABILITY_NOT_VPN) && it.hasCapability(NET_CAPABILITY_INTERNET) }
                .map { it.hasCapability(NET_CAPABILITY_NOT_METERED) }
        }
    }
}

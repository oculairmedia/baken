package ca.oculair.baken.data.node.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.flow.map

/** The Android process's [PlatformSignals]: the app's foreground state and its default network's changes. */
object ProcessPlatformSignals {
    /**
     * Foreground follows [ProcessLifecycleOwner] (started means some activity is visible); network
     * changes are the default network becoming available or lost. Without a connectivity service
     * the node simply hears no network changes.
     */
    fun of(context: Context): PlatformSignals {
        val process = ProcessLifecycleOwner.get().lifecycle
        val connectivity = context.applicationContext.getSystemService(ConnectivityManager::class.java)
        return PlatformSignals(
            foreground = foregroundSignals(process.currentStateFlow.map { it.isAtLeast(Lifecycle.State.STARTED) }),
            networkChanges = networkChangeSignals<Network?> { onChange -> connectivity?.watchDefaultNetwork(onChange) ?: {} },
        )
    }

    private fun ConnectivityManager.watchDefaultNetwork(onChange: (Network?) -> Unit): () -> Unit {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = onChange(network)

            override fun onLost(network: Network) = onChange(null)
        }
        onChange(activeNetwork)
        registerDefaultNetworkCallback(callback)
        return { unregisterNetworkCallback(callback) }
    }
}

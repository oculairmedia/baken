package ca.oculair.baken.ui.screens.pairing

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import ca.oculair.baken.data.pairing.nearby.NearbyHostDiscovery
import ca.oculair.baken.data.pairing.nearby.NearbyHostDiscoveryEvent
import ca.oculair.baken.data.pairing.nearby.NearbyHostDiscoveryPort
import ca.oculair.baken.data.pairing.nearby.NearbyHostDiscoverySubscription
import ca.oculair.baken.data.pairing.nearby.NearbyJoinService
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/** Android owns the multicast socket. Only browse during an explicit, bounded search. */
internal class AndroidJoinDiscovery(private val context: Context) : NearbyHostDiscoveryPort {
    override suspend fun startSearch(durationMs: Int): NearbyHostDiscoverySubscription {
        require(durationMs in NearbyHostDiscovery.MIN_SEARCH_MS..NearbyHostDiscovery.MAX_SEARCH_MS)
        return Browse(checkNotNull(context.getSystemService(NsdManager::class.java)), durationMs).apply {
            start()
        }
    }
}

private class Browse(private val nsd: NsdManager, durationMs: Int) :
    NearbyHostDiscoverySubscription, NsdManager.DiscoveryListener {
    private val deadline = TimeSource.Monotonic.markNow() + durationMs.milliseconds
    private val services = Channel<NsdServiceInfo>(capacity = 16)

    fun start() = nsd.discoverServices(NearbyJoinService.TYPE, NsdManager.PROTOCOL_DNS_SD, this)

    // Older Android releases allow only one outstanding resolve. Serialize even when callbacks arrive in a burst.
    override suspend fun next(): NearbyHostDiscoveryEvent? = withTimeoutOrNull(-deadline.elapsedNow()) {
        var found: NearbyHostDiscoveryEvent? = null
        while (found == null) {
            val service = services.receiveCatching().getOrNull() ?: break
            val result = Resolution()
            nsd.resolveService(service, result)
            found = result.awaitHost()
        }
        found
    }

    override suspend fun close() {
        services.cancel()
        runCatching { nsd.stopServiceDiscovery(this) }
    }

    override fun onServiceFound(info: NsdServiceInfo) {
        services.trySend(info)
    }

    override fun onStartDiscoveryFailed(type: String, error: Int) { services.close() }
    override fun onStopDiscoveryFailed(type: String, error: Int) { services.close() }
    override fun onDiscoveryStopped(type: String) { services.close() }
    override fun onDiscoveryStarted(type: String) = Unit
    override fun onServiceLost(info: NsdServiceInfo) = Unit
}

private class Resolution : NsdManager.ResolveListener {
    private val result = kotlinx.coroutines.CompletableDeferred<NsdServiceInfo?>()

    override fun onResolveFailed(info: NsdServiceInfo, error: Int) { result.complete(null) }
    override fun onServiceResolved(info: NsdServiceInfo) { result.complete(info) }

    suspend fun awaitHost(): NearbyHostDiscoveryEvent? {
        val info = result.await() ?: return null
        val candidate = NearbyJoinService.resolve(info.attributes, info.host, info.port) ?: return null
        return NearbyHostDiscoveryEvent.Discovered(candidate)
    }
}

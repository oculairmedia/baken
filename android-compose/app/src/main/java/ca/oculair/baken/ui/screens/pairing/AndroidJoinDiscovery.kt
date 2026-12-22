package ca.oculair.baken.ui.screens.pairing

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import ca.oculair.baken.data.pairing.nearby.NearbyHostDiscovery
import ca.oculair.baken.data.pairing.nearby.NearbyHostDiscoveryEvent
import ca.oculair.baken.data.pairing.nearby.NearbyHostDiscoveryPort
import ca.oculair.baken.data.pairing.nearby.NearbyHostDiscoverySubscription
import ca.oculair.baken.data.pairing.nearby.NearbyJoinService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** Android owns the multicast socket. Only browse during an explicit, bounded search. */
internal class AndroidJoinDiscovery(
    private val context: Context,
    private val handler: Handler = Handler(Looper.getMainLooper()),
) : NearbyHostDiscoveryPort {
    override suspend fun startSearch(durationMs: Int): NearbyHostDiscoverySubscription {
        require(durationMs in NearbyHostDiscovery.MIN_SEARCH_MS..NearbyHostDiscovery.MAX_SEARCH_MS)
        val owner = currentCoroutineContext()
        owner.ensureActive()
        val nsd = checkNotNull(context.getSystemService(NsdManager::class.java))
        val deadline = TimeSource.Monotonic.markNow() + durationMs.milliseconds
        val multicast = BrowseMulticast(handler)
        val browse = Browse(nsd, deadline, multicast)
        multicast.acquire(context, deadline, owner[Job])
        return runCatching {
            owner.ensureActive()
            browse.start()
            browse
        }.onFailure { multicast.release() }.getOrThrow()
    }

    /** Some Wi-Fi chipsets filter mDNS replies even though NSD sent its query. NSD still works without Wi-Fi. */
    private class BrowseMulticast(private val handler: Handler) {
        private var lock: WifiManager.MulticastLock? = null
        private var cancellation: DisposableHandle? = null
        private val expiry = Runnable { release() }

        @Synchronized
        fun acquire(context: Context, deadline: TimeMark, owner: Job?) {
            runCatching {
                val wifi = context.getSystemService(WifiManager::class.java) ?: return
                val multicast = wifi.createMulticastLock("Baken:JoinDiscovery")
                multicast.setReferenceCounted(false)
                lock = multicast
                multicast.acquire()
                // A delayed callback bounds the lock even between next() calls, without keeping the caller's Job alive.
                if (!handler.postDelayed(expiry, (-deadline.elapsedNow()).inWholeMilliseconds)) release()
                if (lock != null) cancellation = owner?.invokeOnCompletion { cause -> if (cause != null) release() }
            }.onFailure { failure ->
                release()
                if (failure is CancellationException || failure !is RuntimeException) throw failure
                // Missing service, rejected permission or device lock limit: fall back to ordinary NSD.
            }
        }

        // Android callbacks, timeout, cancellation and close may race.
        @Synchronized
        fun release() {
            val multicast = lock ?: return
            lock = null
            handler.removeCallbacks(expiry)
            cancellation?.dispose()
            cancellation = null
            runCatching { if (multicast.isHeld) multicast.release() }
        }
    }

    private class Browse(private val nsd: NsdManager, private val deadline: TimeMark, private val multicast: BrowseMulticast) :
        NearbyHostDiscoverySubscription, NsdManager.DiscoveryListener {
        private val services = Channel<NsdServiceInfo>(capacity = 16)

        fun start() = nsd.discoverServices(NearbyJoinService.TYPE, NsdManager.PROTOCOL_DNS_SD, this)

        // Older Android releases allow only one outstanding resolve. Serialize even when callbacks arrive in a burst.
        override suspend fun next(): NearbyHostDiscoveryEvent? {
            var event: NearbyHostDiscoveryEvent? = null
            try {
                event = withTimeoutOrNull(-deadline.elapsedNow()) {
                    var found: NearbyHostDiscoveryEvent? = null
                    while (found == null) {
                        val service = services.receiveCatching().getOrNull() ?: break
                        val result = Resolution()
                        nsd.resolveService(service, result)
                        found = result.awaitHost()
                    }
                    found
                }
                return event
            } finally {
                if (event == null) multicast.release()
            }
        }

        override suspend fun close() {
            services.cancel()
            runCatching { nsd.stopServiceDiscovery(this) }
            multicast.release()
        }

        override fun onServiceFound(info: NsdServiceInfo) {
            services.trySend(info)
        }

        private fun finish() {
            services.close()
            multicast.release()
        }

        override fun onStartDiscoveryFailed(type: String, error: Int) = finish()
        override fun onStopDiscoveryFailed(type: String, error: Int) = finish()
        override fun onDiscoveryStopped(type: String) = finish()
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
}

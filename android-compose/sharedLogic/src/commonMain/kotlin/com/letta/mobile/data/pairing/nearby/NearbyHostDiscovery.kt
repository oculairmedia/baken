package com.letta.mobile.data.pairing.nearby

import com.letta.mobile.data.transport.identity.TransportPeerId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A candidate reported by the native `_irohv1._udp.local.` browse API. */
data class NearbyHost(val peer: TransportPeerId, val dialAddress: String)

/**
 * The intentionally small common seam over `Endpoint.startMdnsScan`.
 *
 * Implementations must use the native binding's bounded scan and pass through
 * its events; discovery is not a pairing, a trust decision, or a connection.
 */
interface NearbyHostDiscoveryPort {
    suspend fun startSearch(durationMs: Int): NearbyHostDiscoverySubscription
}

interface NearbyHostDiscoverySubscription {
    suspend fun next(): NearbyHostDiscoveryEvent?
    suspend fun close()
}

sealed interface NearbyHostDiscoveryEvent {
    data class Discovered(val host: NearbyHost) : NearbyHostDiscoveryEvent
    data class Expired(val peer: TransportPeerId) : NearbyHostDiscoveryEvent
}

sealed interface NearbyHostDiscoveryState {
    data object Idle : NearbyHostDiscoveryState
    data class Searching(val hosts: List<NearbyHost>) : NearbyHostDiscoveryState
    data class Selected(val host: NearbyHost) : NearbyHostDiscoveryState
    data object Unavailable : NearbyHostDiscoveryState
}

/**
 * Explicit, bounded nearby-host search for the pairing screen.
 *
 * A selection only identifies the host whose invite the user may scan or paste.
 * It deliberately has no path to [PairingFlow.confirm], host persistence, or
 * admin RPC; QR and manual pairing remain the only trust path.
 */
class NearbyHostDiscovery(private val port: NearbyHostDiscoveryPort?) {
    private var subscription: NearbyHostDiscoverySubscription? = null
    /** Invalidates in-flight `next` calls when a search is superseded or closed. */
    private var searchGeneration = 0
    private val candidates = LinkedHashMap<TransportPeerId, NearbyHost>()
    private val _state = MutableStateFlow<NearbyHostDiscoveryState>(NearbyHostDiscoveryState.Idle)
    val state: StateFlow<NearbyHostDiscoveryState> = _state.asStateFlow()

    /** Starts a user-requested search, cancelling and clearing any preceding one. */
    suspend fun search(durationMs: Int): NearbyHostDiscoveryState {
        require(durationMs in MIN_SEARCH_MS..MAX_SEARCH_MS) { "mDNS search duration must be 1..30000 ms" }
        val generation = ++searchGeneration
        closeSubscription()
        if (generation != searchGeneration) return _state.value
        candidates.clear()
        val started = tryStart(durationMs)
        if (generation != searchGeneration) {
            if (started != null) closeSubscription(started)
            return _state.value
        }
        if (started == null) return NearbyHostDiscoveryState.Unavailable.also { _state.value = it }
        subscription = started
        return NearbyHostDiscoveryState.Searching(emptyList()).also { _state.value = it }
    }

    private suspend fun tryStart(durationMs: Int): NearbyHostDiscoverySubscription? = try {
        port?.startSearch(durationMs)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    /** Consumes one native event. A null stream completion expires this search's candidates. */
    suspend fun next(): NearbyHostDiscoveryState {
        val active = subscription ?: return _state.value
        val generation = searchGeneration
        var terminal: NearbyHostDiscoveryState = NearbyHostDiscoveryState.Idle
        val event = try {
            active.next()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            terminal = NearbyHostDiscoveryState.Unavailable
            null
        }
        if (generation != searchGeneration || active !== subscription) return _state.value
        if (event == null) {
            finishSearch(generation, terminal)
        } else {
            updateCandidates(event)
            publishUnlessSelected(NearbyHostDiscoveryState.Searching(candidates.values.toList()))
        }
        return _state.value
    }

    private suspend fun finishSearch(generation: Int, terminal: NearbyHostDiscoveryState) {
        closeSubscription()
        if (generation != searchGeneration) return
        candidates.clear()
        publishUnlessSelected(terminal)
    }

    private fun publishUnlessSelected(next: NearbyHostDiscoveryState) {
        if (_state.value !is NearbyHostDiscoveryState.Selected) _state.value = next
    }

    private fun updateCandidates(event: NearbyHostDiscoveryEvent) {
        when (event) {
            is NearbyHostDiscoveryEvent.Discovered -> if (candidates.size < MAX_CANDIDATES && event.host.peer !in candidates) {
                candidates[event.host.peer] = event.host
            }
            is NearbyHostDiscoveryEvent.Expired -> candidates.remove(event.peer)
        }
    }

    /** Selects a visible candidate for the UI; it never dials, trusts, or saves it. */
    fun select(peer: TransportPeerId): NearbyHostDiscoveryState {
        val host = candidates[peer] ?: return _state.value
        return NearbyHostDiscoveryState.Selected(host).also { _state.value = it }
    }

    /** Cancels discovery when the screen closes; stale stream events cannot survive it. */
    suspend fun close() {
        val generation = ++searchGeneration
        closeSubscription()
        if (generation != searchGeneration) return
        candidates.clear()
        _state.value = NearbyHostDiscoveryState.Idle
    }

    private suspend fun closeSubscription() {
        val previous = subscription ?: return
        subscription = null
        closeSubscription(previous)
    }

    private suspend fun closeSubscription(previous: NearbyHostDiscoverySubscription) {
        try {
            previous.close()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Closing a failed browse must not prevent later searches.
        }
    }

    companion object {
        const val MIN_SEARCH_MS = 1
        const val MAX_SEARCH_MS = 30_000
        const val MAX_CANDIDATES = 64
    }
}

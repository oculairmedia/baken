package com.letta.mobile.data.pairing.nearby

import computer.iroh.Endpoint
import computer.iroh.EndpointOptions
import computer.iroh.MdnsMode
import computer.iroh.RelayMode
import computer.iroh.presetMinimal
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Opt-in discovery uses a short-lived, non-advertising endpoint, never the paired session key. */
val nativeNearbyDiscovery: NearbyHostDiscoveryPort? = BrowseOnlyPort {
    Endpoint.bind(EndpointOptions(preset = presetMinimal(), relayMode = RelayMode.disabled(), mdnsMode = MdnsMode.LOOKUP_CLIENT))
}

internal class BrowseOnlyPort(private val bind: suspend () -> Endpoint) : NearbyHostDiscoveryPort {
    override suspend fun startSearch(durationMs: Int): NearbyHostDiscoverySubscription {
        require(durationMs in NearbyHostDiscovery.MIN_SEARCH_MS..NearbyHostDiscovery.MAX_SEARCH_MS)
        val endpoint = bind()
        var handedOff = false
        try {
            val scan = IrohNearbyHostDiscoveryPort(endpoint).startSearch(durationMs)
            val owned = OwnedScan(endpoint, scan)
            handedOff = true
            return owned
        } finally {
            if (!handedOff) endpoint.releaseBrowseEndpoint()
        }
    }
}

private class OwnedScan(
    private val endpoint: Endpoint,
    private val scan: NearbyHostDiscoverySubscription,
) : NearbyHostDiscoverySubscription by scan {
    override suspend fun close() {
        try {
            scan.close()
        } finally {
            endpoint.releaseBrowseEndpoint()
        }
    }
}

private suspend fun Endpoint.releaseBrowseEndpoint() = withContext(NonCancellable) {
    try {
        shutdown()
    } finally {
        destroy()
    }
}

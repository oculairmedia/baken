package ca.oculair.baken.data.pairing.nearby

import ca.oculair.baken.data.transport.identity.TransportPeerId
import computer.iroh.Endpoint
import computer.iroh.EndpointAddr
import computer.iroh.EndpointId
import computer.iroh.MdnsEvent
import computer.iroh.MdnsSubscription
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Optional native mDNS adapter. It only exposes bounded discovery hints; it
 * never dials, trusts, pairs, persists, or otherwise activates a candidate.
 */
internal class IrohNearbyHostDiscoveryPort(
    private val endpoint: Endpoint,
) : NearbyHostDiscoveryPort {
    override suspend fun startSearch(durationMs: Int): NearbyHostDiscoverySubscription {
        require(durationMs in NearbyHostDiscovery.MIN_SEARCH_MS..NearbyHostDiscovery.MAX_SEARCH_MS) {
            "mDNS search duration must be 1..30000 ms"
        }
        return IrohNearbyHostDiscoverySubscription(endpoint.startMdnsScan(durationMs.toUInt()))
    }
}

private class IrohNearbyHostDiscoverySubscription(
    private val native: MdnsSubscription,
) : NearbyHostDiscoverySubscription {
    override suspend fun next(): NearbyHostDiscoveryEvent? {
        while (true) {
            val event = native.next() ?: return null
            event.consume()?.let { return it }
        }
    }

    override suspend fun close() {
        withContext(NonCancellable) {
            try {
                native.shutdown()
            } finally {
                native.destroy()
            }
        }
    }
}

private fun MdnsEvent.consume(): NearbyHostDiscoveryEvent? = try {
    when (this) {
        is MdnsEvent.Discovered -> addr.toNearbyHost()?.let { NearbyHostDiscoveryEvent.Discovered(it) }
        is MdnsEvent.Expired -> NearbyHostDiscoveryEvent.Expired(id.toPeerIdentity())
    }
} finally {
    // The event owns addr or the expired id, but not the handle returned by addr.id().
    destroy()
}

private fun EndpointAddr.toNearbyHost(): NearbyHost? {
    val peer = id().use { it.toPeerIdentity() }
    val address = directAddresses().firstOrNull(::isUsableDirectAddress)
    return address?.let { NearbyHost(peer = peer, dialAddress = it) }
}

private fun EndpointId.toPeerIdentity() = TransportPeerId(toBytes().toHex())

private fun isUsableDirectAddress(address: String): Boolean {
    val trimmed = address.trim()
    val separator = trimmed.lastIndexOf(':')
    if (separator <= 0 || separator == trimmed.lastIndex) return false
    val port = trimmed.substring(separator + 1).toIntOrNull() ?: return false
    if (port !in 1..65_535) return false
    val host = trimmed.substring(0, separator).removePrefix("[").removeSuffix("]")
    return host.isNotEmpty() && host != "0.0.0.0" && host != "::"
}

private fun ByteArray.toHex(): String = joinToString(separator = "") { byte ->
    (byte.toInt() and 0xff).toString(16).padStart(2, '0')
}

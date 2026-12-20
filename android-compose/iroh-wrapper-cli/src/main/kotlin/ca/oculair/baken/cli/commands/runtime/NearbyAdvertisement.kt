package ca.oculair.baken.cli.commands.runtime

import ca.oculair.baken.data.controller.node.iroh.IrohNodeEndpoint
import ca.oculair.baken.data.pairing.join.JoinNodeId
import ca.oculair.baken.data.pairing.nearby.NearbyJoinService
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import javax.jmdns.JmDNS
import javax.jmdns.ServiceInfo
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch

/** Advertise only the operator-selected LAN, never every bridge, tunnel or VPN on a multi-homed host. */
internal fun WrapperHostResources.announceNearby(endpoint: IrohNodeEndpoint, pairingEnabled: Boolean) {
    if (!pairingEnabled || System.getenv("BAKEN_NEARBY_JOIN") != "1") return
    val network = System.getenv("BAKEN_NEARBY_JOIN_INTERFACE") ?: return
    nearbyAdvertisement = scope.launch {
        runCatching { publish(endpoint, network) }.onFailure {
            if (it !is kotlinx.coroutines.CancellationException) {
                println("[iroh-app-server] Nearby join advertisement unavailable: ${it.javaClass.simpleName}")
            }
        }
    }
}

private suspend fun publish(endpoint: IrohNodeEndpoint, network: String) {
    val lan = NetworkInterface.getByName(network).inetAddresses.toList().first { it is Inet4Address && it.isSiteLocalAddress }
    val id = checkNotNull(JoinNodeId.parse(endpoint.nodeIdHex()))
    val info = checkNotNull(nearbyServiceInfo(id, lan, endpoint.addr().directAddresses()))
    JmDNS.create(lan, "baken-${id.hex.take(12)}").use { publisher ->
        publisher.registerService(info)
        println("[iroh-app-server] Nearby join advertised on $network UDP ${info.port}")
        awaitCancellation()
    }
}

internal fun nearbyServiceInfo(id: JoinNodeId, lan: InetAddress, addresses: List<String>): ServiceInfo? {
    val address = addresses.firstOrNull { it.substringBefore(':') == lan.hostAddress } ?: return null
    val port = address.substringAfter(':').toIntOrNull() ?: return null
    if (port !in 1..65535) return null
    return ServiceInfo.create("${NearbyJoinService.TYPE}.local.", "Baken", port, 0, 0, NearbyJoinService.attributes(id))
}

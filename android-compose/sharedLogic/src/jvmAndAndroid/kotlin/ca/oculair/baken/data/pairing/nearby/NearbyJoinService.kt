package ca.oculair.baken.data.pairing.nearby

import ca.oculair.baken.data.pairing.join.JoinNodeId
import ca.oculair.baken.data.transport.identity.TransportPeerId
import java.net.Inet4Address
import java.net.InetAddress

/** DNS-SD hint shared by the wrapper publisher and Android browser. Never use a TXT-supplied address. */
object NearbyJoinService {
    const val TYPE = "_baken-join._udp"
    private const val VERSION = "1"
    private const val MAX_PORT = 65535

    /** The public endpoint ID is the only identity sent on the LAN. */
    fun attributes(id: JoinNodeId): Map<String, String> = mapOf("v" to VERSION, "id" to id.hex)

    /** Only a LAN address from the resolved service, never a WAN, loopback or multicast destination. */
    fun resolve(txt: Map<String, ByteArray?>, address: InetAddress?, port: Int): NearbyHost? {
        if (address !is Inet4Address || !address.isSiteLocalAddress || port !in 1..MAX_PORT) return null
        if (txt["v"]?.decodeToString() != VERSION) return null
        val raw = txt["id"]?.decodeToString().orEmpty()
        val id = JoinNodeId.parse(raw)?.takeIf { it.hex == raw } ?: return null
        return NearbyHost(TransportPeerId(id.hex), "${address.hostAddress}:$port")
    }
}

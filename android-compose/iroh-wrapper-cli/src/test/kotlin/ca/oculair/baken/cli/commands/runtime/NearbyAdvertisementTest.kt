package ca.oculair.baken.cli.commands.runtime

import ca.oculair.baken.data.pairing.join.JoinNodeId
import ca.oculair.baken.data.pairing.nearby.NearbyJoinService
import java.net.InetAddress
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull

class NearbyAdvertisementTest {
    private val id = checkNotNull(JoinNodeId.parse("ab".repeat(32)))
    private val lan = InetAddress.getByName("192.168.1.2")

    @Test
    fun wrapperRecordResolvesToBoundLanEndpointOnly() {
        val info = checkNotNull(nearbyServiceInfo(id, lan, listOf("10.0.0.1:1234", "192.168.1.2:4501")))
        assertEquals("_baken-join._udp.local.", info.type)
        assertEquals(4501, info.port)
        val txt = info.propertyNames.toList().associateWith { info.getPropertyBytes(it) }
        assertEquals(setOf("v", "id"), txt.keys)
        val host = checkNotNull(NearbyJoinService.resolve(txt, lan, info.port))
        assertEquals(id.hex, host.peer.value)
        assertEquals("192.168.1.2:4501", host.dialAddress)
        assertNull(nearbyServiceInfo(id, lan, listOf("10.0.0.1:4501")))
        assertNull(NearbyJoinService.resolve(txt - "id", lan, info.port))
        assertNull(NearbyJoinService.resolve(txt + ("v" to byteArrayOf(50)), lan, info.port))
        assertNull(NearbyJoinService.resolve(txt, InetAddress.getLoopbackAddress(), info.port))
        assertNull(NearbyJoinService.resolve(txt, lan, 0))
    }
}

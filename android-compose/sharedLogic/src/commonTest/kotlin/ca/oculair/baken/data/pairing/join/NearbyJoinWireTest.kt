package ca.oculair.baken.data.pairing.join

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NearbyJoinWireTest {
    private val request = NearbyJoinWire.Request(
        requestId = "6f6b4a2d-0d3e-4f72-9d2f-0b3c73704911",
        requester = checkNotNull(JoinNodeId.parse("11".repeat(32))),
        displayName = "Nearby Browser",
        host = checkNotNull(JoinNodeId.parse("22".repeat(32))),
        nonce = checkNotNull(JoinNonce.parse("AQIDBAUGBwgJCgsMDQ4PEA")),
        createdAtSec = 1_700_000_000,
        expiresAtSec = 1_700_000_090,
        requestedAccess = JoinAccess.DESKTOP,
    )

    @Test
    fun exactRequestAndAcknowledgementFixturesRoundTrip() {
        val requestJson = """{"requestId":"6f6b4a2d-0d3e-4f72-9d2f-0b3c73704911",""" +
            """"requester":{"nodeId":"${"11".repeat(32)}","displayName":"Nearby Browser"},""" +
            """"host":{"nodeId":"${"22".repeat(32)}"},"nonce":"AQIDBAUGBwgJCgsMDQ4PEA",""" +
            """"createdAtSec":1700000000,"expiresAtSec":1700000090,"requestedAccess":"desktop"}"""
        val acknowledgement = NearbyJoinWire.Acknowledgement(request.requestId)
        val acknowledgementJson = """{"accepted":true,"requestId":"6f6b4a2d-0d3e-4f72-9d2f-0b3c73704911"}"""

        assertEquals(requestJson, NearbyJoinWire.encodeRequest(request))
        assertEquals(request, NearbyJoinWire.decodeRequest(requestJson))
        assertEquals(acknowledgementJson, NearbyJoinWire.encodeAcknowledgement(acknowledgement))
        assertEquals(acknowledgement, NearbyJoinWire.decodeAcknowledgement(acknowledgementJson))
    }

    @Test
    fun rejectsMalformedOversizeUnknownAccessAndInvalidLifetime() {
        assertNull(NearbyJoinWire.decodeRequest("not json"))
        assertNull(NearbyJoinWire.decodeRequest(validRequestJson("chat").dropLast(1) + ""","approved":true}"""))
        assertNull(NearbyJoinWire.decodeAcknowledgement("""{"accepted":true,"requestId":"a","grant":"admin"}"""))
        assertNull(NearbyJoinWire.decodeRequest(" ".repeat(NearbyJoinWire.MAX_REQUEST_BYTES + 1)))
        assertNull(NearbyJoinWire.decodeRequest(validRequestJson("unknown")))
        assertNull(NearbyJoinWire.decodeRequest(validRequestJson("desktop", expires = 1_700_000_121)))
        assertNull(NearbyJoinWire.decodeRequest(validRequestJson("desktop", expires = 1_699_999_999)))
        assertNull(NearbyJoinWire.decodeRequest(validRequestJson("desktop", expires = request.createdAtSec)))
        assertNull(NearbyJoinWire.decodeAcknowledgement("""{"accepted":false,"requestId":"${request.requestId}"}"""))
        assertNull(NearbyJoinWire.decodeAcknowledgement(" ".repeat(NearbyJoinWire.MAX_ACK_BYTES + 1)))
    }

    @Test
    fun redactsNonceInRequestRepresentation() {
        val rendered = request.toString()
        assertFalse(rendered.contains(request.nonce.text))
        assertTrue(rendered.contains("nonce=<redacted>"))
    }

    private fun validRequestJson(access: String, expires: Long = request.expiresAtSec): String =
        """{"requestId":"${request.requestId}","requester":{"nodeId":"${request.requester.hex}",""" +
            """"displayName":"${request.displayName}"},"host":{"nodeId":"${request.host.hex}"},""" +
            """"nonce":"${request.nonce.text}","createdAtSec":${request.createdAtSec},""" +
            """"expiresAtSec":$expires,"requestedAccess":"$access"}"""
}

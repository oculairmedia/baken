package com.letta.mobile.data.voice.duplex.wire

import com.letta.mobile.data.serialization.LettaJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The shared fixture of the Alba duplex contract, decoded and re-encoded by the client's codec. */
class AlbaDuplexContractTest {
    private val fixture = LettaJson.wire.parseToJsonElement(albaDuplexContractText).jsonObject

    private fun cases(direction: String): Map<String, JsonObject> =
        fixture[direction]!!.jsonArray.associate { it.jsonObject["name"]!!.jsonPrimitive.content to it.jsonObject }

    private fun message(case: JsonObject): ByteArray {
        val kind = case["kind"]!!.jsonPrimitive.int
        val payload = case["json"]?.toString() ?: case["payload"]!!.jsonPrimitive.content
        return byteArrayOf(kind.toByte()) + payload.encodeToByteArray()
    }

    @Test
    fun everyServerFrameDecodes() {
        val server = cases("serverToClient")
        assertEquals(DuplexFrame.Handshake, DuplexFrameCodec.decode(message(server.getValue("handshake"))))
        val playback = assertIs<DuplexFrame.Event>(DuplexFrameCodec.decode(message(server.getValue("playback")))).event
        assertEquals(DuplexEvent.Playback(PlaybackEpoch(7), 0.08), playback)
        val flush = assertIs<DuplexFrame.Event>(DuplexFrameCodec.decode(message(server.getValue("flush")))).event
        assertEquals(DuplexEvent.Flush(PlaybackEpoch(7), DuplexTurn(3), 1.2, 2.5), flush)
        val helper = assertIs<DuplexFrame.Event>(DuplexFrameCodec.decode(message(server.getValue("helper")))).event
        assertEquals(DuplexEvent.Helper(DuplexTurn(3), HelperStage.PLAYED), helper)
        val lookup = assertIs<DuplexEvent.Delegate>(assertIs<DuplexFrame.Event>(DuplexFrameCodec.decode(message(server.getValue("delegate-lookup")))).event)
        assertEquals(DelegationKind.LOOKUP, lookup.kind)
        val action = assertIs<DuplexEvent.Delegate>(assertIs<DuplexFrame.Event>(DuplexFrameCodec.decode(message(server.getValue("delegate-action")))).event)
        assertEquals(DelegationKind.ACTION, action.kind)
        assertEquals(DuplexTurn(5), action.turn)
        assertTrue(assertIs<DuplexFrame.Error>(DuplexFrameCodec.decode(message(server.getValue("busy")))).busy)
        assertTrue(!assertIs<DuplexFrame.Error>(DuplexFrameCodec.decode(message(server.getValue("setup-error")))).busy)
        assertIs<DuplexFrame.Unknown>(DuplexFrameCodec.decode(message(server.getValue("reserved-control"))))
        assertIs<DuplexFrame.Unknown>(DuplexFrameCodec.decode(message(server.getValue("future-kind"))))
    }

    @Test
    fun clientFramesMatchTheFixture() {
        val client = cases("clientToServer")
        val ack = DuplexFrameCodec.ack(PlaybackAck(PlaybackEpoch(7), 12.48, 12.4, listOf(10.0 to 10.08), 0.32))
        assertEquals(client.getValue("ack")["json"], body(ack))
        assertEquals(8, ack[0].toInt())
        val answer = DuplexFrameCodec.delegateAnswer(DelegationId("d1"), DuplexTurn(4), "Two concerts and a food festival.")
        assertEquals(client.getValue("delegate-answer")["json"], body(answer))
        val error = DuplexFrameCodec.delegateError(DelegationId("d2"), DuplexTurn(5), "run_failed")
        assertEquals(client.getValue("delegate-error")["json"], body(error))
        assertEquals(9, error[0].toInt())
    }

    private fun body(message: ByteArray) = LettaJson.wire.parseToJsonElement(message.copyOfRange(1, message.size).decodeToString())
}

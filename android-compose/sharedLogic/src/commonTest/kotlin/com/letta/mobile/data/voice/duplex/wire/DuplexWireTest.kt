package com.letta.mobile.data.voice.duplex.wire

import com.letta.mobile.data.serialization.LettaJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DuplexWireTest {
    private fun frame(kind: Int, text: String = "") = byteArrayOf(kind.toByte()) + text.encodeToByteArray()

    private fun body(message: ByteArray): JsonObject =
        LettaJson.wire.parseToJsonElement(message.copyOfRange(1, message.size).decodeToString()) as JsonObject

    @Test
    fun theFirstByteIsTheKind() {
        assertEquals(DuplexFrame.Handshake, DuplexFrameCodec.decode(byteArrayOf(0)))
        assertEquals(DuplexFrame.Ping, DuplexFrameCodec.decode(byteArrayOf(6)))
        val audio = assertIs<DuplexFrame.Audio>(DuplexFrameCodec.decode(byteArrayOf(1, 9, 8)))
        assertContentEquals(byteArrayOf(9, 8), audio.bytes)
        assertEquals("hi", assertIs<DuplexFrame.Text>(DuplexFrameCodec.decode(frame(2, "hi"))).text)
        assertTrue(assertIs<DuplexFrame.Error>(DuplexFrameCodec.decode(frame(5, "busy"))).busy)
        assertEquals(false, assertIs<DuplexFrame.Error>(DuplexFrameCodec.decode(frame(5, "Cannot pin 600 frames"))).busy)
        assertNull(DuplexFrameCodec.decode(ByteArray(0)))
    }

    @Test
    fun unknownKindsAreIgnoredNotFatal() {
        assertEquals(DuplexFrame.Unknown(0x03), DuplexFrameCodec.decode(byteArrayOf(3, 1)))
        assertEquals(DuplexFrame.Unknown(0x42), DuplexFrameCodec.decode(byteArrayOf(0x42)))
        assertEquals(DuplexFrame.Unknown(0xFF), DuplexFrameCodec.decode(byteArrayOf(0xFF.toByte())))
        val junk = assertIs<DuplexFrame.Event>(DuplexFrameCodec.decode(frame(7, "{not json")))
        assertEquals(DuplexEvent.Other(null), junk.event)
        assertEquals(DuplexEvent.Other("segment"), parseDuplexEvent("""{"type":"segment","id":3}"""))
    }

    @Test
    fun eventsDecode() {
        assertEquals(DuplexEvent.Playback(PlaybackEpoch(7), 0.08), parseDuplexEvent("""{"type":"playback","epoch":7,"frame_s":0.08}"""))
        assertEquals(
            DuplexEvent.Flush(PlaybackEpoch(7), DuplexTurn(3), 1.2, 2.5),
            parseDuplexEvent("""{"type":"flush","epoch":7,"turn":3,"from":1.2,"to":2.5}"""),
        )
        assertEquals(
            DuplexEvent.Helper(DuplexTurn(4), HelperStage.PLAYED),
            parseDuplexEvent("""{"type":"helper","id":4,"what":"played","kind":"lookup","turn":"words","answer":""}"""),
        )
        val delegate = assertIs<DuplexEvent.Delegate>(
            parseDuplexEvent("""{"type":"delegate","id":"d1","turn":5,"kind":"action","question":"book it"}"""),
        )
        assertEquals(DelegationId("d1"), delegate.id)
        assertEquals(DuplexTurn(5), delegate.turn)
        assertEquals(DelegationKind.ACTION, delegate.kind)
        assertEquals("book it", delegate.question)
        assertTrue("book it" !in delegate.toString(), "the question never prints")
    }

    @Test
    fun clientFramesEncode() {
        val ack = DuplexFrameCodec.ack(PlaybackAck(PlaybackEpoch(7), 12.48, 12.4, listOf(10.0 to 10.08), 0.32))
        assertEquals(DuplexKinds.ACK, ack[0].toInt())
        val json = body(ack)
        assertEquals("7", json["epoch"]!!.jsonPrimitive.content)
        assertEquals(12.48, json["pos"]!!.jsonPrimitive.content.toDouble())
        assertEquals(12.4, json["played"]!!.jsonPrimitive.content.toDouble())
        assertEquals(0.32, json["buf"]!!.jsonPrimitive.content.toDouble())
        assertEquals(10.08, json["drops"]!!.jsonArray[0].jsonArray[1].jsonPrimitive.content.toDouble())

        val answer = DuplexFrameCodec.delegateAnswer(DelegationId("d1"), DuplexTurn(5), "It's sunny.")
        assertEquals(DuplexKinds.DELEGATE_REPLY, answer[0].toInt())
        assertEquals(mapOf("id" to "d1", "turn" to "5", "answer" to "It's sunny."), body(answer).mapValues { it.value.jsonPrimitive.content })
        val error = DuplexFrameCodec.delegateError(DelegationId("d1"), DuplexTurn(5), "run_failed")
        assertEquals("run_failed", body(error)["error"]!!.jsonPrimitive.content)
        assertEquals(DuplexKinds.AUDIO, DuplexFrameCodec.audio(byteArrayOf(1))[0].toInt())
    }

    @Test
    fun opusPacketDurationsFollowTheToc() {
        // CELT 20 ms, one frame (config 31, code 0); SILK 20 ms (config 1); two 10 ms CELT frames (config 30, code 1).
        assertEquals(960, OpusPackets.samples48k(byteArrayOf((31 shl 3).toByte())))
        assertEquals(960, OpusPackets.samples48k(byteArrayOf((1 shl 3).toByte())))
        assertEquals(960, OpusPackets.samples48k(byteArrayOf(((30 shl 3) or 1).toByte())))
        assertEquals(4 * 960, OpusPackets.samples48k(byteArrayOf(((31 shl 3) or 3).toByte(), 4)))
        assertEquals(0, OpusPackets.samples48k(ByteArray(0)))
    }
}

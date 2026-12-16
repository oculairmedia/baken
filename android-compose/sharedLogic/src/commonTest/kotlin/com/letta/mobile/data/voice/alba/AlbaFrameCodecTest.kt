package com.letta.mobile.data.voice.alba

import com.letta.mobile.data.voice.alba.frame.AlbaFrame
import com.letta.mobile.data.voice.alba.frame.AlbaFrameCodec
import com.letta.mobile.data.voice.alba.frame.FlushEvent
import com.letta.mobile.data.voice.alba.frame.HelperEvent
import com.letta.mobile.data.voice.alba.frame.PlaybackAck
import com.letta.mobile.data.voice.alba.frame.PlaybackEvent
import com.letta.mobile.data.voice.alba.frame.StreamRange
import com.letta.mobile.data.voice.alba.frame.UnknownEvent
import com.letta.mobile.data.voice.alba.wire.AlbaText
import com.letta.mobile.data.voice.alba.wire.HelperRequestId
import com.letta.mobile.data.voice.alba.wire.PlaybackEpoch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The duplex frame codec: kinds, events, and everything it does not understand. */
class AlbaFrameCodecTest {
    private val codec = AlbaFrameCodec()

    private fun bytes(kind: Int, text: String) = byteArrayOf(kind.toByte()) + text.encodeToByteArray()

    @Test
    fun anUnknownKindDecodesToUnknownAndKeepsItsPayload() {
        val frame = codec.decode(byteArrayOf(0x42, 1, 2, 3))
        assertIs<AlbaFrame.Unknown>(frame)
        assertEquals(0x42, frame.kind)
        assertEquals(listOf<Byte>(1, 2, 3), frame.payload.toList())
        assertTrue(codec.encode(frame).contentEquals(byteArrayOf(0x42, 1, 2, 3)))
    }

    @Test
    fun anEmptyMessageDecodesToUnknownWithoutThrowing() {
        val frame = codec.decode(ByteArray(0))
        assertIs<AlbaFrame.Unknown>(frame)
        assertEquals(-1, frame.kind)
    }

    @Test
    fun everyKindByteFromTenToTwoFiftyFiveIsUnknown() {
        (0x0A..0xFF).forEach { kind -> assertIs<AlbaFrame.Unknown>(codec.decode(byteArrayOf(kind.toByte(), 7)), "kind $kind") }
    }

    @Test
    fun malformedJsonPayloadsBecomeUnknownNotExceptions() {
        listOf(0x04, 0x07, 0x08, 0x09).forEach { kind ->
            assertIs<AlbaFrame.Unknown>(codec.decode(bytes(kind, "{not json")), "kind $kind garbage")
            assertIs<AlbaFrame.Unknown>(codec.decode(bytes(kind, "[1,2]")), "kind $kind wrong shape")
        }
        assertIs<AlbaFrame.Unknown>(codec.decode(bytes(0x08, """{"epoch":"x","pos":1}""")))
    }

    @Test
    fun anEventWithAnUnknownTypeIsAnUnknownEventNotAFailure() {
        val frame = codec.decode(bytes(0x07, """{"type":"from_the_future","x":1}"""))
        assertIs<AlbaFrame.Event>(frame)
        val event = assertIs<UnknownEvent>(frame.event)
        assertEquals("from_the_future", event.type)
        assertEquals(frame, codec.decode(codec.encode(frame)))
    }

    @Test
    fun anEventWithoutATypeOrWithABrokenBodyIsAnUnknownEvent() {
        assertEquals("", assertIs<UnknownEvent>((codec.decode(bytes(0x07, """{"a":1}""")) as AlbaFrame.Event).event).type)
        val broken = codec.decode(bytes(0x07, """{"type":"flush","epoch":"x"}""")) as AlbaFrame.Event
        assertEquals("flush", assertIs<UnknownEvent>(broken.event).type)
    }

    @Test
    fun knownEventsIgnoreMembersTheyDoNotModel() {
        val frame = codec.decode(bytes(0x07, """{"type":"playback","epoch":7,"frame_s":0.08,"extra":true}""")) as AlbaFrame.Event
        assertEquals(PlaybackEvent(PlaybackEpoch(7), 0.08), frame.event)
    }

    @Test
    fun flushAndHelperEventsEncodeWithTheirTypeAndRoundTrip() {
        listOf(
            FlushEvent(PlaybackEpoch(7), 3, 10.0, 12.4),
            HelperEvent(HelperRequestId(2), "played", "lookup", AlbaText("request"), null),
        ).forEach { event ->
            val frame = AlbaFrame.Event(event)
            val encoded = codec.encode(frame)
            assertEquals(0x07, encoded[0].toInt())
            assertTrue(encoded.decodeToString().contains("\"type\":"))
            assertEquals(frame, codec.decode(encoded))
        }
    }

    @Test
    fun anAckEncodesTheRangesAsNumberPairs() {
        val ack = PlaybackAck(PlaybackEpoch(7), 12.48, 12.4, listOf(StreamRange(10.0, 10.08)), 0.32)
        val encoded = codec.encode(AlbaFrame.Ack(ack))
        assertEquals(0x08, encoded[0].toInt())
        assertTrue(encoded.decodeToString().contains("\"drops\":[[10.0,10.08]]"))
        assertEquals(AlbaFrame.Ack(ack), codec.decode(encoded))
    }

    @Test
    fun textAndErrorFramesCarryUtf8() {
        val text = codec.decode(bytes(0x02, " héllo"))
        assertEquals(AlbaText(" héllo"), assertIs<AlbaFrame.Text>(text).text)
        assertEquals("busy", assertIs<AlbaFrame.Error>(codec.decode(bytes(0x05, "busy"))).message)
        assertTrue("héllo" !in text.toString())
    }

    @Test
    fun theSeedKindIsNotMistakenForADelegateAnswerWhenTheDelegateByteMoves() {
        val moved = AlbaFrameCodec(delegateKind = 0x0A)
        val answer = """{"id":4,"turn":"t","answer":"a"}"""
        assertIs<AlbaFrame.Delegate>(moved.decode(bytes(0x0A, answer)))
        assertIs<AlbaFrame.Unknown>(moved.decode(bytes(0x09, answer)), "0x09 is the seed's byte once the delegate byte moved")
    }
}

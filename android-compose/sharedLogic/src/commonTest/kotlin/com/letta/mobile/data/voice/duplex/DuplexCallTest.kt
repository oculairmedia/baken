package com.letta.mobile.data.voice.duplex

import com.letta.mobile.data.serialization.LettaJson
import com.letta.mobile.data.voice.duplex.wire.DuplexKinds
import com.letta.mobile.data.voice.duplex.wire.HelperStage
import com.letta.mobile.data.voice.duplex.wire.OggOpusMuxer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class DuplexCallTest {
    private val audio = FakeDuplexAudio()
    private val microphone = FakeMicrophone()

    private fun parts(connector: DuplexConnector, answerer: DelegationAnswerer = DelegationAnswerer { "answer" }) =
        DuplexCallParts(connector, "wss://alba.test/api/chat?delegate=client", audio, microphone, answerer)

    private fun TestScope.call(connector: DuplexConnector, answerer: DelegationAnswerer = DelegationAnswerer { "answer" }) =
        DuplexCall(parts(connector, answerer), backgroundScope)

    /** Starts [call] and lets [script] act as the server meanwhile; returns the start's outcome. */
    private fun TestScope.started(call: DuplexCall, script: () -> Unit): DuplexStartFailure? {
        val start = async { call.start() }
        runCurrent()
        script()
        runCurrent()
        return start.getCompleted()
    }

    private fun json(text: String): JsonObject = LettaJson.wire.parseToJsonElement(text) as JsonObject

    @Test
    fun aBusyServerEndsTheAttemptForTheCascade() = runTest {
        val server = FakeDuplexServer()
        val call = call(FakeConnector(server))
        assertEquals(DuplexStartFailure.BUSY, started(call) { server.push(DuplexKinds.ERROR, "busy") })
        assertTrue(server.closed, "the socket is released")
        assertTrue(call.ended.isCompleted)
        assertEquals(0, microphone.opened, "no audio before a handshake")
    }

    @Test
    fun anyOtherSetupErrorAlsoFallsBack() = runTest {
        val server = FakeDuplexServer()
        val call = call(FakeConnector(server))
        assertEquals(DuplexStartFailure.SERVER_ERROR, started(call) { server.push(DuplexKinds.ERROR, "Cannot pin 640 frames into 512") })
        assertTrue(server.closed)
    }

    @Test
    fun noHandshakeWithinFifteenSecondsFallsBack() = runTest {
        val server = FakeDuplexServer()
        val call = call(FakeConnector(server))
        val start = async { call.start() }
        advanceTimeBy(14.seconds)
        runCurrent()
        assertTrue(!start.isCompleted, "still waiting at 14 s")
        advanceTimeBy(2.seconds)
        runCurrent()
        assertEquals(DuplexStartFailure.HANDSHAKE_TIMEOUT, start.getCompleted())
        assertTrue(server.closed)
    }

    @Test
    fun aRefusedConnectionFallsBack() = runTest {
        val connector = FakeConnector().apply { refuse = true }
        assertEquals(DuplexStartFailure.UNREACHABLE, started(call(connector)) {})
    }

    @Test
    fun aLiveCallStreamsTheMicPlaysAcknowledgesAndHonoursFlushes() = runTest {
        val server = FakeDuplexServer()
        val call = call(FakeConnector(server))
        assertNull(started(call) { server.handshake() })
        assertEquals(1, microphone.opened)
        assertTrue(server.sentKinds().count { it == DuplexKinds.AUDIO } >= 2, "the Ogg header and the first packet")
        assertEquals(0, server.sentOf(DuplexKinds.ACK).size, "no acknowledgment before the epoch")

        server.event("""{"type":"playback","epoch":9,"frame_s":0.08}""")
        val muxer = OggOpusMuxer(serial = 3, inputSampleRate = 24_000)
        // The fake decoder turns a packet of n bytes into n samples: 4,800 bytes is 0.2 s at 24 kHz.
        val stream = muxer.header() + muxer.packet(ByteArray(4_800), 960) + muxer.packet(ByteArray(4_800), 960)
        server.pushRaw(byteArrayOf(DuplexKinds.AUDIO.toByte()) + stream)
        advanceTimeBy(100)
        runCurrent()
        val speaker = audio.speakers.single()
        assertEquals(9_600L, speaker.written)
        speaker.head = 2_400 // the device played 0.1 s
        advanceTimeBy(50)
        runCurrent()
        val ack = json(server.sentOf(DuplexKinds.ACK).last())
        assertEquals("9", ack["epoch"]!!.jsonPrimitive.content)
        assertEquals(0.1, ack["played"]!!.jsonPrimitive.content.toDouble())

        server.event("""{"type":"flush","epoch":9,"turn":2,"from":0.1,"to":0.4}""")
        advanceTimeBy(50)
        runCurrent()
        assertEquals(0L, speaker.written, "the device's unplayed audio was discarded")
        val flushed = server.sentOf(DuplexKinds.ACK).map(::json).last { it["drops"].toString() != "[]" }
        assertEquals("[[0.1,0.4]]", flushed["drops"].toString())

        server.event("""{"type":"helper","id":2,"what":"played","kind":"lookup","turn":"x","answer":""}""")
        runCurrent()
        assertEquals(HelperStage.PLAYED, call.view.value.helper)
        call.end()
        assertTrue(speaker.closed)
        assertEquals(1, audio.closedEncoders)
    }

    @Test
    fun delegationsAreAnsweredWithIdAndTurn() = runTest {
        val server = FakeDuplexServer()
        val call = call(FakeConnector(server)) { question -> "agent says: $question" }
        started(call) { server.handshake() }
        server.event("""{"type":"delegate","id":"q1","turn":4,"kind":"lookup","question":"weather?"}""")
        runCurrent()
        val reply = json(server.sentOf(DuplexKinds.DELEGATE_REPLY).single())
        assertEquals("q1", reply["id"]!!.jsonPrimitive.content)
        assertEquals("4", reply["turn"]!!.jsonPrimitive.content)
        assertEquals("agent says: weather?", reply["answer"]!!.jsonPrimitive.content)
        call.end()
    }

    @Test
    fun endingMidAnswerThenReconnectingLeaksNothingFromTheOldCall() = runTest {
        val first = FakeDuplexServer()
        val second = FakeDuplexServer()
        val connector = FakeConnector(first, second)
        val pending = CompletableDeferred<String>()
        val answerer = DelegationAnswerer { withContext(NonCancellable) { pending.await() } }
        val old = call(connector, answerer)
        started(old) { first.handshake() }
        first.event("""{"type":"playback","epoch":1,"frame_s":0.08}""")
        first.event("""{"type":"delegate","id":"old","turn":1,"kind":"lookup","question":"slow"}""")
        runCurrent()
        old.end()
        assertTrue(first.closed)

        val fresh = call(connector, answerer)
        started(fresh) { second.handshake() }
        pending.complete("stale answer")
        advanceTimeBy(200)
        runCurrent()
        assertEquals(emptyList(), first.sentOf(DuplexKinds.DELEGATE_REPLY), "no late answer on the old call")
        assertEquals(emptyList(), second.sentOf(DuplexKinds.DELEGATE_REPLY), "nor on the new one")
        assertEquals(emptyList(), second.sentOf(DuplexKinds.ACK), "the new call has no epoch yet: the old one's never carries over")
        assertEquals(2, audio.speakers.size, "each call has its own speaker")
        assertTrue(audio.speakers[0].closed)
        fresh.end()
    }

    @Test
    fun theServerHangingUpEndsTheCall() = runTest {
        val server = FakeDuplexServer()
        val call = call(FakeConnector(server))
        started(call) { server.handshake() }
        server.hangUp()
        runCurrent()
        assertTrue(call.ended.isCompleted)
        assertTrue(audio.speakers.single().closed)
    }
}

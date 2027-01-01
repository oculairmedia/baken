package ca.oculair.baken.data.voice.live.call

import ca.oculair.baken.data.voice.VoiceErrorCode
import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.host.v2.base.VoiceTurnId
import ca.oculair.baken.data.voice.host.v2.live.LiveStartRequest
import ca.oculair.baken.data.voice.live.FakeCapture
import ca.oculair.baken.data.voice.live.FakeOpusCodec
import ca.oculair.baken.data.voice.live.FakeTrackingPlayer
import ca.oculair.baken.data.voice.live.LiveVoiceDriver
import ca.oculair.baken.data.voice.live.port.LiveVoiceItemId
import ca.oculair.baken.data.voice.live.LiveVoiceMark
import ca.oculair.baken.data.voice.live.LiveVoiceOutcome
import ca.oculair.baken.data.voice.live.LiveVoicePhase
import ca.oculair.baken.data.voice.live.LiveVoiceTiming
import ca.oculair.baken.data.voice.live.pcmBytes
import ca.oculair.baken.data.voice.session.RecordingLiveTransport
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private const val ITEM = "item_a1"

/** One call over a recording host link: the real session and driver, fake devices, the test's clock. */
@OptIn(ExperimentalCoroutinesApi::class)
private class WireCall(
    test: TestScope,
    val transport: RecordingLiveTransport = RecordingLiveTransport(),
    start: LiveStartRequest = LiveStartRequest(),
) {
    val player = FakeTrackingPlayer()
    val marks = mutableListOf<LiveVoiceTiming>()
    val driver = LiveVoiceDriver(
        HostLiveVoiceSession(transport, start), FakeCapture(), player, FakeOpusCodec(),
        codecDispatcher = StandardTestDispatcher(test.testScheduler), trace = { marks += it },
    )
    val run = test.async { driver.run() }

    /** The frames the client sent of [type], parsed. */
    fun sent(type: String): List<JsonObject> =
        transport.sent.map { Json.parseToJsonElement(it).jsonObject }.filter { it["type"]?.jsonPrimitive?.content == type }
}

private fun delta(samples: Int): String =
    """{"type":"response.audio.delta","item_id":"$ITEM","delta":"${Base64.encode(pcmBytes(samples))}"}"""

@OptIn(ExperimentalCoroutinesApi::class)
class HostLiveVoiceSessionTest {
    @Test
    fun missingChatContextDoesNotPreventTheCallFromListening() = runTest {
        val call = WireCall(this)
        runCurrent()
        call.transport.receive("""{"type":"session.created","chat_context_unavailable":true}""")
        runCurrent()
        assertTrue(call.driver.contextUnavailable.value)
        assertEquals(LiveVoicePhase.LISTENING, call.driver.state.value.phase)
        assertEquals(1, call.sent("session.update").size)
        call.driver.end()
        runCurrent()
        assertEquals(LiveVoiceOutcome.Ended(byHost = false), call.run.await())
    }

    @Test
    fun anInterruptedItemIsReportedAtItsRenderedSamplesNeverZero() = runTest {
        val call = WireCall(this)
        runCurrent()
        call.transport.receive("""{"type":"session.created"}""")
        runCurrent()
        call.transport.receive(delta(48_000))
        runCurrent()
        call.player.awaitSubmitted(48_000)
        call.player.render(12_000)
        runCurrent()
        call.driver.interrupt()
        runCurrent()
        // Stale audio of the cut item still arriving: counted, dropped, never played.
        call.transport.receive(delta(4_800))
        runCurrent()

        val reports = call.sent("output_audio_buffer.progress")
        assertTrue(reports.isNotEmpty(), "the playback reports reach the wire")
        assertTrue(reports.all { it["item_id"]?.jsonPrimitive?.content == ITEM })
        assertEquals(listOf(12_000L), reports.map { it["played_sample"]!!.jsonPrimitive.long }.distinct(), "never 0, never above 12,000")
        val dropped = reports.flatMap { report -> report["dropped"]?.jsonArray.orEmpty() }
            .map { it.jsonObject["from"]!!.jsonPrimitive.long until it.jsonObject["to"]!!.jsonPrimitive.long }
        assertTrue(12_000L until 48_000L in dropped, "the unrendered tail is reported dropped in item samples")
        assertTrue(48_000L until 52_800L in dropped, "the stale delta is dropped, not played")
        assertEquals(48_000L, call.player.submitted, "none of the stale audio plays")
        val truncate = call.sent("conversation.item.truncate").single()
        assertEquals(12_000L, truncate["audio_end_sample"]!!.jsonPrimitive.long)

        val names = call.marks.map { it.mark }
        assertTrue(LiveVoiceMark.FIRST_DELTA in names && LiveVoiceMark.FIRST_RENDERED in names && LiveVoiceMark.INTERRUPTED in names)
        val cut = call.marks.first { it.mark == LiveVoiceMark.INTERRUPTED }
        assertEquals(LiveVoiceItemId(ITEM), cut.item)
        assertEquals(36_000L, cut.dropped)
        call.driver.end()
        runCurrent()
        call.run.await()
    }

    @Test
    fun aStreamThatNeverBecomesReadyFailsTheSetupAndALaterCallStillWorks() = runTest {
        val transport = RecordingLiveTransport()
        val silent = WireCall(this, transport)
        runCurrent()
        advanceTimeBy(9.seconds)
        runCurrent()
        assertTrue(!silent.run.isCompleted, "the host may take a while to become ready")
        advanceTimeBy(2.seconds)
        runCurrent()
        assertEquals(LiveVoiceOutcome.Failed(VoiceErrorCode.TIMED_OUT), silent.run.await())
        assertEquals(LiveVoicePhase.ENDED, silent.driver.state.value.phase)
        assertTrue("voice.v2.live.end" in transport.opens, "the host's call slot is released")

        val retry = WireCall(this, transport)
        runCurrent()
        transport.receive("""{"type":"session.created"}""")
        runCurrent()
        assertEquals(LiveVoicePhase.LISTENING, retry.driver.state.value.phase)
        retry.driver.end()
        runCurrent()
        assertEquals(LiveVoiceOutcome.Ended(byHost = false), retry.run.await())
    }

    @Test
    fun aSeededHandoffThatIsNeverAnsweredFailsInsteadOfStayingSilent() = runTest {
        val transport = RecordingLiveTransport()
        val call = WireCall(this, transport, LiveStartRequest(turnId = VoiceTurnId("turn-7")))
        runCurrent()
        transport.receive("""{"type":"session.created"}""")
        runCurrent()
        assertEquals(LiveVoicePhase.LISTENING, call.driver.state.value.phase)
        advanceTimeBy(21.seconds)
        runCurrent()
        assertEquals(LiveVoiceOutcome.Failed(VoiceErrorCode.NOT_DELIVERED), call.run.await())
        assertTrue("voice.v2.live.end" in transport.opens, "the host's call slot is released")
    }

    @Test
    fun aSeededHandoffThatIsAnsweredKeepsGoingPastTheAnswerBound() = runTest {
        val transport = RecordingLiveTransport()
        val call = WireCall(this, transport, LiveStartRequest(turnId = VoiceTurnId("turn-7")))
        runCurrent()
        transport.receive("""{"type":"session.created"}""")
        transport.receive("""{"type":"response.created","response":{"id":"r1"}}""")
        runCurrent()
        advanceTimeBy(60.seconds)
        runCurrent()
        assertTrue(!call.run.isCompleted)
        call.driver.end()
        runCurrent()
        assertEquals(LiveVoiceOutcome.Ended(byHost = false), call.run.await())
    }

    @Test
    fun aCompletedUserItemReachesTheCallStateWithItsWords() = runTest {
        val call = WireCall(this)
        runCurrent()
        call.transport.receive("""{"type":"session.created"}""")
        call.transport.receive("""{"type":"input_audio_buffer.speech_started","item_id":"item_u1"}""")
        call.transport.receive("""{"type":"input_audio_buffer.speech_stopped","item_id":"item_u1"}""")
        call.transport.receive("""{"type":"conversation.item.created","item":{"id":"item_u1","type":"message","role":"user"}}""")
        runCurrent()
        assertEquals(null, call.driver.state.value.transcript)
        call.transport.receive(
            """{"type":"conversation.item.done","item":{"id":"item_u1","type":"message","role":"user","transcript":"what time is it"}}""",
        )
        call.transport.receive(
            """{"type":"conversation.item.done","item":{"id":"item_a1","type":"message","role":"assistant","transcript":"Noon."}}""",
        )
        runCurrent()
        assertEquals(VoiceText("what time is it"), call.driver.state.value.transcript)
        assertEquals(VoiceText("Noon."), call.driver.state.value.caption)
        assertTrue(call.marks.any { it.mark == LiveVoiceMark.SPEECH_STOPPED })
        call.driver.end()
        runCurrent()
        call.run.await()
    }

    /** `fixtures/voice-endpoint-v2/user-transcript-delta.json`: the person's words show as they are recognised, then the final. */
    @Test
    fun thePersonsWordsShowAsTheyAreRecognisedAndTheFinalTranscriptReplacesThem() = runTest {
        val call = WireCall(this)
        runCurrent()
        call.transport.receive("""{"type":"session.created"}""")
        call.transport.receive("""{"type":"input_audio_buffer.speech_started","item_id":"item-u1"}""")
        runCurrent()
        assertEquals(null, call.driver.state.value.transcript)
        assertTrue(call.driver.state.value.awaitingTranscript)
        call.transport.receive(delta("item-u1", "what did"))
        runCurrent()
        assertEquals(VoiceText("what did"), call.driver.state.value.transcript)
        assertTrue(!call.driver.state.value.awaitingTranscript, "words are showing")
        call.transport.receive("""{"type":"input_audio_buffer.speech_stopped","item_id":"item-u1"}""")
        call.transport.receive("""{"type":"input_audio_buffer.committed","item_id":"item-u1"}""")
        call.transport.receive("""{"type":"conversation.item.created","item":{"id":"item-u1","type":"message","role":"user"}}""")
        call.transport.receive(delta("item-u1", " we decide"))
        runCurrent()
        assertEquals(VoiceText("what did we decide"), call.driver.state.value.transcript)
        call.transport.receive(
            """{"type":"conversation.item.done","item":{"id":"item-u1","type":"message","role":"user",""" +
                """"transcript":"What did we decide about the trip?"}}""",
        )
        call.transport.receive(delta("item-u1", " late"))
        runCurrent()
        assertEquals(VoiceText("What did we decide about the trip?"), call.driver.state.value.transcript, "the final replaces them")
        call.transport.receive("""{"type":"input_audio_buffer.speech_started","item_id":"item-u2"}""")
        call.transport.receive(delta("item-u2", "and"))
        runCurrent()
        assertEquals(VoiceText("and"), call.driver.state.value.transcript, "a new turn's words start afresh")
        call.driver.end()
        runCurrent()
        call.run.await()
    }

    private fun delta(item: String, words: String) =
        """{"type":"conversation.item.input_audio_transcription.delta","item_id":"$item","content_index":0,"delta":"$words"}"""
}

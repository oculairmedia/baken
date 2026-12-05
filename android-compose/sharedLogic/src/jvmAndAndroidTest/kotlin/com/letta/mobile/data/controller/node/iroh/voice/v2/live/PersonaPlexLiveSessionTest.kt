package com.letta.mobile.data.controller.node.iroh.voice.v2.live

import com.letta.mobile.data.voice.host.v2.base.CallSample
import com.letta.mobile.data.voice.host.v2.base.VoiceCallId
import com.letta.mobile.data.voice.host.v2.live.CallEndReason
import com.letta.mobile.data.voice.host.v2.live.ItemPhase
import com.letta.mobile.data.voice.host.v2.live.ItemType
import com.letta.mobile.data.voice.host.v2.live.LiveItemId
import com.letta.mobile.data.voice.host.v2.live.LiveClientEvents
import com.letta.mobile.data.voice.host.v2.live.LiveDrop
import com.letta.mobile.data.voice.host.v2.live.LiveEvent
import com.letta.mobile.data.voice.host.v2.live.LiveEventType
import com.letta.mobile.data.voice.host.v2.live.LiveItemId
import com.letta.mobile.data.voice.host.v2.live.ResponseStatus
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import kotlin.io.encoding.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/** A PersonaPlex session over a scripted duplex socket and the pass-through codec. */
private class Harness {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val link = FakeDuplexLink()
    val session = PersonaPlexLiveSession(VoiceCallId("call-1"), link, PassThroughOpus, scope)

    /** The handshake and the playback epoch; returns the `session.created` event. */
    suspend fun ready(epoch: Long = 7): LiveEvent {
        link.push(DuplexFrame.Handshake)
        link.push(ServerEvents.playback(epoch))
        return session.next(1).single()
    }

    fun close() {
        session.close()
        scope.cancel()
    }
}

private fun withSession(body: suspend Harness.() -> Unit): suspend () -> Unit = {
    val harness = Harness()
    try {
        harness.body()
    } finally {
        harness.close()
    }
}

/**
 * The host's PersonaPlex adapter, the first backend behind the Realtime-shaped live session: what it sends the duplex server
 * and what the client sees, with every position an integer sample.
 */
internal class PersonaPlexLiveSessionTest : FunSpec({
    test("nothing is emitted before the model is ready, and the handshake is session.created at 24 kHz pcm16") {
        withSession {
            withTimeoutOrNull(QUIET_MS) { session.next(1) } shouldBe null
            val created = ready()
            created.type shouldBe LiveEventType.SESSION_CREATED
            created.session?.callId shouldBe VoiceCallId("call-1")
            created.session?.sampleRateHz shouldBe 24_000
        }()
    }
    test("microphone audio before the handshake is not forwarded; after it, it goes to the model in order") {
        withSession {
            session.send(micAudio(4, value = 9))
            ready()
            session.send(micAudio(2, value = 1))
            session.send(micAudio(3, value = 2))
            link.audioSamples() shouldContainExactly listOf<Short>(1, 1, 2, 2, 2)
        }()
    }
    test("session.update is answered with the effective configuration and sends no audio") {
        withSession {
            ready()
            session.send(LiveEvent(type = LiveEventType.SESSION_UPDATE))
            session.next(1).single().type shouldBe LiveEventType.SESSION_UPDATED
            link.audioSamples() shouldBe emptyList()
        }()
    }
    test("a reply is response.created, an item, then audio deltas whose sample offsets count the item's samples") {
        withSession {
            ready()
            link.push(serverAudio(1_920))
            link.push(DuplexFrame.Text("hello"))
            link.push(serverAudio(960))
            val events = session.next(5)
            types(events) shouldBe listOf(
                LiveEventType.RESPONSE_CREATED, LiveEventType.ITEM_CREATED, LiveEventType.RESPONSE_AUDIO_DELTA,
                LiveEventType.RESPONSE_TRANSCRIPT_DELTA, LiveEventType.RESPONSE_AUDIO_DELTA,
            )
            events[1].item?.type shouldBe ItemType.MESSAGE
            events[2].sampleOffset shouldBe CallSample(0)
            events[4].sampleOffset shouldBe CallSample(1_920)
            Base64.decode(requireNotNull(events[4].delta)).size shouldBe 960 * 2
            events[3].delta shouldBe "hello"
            setOf(events[2].itemId, events[3].itemId, events[4].itemId).size shouldBe 1
        }()
    }
    test("a confirmed interruption is speech_started and the reply ends incomplete; the next reply is a new item") {
        withSession {
            ready()
            link.push(serverAudio(100))
            val first = session.next(3)[2].itemId
            link.push(ServerEvents.flush())
            val events = session.next(3)
            types(events) shouldBe listOf(LiveEventType.SPEECH_STARTED, LiveEventType.RESPONSE_AUDIO_DONE, LiveEventType.RESPONSE_DONE)
            events[1].audioSamples shouldBe CallSample(100)
            events[2].response?.status shouldBe ResponseStatus.INCOMPLETE
            link.push(serverAudio(10))
            (session.next(3)[2].itemId == first) shouldBe false
        }()
    }
    test("a truncation acks the played samples to the model, in seconds, and reports what was applied") {
        withSession {
            ready(epoch = 7)
            link.push(serverAudio(24_000))
            val item = LiveItemId(requireNotNull(session.next(3)[2].itemId))
            session.send(LiveClientEvents.truncate(item, CallSample(12_000)))
            session.next(1).single().audioEndSample shouldBe CallSample(12_000)
            val ack = link.acks().single().json
            ack.getValue("epoch").jsonPrimitive.long shouldBe 7
            ack.getValue("played").jsonPrimitive.double shouldBe 0.5
            ack.getValue("pos").jsonPrimitive.double shouldBe 1.0
            ack.getValue("drops").jsonArray.single().jsonArray.map { it.jsonPrimitive.double } shouldBe listOf(0.5, 1.0)
        }()
    }
    test("playback progress is acked with its dropped ranges; no ack goes before the model named its epoch") {
        withSession {
            link.push(DuplexFrame.Handshake)
            session.next(1)
            link.push(serverAudio(4_800))
            val item = LiveItemId(requireNotNull(session.next(3)[2].itemId))
            val dropped = listOf(LiveDrop(CallSample(2_400), CallSample(4_800)))
            session.send(LiveClientEvents.progress(LiveItemId(item), CallSample(2_400), dropped, CallSample(0)))
            link.acks() shouldBe emptyList()
            link.push(ServerEvents.playback(3))
            delay(SETTLE_MS)
            val ack = link.acks().single().json
            ack.getValue("played").jsonPrimitive.double shouldBe 0.1
            ack.getValue("drops").jsonArray.size shouldBe 1
        }()
    }
    test("response.cancel drops the unplayed rest and ends the reply cancelled") {
        withSession {
            ready()
            link.push(serverAudio(2_400))
            session.next(3)
            session.send(LiveClientEvents.cancelResponse())
            session.next(2).last().response?.status shouldBe ResponseStatus.CANCELLED
            link.acks().single().json.getValue("drops").jsonArray.size shouldBe 1
        }()
    }
    test("a helper event is a function_call row with its phase, and its text only when ready") {
        withSession {
            ready()
            link.push(ServerEvents.helper("h1", "checking", answer = "not yet"))
            link.push(ServerEvents.helper("h1", "ready", answer = "It will be sunny."))
            val (checking, readyRow) = session.next(2).map { requireNotNull(it.item) }
            checking.type shouldBe ItemType.FUNCTION_CALL
            checking.phase shouldBe ItemPhase.CHECKING
            checking.text shouldBe null
            readyRow.phase shouldBe ItemPhase.READY
            readyRow.text shouldBe "It will be sunny."
        }()
    }
    test("a model failure is an error then voice.ended, and the call ends exactly once") {
        withSession {
            ready()
            link.push(DuplexFrame.Error)
            link.hangUp()
            val events = session.untilEnd()
            types(events.takeLast(2)) shouldBe listOf(LiveEventType.ERROR, LiveEventType.ENDED)
            events.count { it.type == LiveEventType.ENDED } shouldBe 1
            events.last().reason shouldBe CallEndReason.ERROR.wire
        }()
    }
    test("voice.end from the client ends the call with client_end and closes the model's socket") {
        withSession {
            ready()
            session.send(LiveEvent(type = LiveEventType.END))
            session.untilEnd().last().reason shouldBe CallEndReason.CLIENT_END.wire
            link.closed shouldBe true
        }()
    }
    test("the model hanging up ends the call") {
        withSession {
            ready()
            link.hangUp()
            session.untilEnd().last().type shouldBe LiveEventType.ENDED
        }()
    }
    test("an ack prints seconds only as numbers and an event prints no audio or words") {
        DuplexAck(24_000, 12_000, listOf(12_000L until 24_000L)).toJson(1).getValue("pos") shouldBe JsonPrimitive(1.0)
        LiveEvent(type = LiveEventType.RESPONSE_TEXT_DELTA, delta = "a private sentence").toString() shouldNotContain "private"
    }
})

private const val QUIET_MS = 150L
private const val SETTLE_MS = 100L

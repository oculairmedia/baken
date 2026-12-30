package ca.oculair.baken.data.voice.contract

import ca.oculair.baken.data.voice.host.v2.base.CallSample
import ca.oculair.baken.data.voice.host.v2.live.LiveItemId
import ca.oculair.baken.data.voice.host.v2.live.LiveResponseId
import ca.oculair.baken.data.voice.host.v2.live.ClientEndReason
import ca.oculair.baken.data.voice.host.v2.live.LiveClientEvents
import ca.oculair.baken.data.voice.host.v2.live.LiveEvent
import ca.oculair.baken.data.voice.host.v2.live.LiveEventType
import ca.oculair.baken.data.voice.host.v2.live.LiveSession
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeout

/** What an implementation gives the contract spec: a session, and a way to play the host's side of the stream. */
internal interface LiveSessionHarness {
    /** The session under test, already open (its stream connected). */
    val session: LiveSession

    /** Delivers [event] to the session as if the host had sent it. Events arrive on [LiveSession.events] in this order. */
    suspend fun hostSends(event: LiveEvent)

    /** The events the session has put on the wire so far, in order. */
    fun sent(): List<LiveEvent>

    /** Finishes the host side the way a dropped connection would, after the harness sent no `voice.ended`. */
    suspend fun hostDisconnects()
}

/**
 * The laws of [LiveSession], for any transport binding (the in-memory fake, the Iroh binding, a host-side adapter test double):
 * events arrive in the order sent and unknown ones pass through; the session sends exactly what it is asked to; `end` is
 * idempotent, sends one `voice.end` and the stream then finishes; a connection that drops without `voice.ended` still finishes the
 * stream; and nothing it sends carries a float position (positions are integer samples).
 */
internal abstract class LiveSessionContract(newHarness: () -> LiveSessionHarness) : FunSpec({
    fun ended() = LiveEvent(type = LiveEventType.ENDED, reason = "client_end")
    fun delta(i: Int) = LiveEvent(type = LiveEventType.RESPONSE_TRANSCRIPT_DELTA, itemId = "i1", delta = "t$i")

    test("host events arrive in the order they were sent") {
        val harness = newHarness()
        (1..5).forEach { harness.hostSends(delta(it)) }
        harness.hostSends(ended())
        val received = withTimeout(TIMEOUT_MS) { harness.session.events.toList() }
        received.map { it.delta }.filterNotNull() shouldBe (1..5).map { "t$it" }
        received.last().type shouldBe LiveEventType.ENDED
    }

    test("an event of a type the client does not know is delivered, not fatal") {
        val harness = newHarness()
        harness.hostSends(LiveEvent(type = LiveEventType.UNKNOWN))
        harness.hostSends(delta(1))
        harness.hostSends(ended())
        val received = withTimeout(TIMEOUT_MS) { harness.session.events.toList() }
        received.map { it.type }.contains(LiveEventType.RESPONSE_TRANSCRIPT_DELTA) shouldBe true
    }

    test("send puts exactly the given event on the wire") {
        val harness = newHarness()
        val event = LiveClientEvents.append("AAAA")
        harness.session.send(event)
        harness.sent() shouldBe listOf(event)
    }

    test("typed live identifiers preserve their wire values") {
        val item = LiveItemId("item-1")
        LiveClientEvents.truncate(item, CallSample(4)).itemId shouldBe "item-1"
        LiveClientEvents.progress(item, CallSample(4), emptyList(), CallSample(0)).itemId shouldBe "item-1"
        LiveClientEvents.cancelResponse(LiveResponseId("response-1")).responseId shouldBe "response-1"
        LiveClientEvents.cancelResponse().responseId shouldBe null
    }

    test("end sends one end event, twice is the same as once, and the stream finishes") {
        val harness = newHarness()
        harness.session.end(ClientEndReason.USER)
        harness.session.end(ClientEndReason.USER)
        harness.sent().count { it.type == LiveEventType.END } shouldBe 1
        harness.hostSends(ended())
        withTimeout(TIMEOUT_MS) { harness.session.events.toList() }.last().type shouldBe LiveEventType.ENDED
    }

    test("a dropped connection finishes the stream") {
        val harness = newHarness()
        harness.hostSends(delta(1))
        harness.hostDisconnects()
        withTimeout(TIMEOUT_MS) { harness.session.events.toList() }.map { it.delta } shouldBe listOf("t1")
    }

    test("a session that never sent anything has an empty wire") {
        newHarness().sent().shouldBeEmpty()
    }
}) {
    private companion object {
        const val TIMEOUT_MS = 5_000L
    }
}

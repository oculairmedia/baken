package com.letta.mobile.data.controller.node.iroh.voice.v2.live

import com.letta.mobile.data.voice.VoiceErrorCode
import com.letta.mobile.data.voice.audio.SamplePosition
import com.letta.mobile.data.voice.live.LiveVoiceCommand
import com.letta.mobile.data.voice.live.LiveVoiceEvent
import com.letta.mobile.data.voice.live.LiveVoiceSampleRange
import com.letta.mobile.data.voice.live.LiveVoiceSession
import com.letta.mobile.testing.contract.ContractScope
import com.letta.mobile.testing.contract.ContractSpec
import com.letta.mobile.testing.contract.ContractSubject
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** A live session under test with the scripted server behind it. */
internal class LiveUnderTest(
    /** The session the client uses. */
    val session: LiveVoiceSession,
    /** The model on the other side. */
    val server: LiveServer,
    /** Releases what the session holds. */
    val cleanup: () -> Unit = {},
)

/** The subject of [LiveVoiceSessionContractSpec]. */
internal fun liveSubject(name: String, build: () -> LiveUnderTest): ContractSubject<LiveUnderTest> =
    ContractSubject(name = name, create = { build() }, dispose = { runCatching { it.session.close() }; it.cleanup() })

private const val QUIET_MS = 150L

/**
 * The laws every host [LiveVoiceSession] satisfies: nothing is emitted before the model is ready, audio is not forwarded before
 * that either, the model's audio and text arrive in order under the item they belong to, a finished response ends its item, a
 * flush range is integer samples, an error is followed by the end, a hang-up and an explicit end both finish the call with
 * [LiveVoiceEvent.Ended] as the last event, and nothing is emitted after it.
 */
internal abstract class LiveVoiceSessionContractSpec(
    subject: ContractSubject<LiveUnderTest>,
) : ContractSpec<LiveUnderTest>(subject, { liveSessionLaws() })

private val A = byteArrayOf(1, 2, 3)
private val B = byteArrayOf(9, 8)

private fun ContractScope<LiveUnderTest>.liveSessionLaws() {
    readinessLaws()
    outputLaws()
    endingLaws()
}

private fun ContractScope<LiveUnderTest>.readinessLaws() {
    law("nothing is emitted before the model is ready") {
        withTimeoutOrNull(QUIET_MS) { session.next(1) } shouldBe null
    }
    law("the handshake is the first event") {
        server.handshake()
        session.next(1) shouldBe listOf(LiveVoiceEvent.Ready)
    }
    law("audio sent before the model is ready is not forwarded, audio after is, in order") {
        session.send(LiveVoiceCommand.AppendAudio(byteArrayOf(7, 7, 7)))
        server.handshake()
        session.next(1)
        session.send(LiveVoiceCommand.AppendAudio(A))
        session.send(LiveVoiceCommand.AppendAudio(B))
        server.received().map { it.toList() } shouldContainExactly listOf(A.toList(), B.toList())
    }
    law("session.update and commit send no audio") {
        server.handshake()
        session.next(1)
        session.send(LiveVoiceCommand.SessionUpdate)
        session.send(LiveVoiceCommand.CommitAudio)
        server.received() shouldBe emptyList()
    }
}

private fun ContractScope<LiveUnderTest>.outputLaws() {
    law("the model's audio and text arrive in order under one item") {
        server.handshake()
        server.speak(A, "hello")
        server.speak(B, " there")
        val events = session.next(5)
        events[0] shouldBe LiveVoiceEvent.Ready
        val first = events[1].shouldBeInstanceOf<LiveVoiceEvent.AudioDelta>()
        val firstText = events[2].shouldBeInstanceOf<LiveVoiceEvent.TextDelta>()
        val second = events[3].shouldBeInstanceOf<LiveVoiceEvent.AudioDelta>()
        events[4].shouldBeInstanceOf<LiveVoiceEvent.TextDelta>().text shouldBe " there"
        first.audio.toList() shouldBe A.toList()
        second.audio.toList() shouldBe B.toList()
        firstText.text shouldBe "hello"
        listOf(firstText.itemId, second.itemId) shouldBe listOf(first.itemId, first.itemId)
    }
    law("a finished response ends its item and the next speech is a new item") {
        server.handshake()
        server.speak(A)
        server.responseDone()
        server.speak(B)
        val events = session.next(4)
        val first = events[1].shouldBeInstanceOf<LiveVoiceEvent.AudioDelta>()
        events[2] shouldBe LiveVoiceEvent.ResponseDone
        events[3].shouldBeInstanceOf<LiveVoiceEvent.AudioDelta>().itemId shouldNotBe first.itemId
    }
    law("a flush is a range of integer sample positions") {
        server.handshake()
        server.flush(48_000, 72_000)
        val flush = session.next(2)[1].shouldBeInstanceOf<LiveVoiceEvent.Flush>()
        flush.range shouldBe LiveVoiceSampleRange(SamplePosition(48_000), SamplePosition(72_000))
    }
}

private fun ContractScope<LiveUnderTest>.endingLaws() {
    law("an explicit end finishes the call with the ended event last") {
        server.handshake()
        session.next(1)
        session.send(LiveVoiceCommand.End)
        session.untilEnd().last() shouldBe LiveVoiceEvent.Ended
    }
    law("the model hanging up finishes the call with the ended event last") {
        server.handshake()
        server.hangUp()
        val events = session.untilEnd()
        events.first() shouldBe LiveVoiceEvent.Ready
        events.last() shouldBe LiveVoiceEvent.Ended
    }
    law("a model failure is an engine-failed error followed by the end") {
        server.handshake()
        server.fail()
        val events = session.untilEnd()
        events.takeLast(2) shouldBe listOf(LiveVoiceEvent.Error(VoiceErrorCode.ENGINE_FAILED), LiveVoiceEvent.Ended)
    }
    law("the call ends exactly once") {
        server.handshake()
        session.next(1)
        session.send(LiveVoiceCommand.End)
        server.fail()
        server.hangUp()
        session.untilEnd().count { it == LiveVoiceEvent.Ended } shouldBe 1
    }
    law("close is safe at any point and idempotent") {
        session.close()
        session.close()
    }
    law("nothing is emitted after the end") {
        server.handshake()
        session.send(LiveVoiceCommand.End)
        val events = session.untilEnd()
        events.last() shouldBe LiveVoiceEvent.Ended
        delay(10)
        server.speak(A)
        withTimeoutOrNull(QUIET_MS) { session.untilEnd() }.orEmpty() shouldBe emptyList()
    }
}

/** The fake session: the first subject. */
internal class FakeLiveVoiceSessionContractSpec : LiveVoiceSessionContractSpec(
    liveSubject("FakeLiveVoiceSession") { FakeLiveVoiceSession().let { LiveUnderTest(it, it) } },
)

/** The real PersonaPlex session over a scripted duplex socket. */
internal class PersonaPlexLiveSessionContractSpec : LiveVoiceSessionContractSpec(
    liveSubject("PersonaPlexLiveSession(scripted duplex)") {
        val link = FakeDuplexLink()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        LiveUnderTest(PersonaPlexLiveSession(link, scope), LinkServer(link), cleanup = { scope.cancel() })
    },
)

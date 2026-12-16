package com.letta.mobile.data.voice.live

import com.letta.mobile.data.voice.host.v2.base.EndProposalId

import com.letta.mobile.data.voice.VoiceErrorCode
import com.letta.mobile.data.voice.audio.SamplePosition
import com.letta.mobile.data.voice.live.port.LiveVoiceCommand
import com.letta.mobile.data.voice.live.port.LiveVoiceEvent
import com.letta.mobile.data.voice.live.port.LiveVoiceItemId
import com.letta.mobile.data.voice.live.port.LiveVoiceSampleRange
import com.letta.mobile.data.voice.live.port.LiveVoiceSession
import com.letta.mobile.testing.contract.ContractScope
import com.letta.mobile.testing.contract.ContractSpec
import com.letta.mobile.testing.contract.ContractSubject
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.property.Arb
import io.kotest.property.arbitrary.enum
import io.kotest.property.checkAll
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.seconds

/**
 * What a host implementation supplies so the laws can drive it: the session, and the hooks that make
 * the host behave as a host does (speak a response, hear the person, end the call, fail). The hooks
 * are the test's stand-in for the model and the person; a real transport adapter is tested against a
 * host that scripts the same hooks.
 */
internal interface LiveHostUnderTest {
    /** The session under test, not yet sent anything. */
    val session: LiveVoiceSession

    /** A second session of the same host that is already at capacity: its first update is answered busy. */
    suspend fun busySession(): LiveVoiceSession

    /** Queues a response of [deltas] deltas of [samples] samples each for [item]; none is emitted before [pump]. */
    fun speak(item: LiveVoiceItemId, deltas: Int, samples: Int)

    /** Lets up to [count] queued deltas out; nothing before the session is ready. */
    fun pump(count: Int)

    /** The host fails the call with [code]. */
    fun fail(code: VoiceErrorCode)

    /** The host proposes ending the call. */
    fun proposeAutoEnd()

    /** Whether the host still has an auto-end proposal outstanding. */
    val autoEndPending: Boolean

    /** The host ends the call. */
    fun hangUp()
}

/** The subject of [LiveVoiceSessionContractSpec]: a host and its session. */
internal fun liveHostSubject(name: String, build: () -> LiveHostUnderTest): ContractSubject<LiveHostUnderTest> =
    ContractSubject(name = name, create = { build() }, dispose = { it.session.close() })

/** The adapter that runs the contract against [FakeLiveVoiceSession]. */
internal class FakeLiveHost : LiveHostUnderTest {
    val fake = FakeLiveVoiceSession()
    override val session: LiveVoiceSession get() = fake

    override suspend fun busySession(): LiveVoiceSession = FakeLiveVoiceSession(busy = true)

    override fun speak(item: LiveVoiceItemId, deltas: Int, samples: Int) = fake.speak(item, deltas, samples)

    override fun pump(count: Int) = fake.pump(count)

    override fun fail(code: VoiceErrorCode) = fake.fail(code)

    override fun proposeAutoEnd() = fake.proposeAutoEnd()

    override val autoEndPending: Boolean get() = fake.autoEndPending

    override fun hangUp() = fake.hangUp()
}

/**
 * The laws every [LiveVoiceSession] satisfies, as a reusable Kotest spec: no audio before ready, a
 * truncate never reaches beyond what was reported played, cancel stops the deltas, busy is terminal,
 * and failures arrive as the closed [VoiceErrorCode] set. A new transport adapter inherits all of them
 * with one subclass (see [ContractSpec]); the fake host is the first subject, in
 * [FakeLiveVoiceSessionContractSpec].
 */
internal abstract class LiveVoiceSessionContractSpec(
    subject: ContractSubject<LiveHostUnderTest>,
) : ContractSpec<LiveHostUnderTest>(subject, { liveSessionLaws() })

private val ITEM = LiveVoiceItemId("item-1")
private const val EVENT_WAIT_SECONDS = 5
private const val PROPERTY_ITERATIONS = 20

private fun range(start: Long, end: Long) = LiveVoiceSampleRange(SamplePosition(start), SamplePosition(end))

/** The next [count] events, failing the law rather than hanging when the host is silent. */
private suspend fun LiveVoiceSession.next(count: Int): List<LiveVoiceEvent> =
    withTimeout(EVENT_WAIT_SECONDS.seconds) { events.take(count).toList() }

private fun ContractScope<LiveHostUnderTest>.liveSessionLaws() {
    readinessLaws()
    truncationLaws()
    terminalLaws()
}

private fun ContractScope<LiveHostUnderTest>.readinessLaws() {
    law("no audio before ready: a speaking host is silent until the session is updated") {
        speak(ITEM, 2, 480)
        pump(2)
        session.send(LiveVoiceCommand.SessionUpdate)
        pump(2)
        val first = session.next(3)
        first[0].shouldBeInstanceOf<LiveVoiceEvent.Ready>()
        first.drop(1).forEach { it.shouldBeInstanceOf<LiveVoiceEvent.AudioDelta>() }
    }
    law("cancel stops the deltas and ends the response") {
        session.send(LiveVoiceCommand.SessionUpdate)
        speak(ITEM, 5, 480)
        pump(2)
        session.next(3)
        session.send(LiveVoiceCommand.CancelResponse)
        pump(5)
        session.next(1).single().shouldBeInstanceOf<LiveVoiceEvent.ResponseDone>()
    }
    law("a cancelled auto-end proposal is no longer pending") {
        session.send(LiveVoiceCommand.SessionUpdate)
        proposeAutoEnd()
        autoEndPending shouldBe true
        session.send(LiveVoiceCommand.CancelAutoEnd(EndProposalId("end_1")))
        autoEndPending shouldBe false
    }
}

private fun ContractScope<LiveHostUnderTest>.truncationLaws() {
    law("a truncate within what was reported played is accepted") {
        session.send(LiveVoiceCommand.SessionUpdate)
        speak(ITEM, 3, 500)
        pump(3)
        session.next(4)
        session.send(LiveVoiceCommand.Playback(listOf(range(0, 800)), emptyList()))
        session.send(LiveVoiceCommand.Truncate(ITEM, SamplePosition(800)))
        session.send(LiveVoiceCommand.Truncate(ITEM, SamplePosition(300)))
        session.send(LiveVoiceCommand.End)
        val rest = session.events.take(1).toList()
        rest.single().shouldBeInstanceOf<LiveVoiceEvent.Ended>()
    }
    law("a truncate beyond what was reported played is refused with a coded error") {
        session.send(LiveVoiceCommand.SessionUpdate)
        speak(ITEM, 3, 500)
        pump(3)
        session.next(4)
        session.send(LiveVoiceCommand.Playback(listOf(range(0, 800)), emptyList()))
        session.send(LiveVoiceCommand.Truncate(ITEM, SamplePosition(801)))
        session.next(1).single().shouldBeInstanceOf<LiveVoiceEvent.Error>()
    }
}

private fun ContractScope<LiveHostUnderTest>.terminalLaws() {
    law("busy is terminal: nothing but busy is emitted and the stream ends") {
        val busy = busySession()
        busy.send(LiveVoiceCommand.SessionUpdate)
        val all = withTimeout(EVENT_WAIT_SECONDS.seconds) { busy.events.toList() }
        all.shouldContainExactly(listOf(LiveVoiceEvent.Busy))
        busy.close()
    }
    law("a failure arrives as its code from the closed set and ends the stream") {
        checkAll(PROPERTY_ITERATIONS, Arb.enum<VoiceErrorCode>()) { code ->
            val host = FakeLiveHost()
            host.session.send(LiveVoiceCommand.SessionUpdate)
            host.fail(code)
            val all = withTimeout(EVENT_WAIT_SECONDS.seconds) { host.session.events.toList() }
            all.last().shouldBeInstanceOf<LiveVoiceEvent.Error>().code shouldBe code
            host.session.close()
        }
    }
    law("an ended call ends the stream and nothing follows it") {
        session.send(LiveVoiceCommand.SessionUpdate)
        speak(ITEM, 2, 480)
        hangUp()
        pump(2)
        val all = withTimeout(EVENT_WAIT_SECONDS.seconds) { session.events.toList() }
        all.last().shouldBeInstanceOf<LiveVoiceEvent.Ended>()
        all.filterIsInstance<LiveVoiceEvent.AudioDelta>().shouldBeEmpty()
    }
}

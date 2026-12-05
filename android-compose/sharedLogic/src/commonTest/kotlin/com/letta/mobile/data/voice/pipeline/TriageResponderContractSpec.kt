package com.letta.mobile.data.voice.pipeline

import com.letta.mobile.data.voice.CallEscalation
import com.letta.mobile.data.voice.FollowUp
import com.letta.mobile.data.voice.VoiceDecision
import com.letta.mobile.data.voice.VoiceErrorCode
import com.letta.mobile.data.voice.VoiceLoopConfig
import com.letta.mobile.data.voice.VoicePort
import com.letta.mobile.data.voice.VoiceText
import com.letta.mobile.data.voice.VoiceTurnRef
import com.letta.mobile.data.voice.VoiceUtterance
import com.letta.mobile.data.voice.activation.VoiceActivationKind
import com.letta.mobile.data.voice.engine.VoiceCancelOutcome
import com.letta.mobile.data.voice.engine.VoiceEarEvent
import com.letta.mobile.data.voice.engine.VoiceMouthEvent
import com.letta.mobile.data.voice.engine.VoiceReply
import com.letta.mobile.data.voice.engine.VoiceReplyEvent
import com.letta.mobile.data.voice.engine.VoiceResponder
import com.letta.mobile.data.voice.loop.machine.LoopEffect
import com.letta.mobile.data.voice.loop.machine.LoopInput
import com.letta.mobile.data.voice.loop.machine.LoopModel
import com.letta.mobile.data.voice.loop.machine.rules.VoiceLoopMachine
import com.letta.mobile.testing.contract.ContractScope
import com.letta.mobile.testing.contract.ContractSpec
import com.letta.mobile.testing.contract.ContractSubject
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.map
import io.kotest.property.checkAll
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeout

/**
 * A responder under test and how to make it say things: [answerWith] arranges for the next utterance's
 * answer to be exactly [sentences] and then complete; [failWith] makes it fail with a code; [escalate]
 * makes the conversation need a call.
 */
internal interface ResponderHarness {
    /** The responder. */
    val responder: VoiceResponder

    /** An utterance the responder can answer (a host-triaged one, or one it triages itself). */
    suspend fun utterance(words: String): VoiceUtterance

    /** The next answer is [sentences], whole, then completes. */
    fun answerWith(sentences: List<String>)

    /** The next answer fails with [code]. */
    fun failWith(code: VoiceErrorCode)

    /** The next answer asks for a call after saying [ack]. */
    fun escalate(ack: String?)

    /** The turns the responder asked its host to stop. */
    fun stoppedTurns(): List<VoiceTurnRef>

    /** Exercises escalation at the actual boundary where the host decides it. */
    suspend fun escalationEvents(): List<VoiceReplyEvent>
}

/** The real responder: [TriageResponder] over a [HostSimulator], with the utterance triaged by the ear's own call to [HostTurns.open]. */
internal class TriageResponderHarness(private val ear: Boolean) : ResponderHarness {
    private val host = HostSimulator()
    private val scope = CoroutineScope(Dispatchers.Default)
    private val turns = HostTurns(host, scope)
    private var counter = 0
    private val ids = TurnIds { VoiceTurnRef("voice-r${++counter}") }
    override val responder: VoiceResponder = TriageResponder(turns, TriageContext.Primary, ids)

    override suspend fun utterance(words: String): VoiceUtterance {
        if (!ear) return VoiceUtterance(VoiceText(words))
        // An utterance the ear already triaged: the host turn is open and decided when the responder gets it.
        val turn = VoiceTurnRef("voice-e${++counter}")
        val decided = turns.open(TriageContext.Primary.forTurn(turn, VoiceText(words), null, null))
        return utteranceOf(VoiceUtterance(VoiceText(words)), decided, turns) { FollowUp.LOOP_MODE }
    }

    override fun answerWith(sentences: List<String>) {
        host.script = { HostScript.Answer(sentences = sentences.map { SaidSentence(it) }) }
    }

    override fun failWith(code: VoiceErrorCode) {
        host.script = { HostScript.Fail(code) }
    }

    override fun escalate(ack: String?) {
        host.script = { HostScript.Escalate(ack) }
    }

    override fun stoppedTurns(): List<VoiceTurnRef> = host.cancelled

    override suspend fun escalationEvents(): List<VoiceReplyEvent> {
        val utterance = utterance("hello")
        if (!ear) return withTimeout(WAIT_MS) { responder.respond(utterance).events.toList() }
        utterance.decision.shouldBeInstanceOf<VoiceDecision.EscalateToCall>()
        val listening = VoiceLoopMachine.reduce(LoopModel(VoiceLoopConfig()), LoopInput.Activate(VoiceActivationKind.TAP))
        val start = VoiceLoopMachine.reduce(listening.model, LoopInput.FromEar(VoiceEarEvent.EndOfTurn(utterance)))
        start.effects.filterIsInstance<LoopEffect.Respond>().shouldBeEmpty()
        val spoken = start.effects.filterIsInstance<LoopEffect.Speak>()
        val events = spoken.map { VoiceReplyEvent.Segment(it.segment.text) }.toMutableList<VoiceReplyEvent>()
        var model = start.model
        val effects = start.effects.toMutableList()
        spoken.forEach { speech ->
            val started = VoiceLoopMachine.reduce(model, LoopInput.FromMouth(VoiceMouthEvent.Started(speech.segment.id)))
            val finished = VoiceLoopMachine.reduce(started.model, LoopInput.FromMouth(VoiceMouthEvent.Finished(speech.segment.id)))
            model = finished.model
            effects += started.effects + finished.effects
        }
        events += effects.filterIsInstance<LoopEffect.EscalateToCall>().map { VoiceReplyEvent.EscalateToCall(it.escalation) }
        events += VoiceReplyEvent.Completed
        return events
    }
}

internal fun responderSubject(name: String, build: () -> ResponderHarness): ContractSubject<ResponderHarness> =
    ContractSubject(name, { build() })

/**
 * The laws of a triage-aware responder: its reply is the host's sentences in order, each whole; a
 * reply ends exactly once, with its own end; an escalation is asked for as an event and not spoken as
 * text; a host failure ends the reply with the host's code; and cancelling a reply that never started
 * or already ended stops nothing.
 */
internal abstract class TriageResponderContractSpec(
    subject: ContractSubject<ResponderHarness>,
) : ContractSpec<ResponderHarness>(subject, { triageResponderLaws() })

private suspend fun ResponderHarness.collect(words: String = "hello"): List<VoiceReplyEvent> =
    withTimeout(WAIT_MS) { responder.respond(utterance(words)).events.toList() }

private fun List<VoiceReplyEvent>.sentences(): List<String> =
    filterIsInstance<VoiceReplyEvent.Segment>().map { it.text.value }

private fun ContractScope<ResponderHarness>.triageResponderLaws() {
    law("a reply is the host's sentences in order, each whole, then its end") {
        answerWith(listOf("It is sunny.", "Take a hat."))
        val events = collect()
        events.sentences() shouldContainExactly listOf("It is sunny.", "Take a hat.")
        events.last() shouldBe VoiceReplyEvent.Completed
    }
    law("a reply ends exactly once and nothing follows its end") {
        answerWith(listOf("One.", "Two.", "Three."))
        val events = collect()
        events.count { it == VoiceReplyEvent.Completed || it is VoiceReplyEvent.Failed } shouldBe 1
        events.last() shouldBe VoiceReplyEvent.Completed
    }
    law("a host failure ends the reply with the host's code, for the responder") {
        failWith(VoiceErrorCode.UNREACHABLE)
        val end = collect().last()
        end.shouldBeInstanceOf<VoiceReplyEvent.Failed>()
        end.error.code shouldBe VoiceErrorCode.UNREACHABLE
        end.error.port shouldBe VoicePort.RESPONDER
    }
    law("an escalation says its acknowledgement, asks for the call as an event, and completes") {
        escalate("Let me call you.")
        val events = escalationEvents()
        events.sentences() shouldContainExactly listOf("Let me call you.")
        events.filterIsInstance<VoiceReplyEvent.EscalateToCall>().size shouldBe 1
        events.filterIsInstance<VoiceReplyEvent.Text>().shouldBeEmpty()
        events.last() shouldBe VoiceReplyEvent.Completed
    }
    law("the call a reply asks for names the host turn and carries no words") {
        escalate(null)
        val call = escalationEvents().filterIsInstance<VoiceReplyEvent.EscalateToCall>().single().escalation
        call.shouldBeInstanceOf<CallEscalation>()
        call.turn?.value?.isNotBlank() shouldBe true
    }
    law("cancelling a reply that was never collected stops nothing") {
        val reply: VoiceReply = responder.respond(utterance("hello"))
        reply.cancel() shouldBe VoiceCancelOutcome.ALREADY_FINISHED
        stoppedTurns().shouldBeEmpty()
    }
    law("cancelling a reply that already ended stops nothing") {
        answerWith(listOf("Done."))
        val reply = responder.respond(utterance("hello"))
        withTimeout(WAIT_MS) { reply.events.toList() }
        reply.cancel() shouldBe VoiceCancelOutcome.ALREADY_FINISHED
        stoppedTurns().shouldBeEmpty()
    }
    law("whatever sentences the host says arrive unchanged and in order") {
        checkAll(PropTestConfig(iterations = PROPERTY_RUNS), Arb.list(sentence, 1..MAX_SENTENCES)) { said ->
            answerWith(said)
            collect().sentences() shouldContainExactly said
        }
    }
}

/** A spoken sentence: words from a small alphabet, ending in a full stop. */
private val sentence = Arb.list(Arb.element("the", "sun", "is", "out", "today", "a", "hat", "helps"), 1..MAX_WORDS)
    .map { it.joinToString(" ") + "." }

private const val WAIT_MS = 5_000L
private const val PROPERTY_RUNS = 25
private const val MAX_WORDS = 24
private const val MAX_SENTENCES = 5

/** The pipeline responder, whether the ear triaged the utterance first or the responder triages it itself. */
internal class TriageResponderAfterEarContractTest : TriageResponderContractSpec(
    responderSubject("TriageResponder (ear triaged)") { TriageResponderHarness(ear = true) },
)

/** The pipeline responder triaging an utterance no ear triaged. */
internal class TriageResponderAloneContractTest : TriageResponderContractSpec(
    responderSubject("TriageResponder (alone)") { TriageResponderHarness(ear = false) },
)

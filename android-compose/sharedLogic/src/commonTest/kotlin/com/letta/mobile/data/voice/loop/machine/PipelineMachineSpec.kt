package com.letta.mobile.data.voice.loop.machine

import com.letta.mobile.data.voice.CallEscalation
import com.letta.mobile.data.voice.FollowUp
import com.letta.mobile.data.voice.SpeechStopReason
import com.letta.mobile.data.voice.VoiceConversationMode
import com.letta.mobile.data.voice.VoiceDecision
import com.letta.mobile.data.voice.VoiceError
import com.letta.mobile.data.voice.VoiceErrorCode
import com.letta.mobile.data.voice.VoiceLoopConfig
import com.letta.mobile.data.voice.VoicePhase
import com.letta.mobile.data.voice.VoicePort
import com.letta.mobile.data.voice.VoiceText
import com.letta.mobile.data.voice.VoiceTurnRef
import com.letta.mobile.data.voice.VoiceUtterance
import com.letta.mobile.data.voice.activation.VoiceActivationKind
import com.letta.mobile.data.voice.engine.SpeechSegmentId
import com.letta.mobile.data.voice.engine.VoiceEarEvent
import com.letta.mobile.data.voice.engine.VoiceMouthEvent
import com.letta.mobile.data.voice.loop.machine.rules.VoiceLoopMachine
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.list
import io.kotest.property.checkAll

/**
 * The loop additions of the hands-free pipeline, as the pure machine decides them: the microphone
 * changes hands exactly when the loop leaves or returns to rest, an escalation is handed out once and only
 * after the answer was spoken, a bounded follow-up window is the ear's outcome (never a loop timer), and
 * the ear's decision about listening on overrides the conversation mode.
 */
class PipelineMachineSpec : FunSpec({
    fun step(model: LoopModel, vararg inputs: LoopInput): Step =
        inputs.fold(Step(model)) { acc, input ->
            VoiceLoopMachine.reduce(acc.model, input).let { Step(it.model, acc.effects + it.effects) }
        }

    val idle = LoopModel(VoiceLoopConfig())
    val tap = LoopInput.Activate(VoiceActivationKind.TAP)
    val turnRef = VoiceTurnRef("voice-1")

    fun heard(utterance: VoiceUtterance) = LoopInput.FromEar(VoiceEarEvent.EndOfTurn(utterance))

    fun spoken(model: LoopModel): Step {
        val ids = model.speech.outstanding.keys.toList()
        return step(
            model, *ids.map { LoopInput.FromMouth(VoiceMouthEvent.Started(it)) }.toTypedArray(),
            *ids.map { LoopInput.FromMouth(VoiceMouthEvent.Finished(it)) }.toTypedArray(),
        )
    }

    test("leaving rest claims the microphone before anything else, once") {
        val started = step(idle, tap)
        started.effects.first() shouldBe LoopEffect.ClaimMicrophone
        started.effects.count { it == LoopEffect.ClaimMicrophone } shouldBe 1
        step(started.model, tap).effects.shouldBeEmpty()
    }

    test("returning to rest returns the microphone, after the ear is closed") {
        val running = step(idle, tap).model
        val stopped = step(running, LoopInput.Stop())
        stopped.effects.last() shouldBe LoopEffect.ReturnMicrophone
        stopped.model.phase shouldBe VoicePhase.IDLE
    }

    test("the microphone never moves between turns of one session") {
        val running = step(idle, tap).model
        val turn = step(running, heard(VoiceUtterance(VoiceText("hi"))))
        turn.effects.none { it == LoopEffect.ClaimMicrophone || it == LoopEffect.ReturnMicrophone } shouldBe true
    }

    test("a failure returns the microphone like any other return to rest") {
        val running = step(idle, tap).model
        val failed = step(running, LoopInput.Fault(VoiceError(VoiceErrorCode.ENGINE_FAILED, VoicePort.EAR)))
        failed.model.phase shouldBe VoicePhase.FAILED
        failed.effects shouldContain LoopEffect.ReturnMicrophone
    }

    test("an escalation is handed out once, after the answer was spoken, and never before") {
        val running = step(idle, tap).model
        val utterance = VoiceUtterance(
            VoiceText("let's talk"),
            immediateReply = VoiceText("Let me call you."),
            decision = VoiceDecision.EscalateToCall(wantsSeedAudio = true),
            turn = turnRef,
        )
        val answered = step(running, heard(utterance))
        answered.effects.filterIsInstance<LoopEffect.EscalateToCall>().shouldBeEmpty()
        answered.effects.filterIsInstance<LoopEffect.Respond>().shouldBeEmpty()
        val done = spoken(answered.model)
        done.effects.filterIsInstance<LoopEffect.EscalateToCall>().map { it.escalation } shouldContainExactly
            listOf(CallEscalation(turnRef, wantsSeedAudio = true))
        step(done.model, LoopInput.Fault(VoiceError(VoiceErrorCode.UNRESPONSIVE, VoicePort.LOOP)))
            .effects.filterIsInstance<LoopEffect.EscalateToCall>().shouldBeEmpty()
    }

    test("an escalation with nothing to say is handed out at once, and the conversation ends") {
        val running = step(idle, tap).model
        val utterance = VoiceUtterance(
            VoiceText("call me"), decision = VoiceDecision.EscalateToCall(), turn = turnRef, followUp = FollowUp.END,
        )
        val answered = step(running, heard(utterance))
        answered.effects.filterIsInstance<LoopEffect.EscalateToCall>().size shouldBe 1
        answered.model.phase shouldBe VoicePhase.IDLE
    }

    test("a reply that asks for a call hands it out after the reply, once") {
        val running = step(idle, tap).model
        val asked = step(running, heard(VoiceUtterance(VoiceText("hello"), turn = turnRef)))
        val key = asked.effects.filterIsInstance<LoopEffect.Respond>().single().turn
        val call = LoopInput.FromReply(key, ReplySignal.Escalate(CallEscalation(turnRef)))
        val first = step(asked.model, call, LoopInput.FromReply(key, ReplySignal.Completed))
        first.effects.filterIsInstance<LoopEffect.EscalateToCall>().size shouldBe 1
        step(first.model, call).effects.filterIsInstance<LoopEffect.EscalateToCall>().shouldBeEmpty()
    }

    test("a stale turn's request for a call is dropped") {
        val running = step(idle, tap).model
        val stale = step(running, LoopInput.FromReply(TurnKey(99), ReplySignal.Escalate(CallEscalation(turnRef))))
        stale.effects.shouldBeEmpty()
    }

    test("a follow-up window asks the ear to bound it and keeps listening, even from a single shot") {
        val single = LoopModel(VoiceLoopConfig(mode = VoiceConversationMode.SINGLE_SHOT))
        val running = step(single, tap).model
        val asked = step(running, heard(VoiceUtterance(VoiceText("hello"), turn = turnRef, followUp = FollowUp.WINDOW)))
        val key = asked.effects.filterIsInstance<LoopEffect.Respond>().single().turn
        val done = step(
            asked.model, LoopInput.FromReply(key, ReplySignal.Segment(VoiceText("Hi."))), LoopInput.FromReply(key, ReplySignal.Completed),
        )
        spoken(done.model).let { settled ->
            settled.effects shouldContain LoopEffect.OpenFollowUpWindow
            settled.model.phase shouldBe VoicePhase.LISTENING
            settled.model.window shouldBe true
        }
    }

    test("the window closes on the ear's own outcome, and then the loop is idle") {
        val windowed = LoopModel(VoiceLoopConfig(), phase = VoicePhase.LISTENING, window = true, followUp = FollowUp.WINDOW)
        val closed = step(windowed, LoopInput.FromEar(VoiceEarEvent.FollowUpClosed))
        closed.model.phase shouldBe VoicePhase.IDLE
        closed.model.window shouldBe false
        closed.effects.last() shouldBe LoopEffect.ReturnMicrophone
    }

    test("speech in the window keeps it from closing, and the turn heard in it settles it") {
        val windowed = LoopModel(VoiceLoopConfig(), phase = VoicePhase.LISTENING, window = true, followUp = FollowUp.WINDOW)
        val speaking = step(windowed, LoopInput.FromEar(VoiceEarEvent.SpeechStarted))
        speaking.model.window shouldBe false
        step(speaking.model, LoopInput.FromEar(VoiceEarEvent.FollowUpClosed)).model.phase shouldBe VoicePhase.LISTENING
    }

    test("an ear that cannot bound the window leaves the decision to the conversation mode") {
        val single = LoopModel(VoiceLoopConfig(mode = VoiceConversationMode.SINGLE_SHOT), phase = VoicePhase.LISTENING, window = true)
        step(single, LoopInput.WindowUnbounded).model.phase shouldBe VoicePhase.IDLE
        val continuous = LoopModel(VoiceLoopConfig(), phase = VoicePhase.LISTENING, window = true)
        step(continuous, LoopInput.WindowUnbounded).model.phase shouldBe VoicePhase.LISTENING
    }

    test("the ear can end the conversation after an answer, even in a continuous loop") {
        val running = step(idle, tap).model
        val asked = step(running, heard(VoiceUtterance(VoiceText("goodbye"), turn = turnRef, followUp = FollowUp.END)))
        val key = asked.effects.filterIsInstance<LoopEffect.Respond>().single().turn
        val done = step(
            asked.model, LoopInput.FromReply(key, ReplySignal.Segment(VoiceText("Bye."))), LoopInput.FromReply(key, ReplySignal.Completed),
        )
        spoken(done.model).model.phase shouldBe VoicePhase.IDLE
    }

    test("a stop clears the window, the follow-up decision and a pending escalation") {
        val pending = LoopModel(
            VoiceLoopConfig(), phase = VoicePhase.LISTENING, window = true, followUp = FollowUp.WINDOW,
            escalation = CallEscalation(turnRef),
        )
        val stopped = step(pending, LoopInput.Stop()).model
        stopped.window shouldBe false
        stopped.followUp shouldBe FollowUp.LOOP_MODE
        stopped.escalation shouldBe null
    }

    test("a follow-up decision applies to one answer and is forgotten when the next session starts") {
        val decided = LoopModel(VoiceLoopConfig(), followUp = FollowUp.END)
        step(decided, tap).model.followUp shouldBe FollowUp.LOOP_MODE
    }

    test("whatever sequence of inputs, the microphone is claimed and returned in strict alternation") {
        val inputs = listOf(
            tap, LoopInput.EndTurn, LoopInput.Stop(), LoopInput.WindowUnbounded,
            LoopInput.FromEar(VoiceEarEvent.SpeechStarted), LoopInput.FromEar(VoiceEarEvent.FollowUpClosed),
            heard(VoiceUtterance(VoiceText("hi"), turn = turnRef, followUp = FollowUp.WINDOW)),
            heard(VoiceUtterance(VoiceText("call"), decision = VoiceDecision.EscalateToCall(), turn = turnRef)),
            LoopInput.FromMouth(VoiceMouthEvent.Finished(SpeechSegmentId(1))),
            LoopInput.Fault(VoiceError(VoiceErrorCode.ENGINE_FAILED, VoicePort.EAR)),
        )
        checkAll(PropTestConfig(iterations = RUNS), Arb.list(Arb.element(inputs), 1..LENGTH)) { sequence ->
            var model = idle
            val moves = mutableListOf<LoopEffect>()
            sequence.forEach { input ->
                val next = VoiceLoopMachine.reduce(model, input)
                moves += next.effects.filter { it == LoopEffect.ClaimMicrophone || it == LoopEffect.ReturnMicrophone }
                model = next.model
            }
            moves.zipWithNext().all { (a, b) -> a != b } shouldBe true
            // Held exactly while the loop is out of rest.
            val held = moves.lastOrNull() == LoopEffect.ClaimMicrophone
            held shouldBe (model.phase != VoicePhase.IDLE && model.phase != VoicePhase.FAILED)
            // A stop always ends at rest.
            VoiceLoopMachine.reduce(model, LoopInput.Stop()).model.phase shouldBe VoicePhase.IDLE
        }
    }

    test("stopping while speaking still stops the mouth and returns the microphone") {
        val running = step(idle, tap).model
        val asked = step(running, heard(VoiceUtterance(VoiceText("hi"), turn = turnRef)))
        val key = asked.effects.filterIsInstance<LoopEffect.Respond>().single().turn
        val speaking = step(asked.model, LoopInput.FromReply(key, ReplySignal.Segment(VoiceText("Hello."))))
        val stopped = step(speaking.model, LoopInput.Stop())
        stopped.effects shouldContain LoopEffect.StopMouth(SpeechStopReason.MODE_STOPPED)
        stopped.effects.last() shouldBe LoopEffect.ReturnMicrophone
    }
})

private const val RUNS = 200
private const val LENGTH = 24

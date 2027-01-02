package ca.oculair.baken.data.voice.loop.machine.rules

import ca.oculair.baken.data.voice.loop.machine.ReplySignal
import ca.oculair.baken.data.voice.VoiceTimelineId
import ca.oculair.baken.data.voice.AudioLevel
import ca.oculair.baken.data.voice.FollowUp
import ca.oculair.baken.data.voice.SpeechSkipReason
import ca.oculair.baken.data.voice.SpeechStopReason
import ca.oculair.baken.data.voice.VoiceConversationMode
import ca.oculair.baken.data.voice.VoiceError
import ca.oculair.baken.data.voice.VoicePhase
import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.engine.SpeechSegment
import ca.oculair.baken.data.voice.engine.SpeechSegmentId
import ca.oculair.baken.data.voice.loop.machine.LateState
import ca.oculair.baken.data.voice.loop.machine.LoopEffect
import ca.oculair.baken.data.voice.loop.machine.LoopModel
import ca.oculair.baken.data.voice.loop.machine.LoopView
import ca.oculair.baken.data.voice.loop.machine.PendingReply
import ca.oculair.baken.data.voice.loop.machine.SpeechQueue
import ca.oculair.baken.data.voice.loop.machine.Step
import ca.oculair.baken.data.voice.loop.machine.TurnState
import ca.oculair.baken.data.voice.tone.ToneCues

/** This model with its view changed by [change]. */
internal fun LoopModel.withView(change: LoopView.() -> LoopView): LoopModel = copy(view = view.change())

/** This model with its turn changed by [change]. */
internal fun LoopModel.withTurn(change: TurnState.() -> TurnState): LoopModel = copy(turn = turn.change())

/** This model with no speech outstanding and nothing shown as playing. */
internal fun LoopModel.silenced(): LoopModel = copy(
    speech = SpeechQueue(nextId = speech.nextId),
    view = view.copy(speaking = null, outputLevel = AudioLevel.Silent),
)

/** A [LoopEffect.SpeechSkipped] for [segments], or nothing when there were none. */
internal fun skipped(reason: SpeechSkipReason, segments: Int): List<LoopEffect> =
    if (segments > 0) listOf(LoopEffect.SpeechSkipped(reason, segments)) else emptyList()

/** Whether any answer may still arrive: pending, being interrupted, or delegated. */
private fun LoopModel.hasAnswers(): Boolean {
    val open = turn.replies.isNotEmpty() || turn.interrupting.isNotEmpty()
    return open || late.delegated.isNotEmpty()
}

/** Transitions shared by every rule set. */
internal object Transitions {
    /** Stops everything and settles in [phase] (IDLE or FAILED), reporting [failure]. */
    fun halt(model: LoopModel, phase: VoicePhase, failure: VoiceError?): Step {
        val effects = buildList {
            if (model.outputActive) add(LoopEffect.StopMouth(SpeechStopReason.MODE_STOPPED))
            if (model.hasAnswers()) add(LoopEffect.CancelAllReplies)
        }
        val halted = model.copy(
            phase = phase,
            turn = TurnState(nextKey = model.turn.nextKey),
            speech = SpeechQueue(nextId = model.speech.nextId),
            late = LateState(),
            view = model.view.copy(
                speaking = null,
                outputLevel = AudioLevel.Silent,
                failure = failure,
                partial = null,
                turnFailure = null,
                retryUtterance = null,
            ),
            pendingRetry = null,
            escalation = null,
            followUp = FollowUp.LOOP_MODE,
            window = false,
        )
        return Step(halted, effects)
    }

    /** Stops everything and reports [error]: only for failures the loop cannot go on after. */
    fun fail(model: LoopModel, error: VoiceError): Step = halt(model, VoicePhase.FAILED, error)

    /**
     * Queues [text] for the mouth under a new segment id, for the speech queue's current owner. A
     * tone cue the text starts with ([ToneCues.tag]) becomes the segment's tone, not its words: only
     * the words are kept as outstanding, so the speaking view never shows a cue.
     */
    fun speak(model: LoopModel, text: VoiceText, source: VoiceTimelineId? = null): Step {
        val id = SpeechSegmentId(model.speech.nextId)
        val (tone, untagged) = ToneCues.untag(text.value)
        val words = VoiceText(untagged)
        val speech = model.speech.copy(outstanding = model.speech.outstanding + (id to words), nextId = model.speech.nextId + 1)
        val piece = SpeechSegment(id, words, tone, speech.ownerTurn, source)
        return Step(model.copy(speech = speech), listOf(LoopEffect.Speak(piece)))
    }

    /**
     * Queues every text in [texts] for [reply] (null: standalone speech), moves to speaking and
     * flushes: these texts are complete, so a buffering mouth must not wait for more.
     */
    fun speakAll(model: LoopModel, texts: List<VoiceText>, reply: PendingReply? = null): Step =
        speakLate(model, texts.mapIndexed { i, text -> ReplySignal.Segment(text, reply?.heldIds?.getOrNull(i)) }, reply)

    fun speakLate(model: LoopModel, texts: List<ReplySignal.Segment>, reply: PendingReply? = null): Step {
        val owned = model.speech.copy(owner = reply?.key, ownerTurn = reply?.utterance?.turn)
        val speaking = model.copy(phase = VoicePhase.SPEAKING, speech = owned)
        return texts.fold(Step(speaking)) { step, text ->
            val next = speak(step.model, text.text, text.messageId)
            Step(next.model, step.effects + next.effects)
        } + listOf(LoopEffect.FlushMouth)
    }

    /** Speaks the late text held while the person was speaking. */
    fun speakHeld(model: LoopModel): Step =
        speakLate(model.copy(late = model.late.copy(held = emptyList())), model.late.held)

    /** After the queue drained (or nothing was playing): the pending answers move on. */
    fun maybeFinish(model: LoopModel): Step = if (model.outputActive) Step(model) else resume(model)

    /**
     * The next pending answer takes its turn once nothing is playing: answers that ended with
     * nothing to say are dropped, an answer holding text is spoken, an open one is awaited in
     * THINKING, and with none left the turn is over. While the person is speaking (their turn is
     * open) nothing starts (with nothing left to await, the loop shows that it is listening to
     * them); a turn that has closed and is only being transcribed holds nothing back.
     */
    fun resume(model: LoopModel): Step {
        val head = model.turn.head
        return when {
            model.turn.userSpeaking -> Step(if (head == null) model.copy(phase = VoicePhase.LISTENING) else model)
            head == null -> afterTurn(model)
            !head.open && head.held.isEmpty() -> resume(model.withTurn { without(head.key) })
            head.held.isNotEmpty() -> promote(model, head)
            else -> Step(model.copy(phase = VoicePhase.THINKING))
        }
    }

    /** Speaks the text [head] held; a head that has ended leaves the queue (its speech plays on). */
    private fun promote(model: LoopModel, head: PendingReply): Step {
        // An answer to words offered early waits, whatever it holds, until the turn confirms them.
        if (head.key == model.turn.tentative) return Step(model.copy(phase = VoicePhase.THINKING))
        val emptied = model.withTurn {
            if (head.open) update(head.key) { copy(held = emptyList(), heldIds = emptyList()) } else without(head.key)
        }
        return speakAll(emptied, head.held, reply = head)
    }

    /**
     * No answer is pending: hand out the call the host asked for, then speak held late text, or go
     * back to listening (or idle).
     */
    fun afterTurn(model: LoopModel): Step {
        val cleared = model.withView { copy(speaking = null, outputLevel = AudioLevel.Silent) }
        val call = FollowUps.releaseEscalation(cleared)
        val next = if (call.model.late.held.isNotEmpty()) speakHeld(call.model) else FollowUps.rest(call.model)
        return next.after(call.effects)
    }
}

/**
 * What happens after the last answer: the ear's decision about listening on ([FollowUp]) over the
 * loop's own conversation mode, and a call the host asked for. Neither involves a timer of the
 * loop's: a bounded window is closed by the ear's own outcome.
 */
internal object FollowUps {
    /** The call the host asked for leaves the model as an effect, once. */
    fun releaseEscalation(model: LoopModel): Step {
        val call = model.escalation ?: return Step(model)
        return Step(model.copy(escalation = null), listOf(LoopEffect.EscalateToCall(call)))
    }

    /**
     * Listening again: while the person's last turn is still being transcribed, or while a bounded
     * window is open, always; otherwise the ear's decision (end the conversation, or open a bounded
     * window, even from a single shot), else a single shot goes idle and a continuous loop listens on.
     */
    fun rest(model: LoopModel): Step = when {
        model.turn.transcribing > 0 || model.window -> Step(model.copy(phase = VoicePhase.LISTENING))
        model.followUp == FollowUp.END -> Step(model.copy(phase = VoicePhase.IDLE, followUp = FollowUp.LOOP_MODE))
        model.followUp == FollowUp.WINDOW ->
            Step(model.copy(phase = VoicePhase.LISTENING, window = true), listOf(LoopEffect.OpenFollowUpWindow))
        model.config.mode == VoiceConversationMode.CONTINUOUS -> Step(model.copy(phase = VoicePhase.LISTENING))
        else -> Step(model.copy(phase = VoicePhase.IDLE))
    }

    /** The ear could not bound the window it was asked for: back to the loop's own mode. */
    fun unbounded(model: LoopModel): Step {
        if (!model.window || model.phase != VoicePhase.LISTENING) return Step(model)
        return rest(model.copy(window = false, followUp = FollowUp.LOOP_MODE))
    }

    /**
     * The ear's window closed with nothing said: the loop is done listening, unless the person is
     * mid-turn or answers are pending. Closed while the loop speaks (a late or unprompted reply
     * started in the window, the ear still recognising over echo-cancelled playback), the loop no
     * longer counts on it: once the speech has played it asks the ear for a fresh one ([rest]).
     */
    fun windowClosed(model: LoopModel): Step {
        if (!model.window) return Step(model)
        if (model.phase != VoicePhase.LISTENING) return Step(model.copy(window = false))
        val quiet = model.turn.replies.isEmpty() && !model.turn.userSpeaking && model.turn.transcribing == 0
        if (!quiet) return Step(model)
        return Step(model.copy(phase = VoicePhase.IDLE, window = false, followUp = FollowUp.LOOP_MODE))
    }
}

/** The person cutting in: by voice over the answer being spoken, or by a tap or a key. */
internal object Interrupts {
    /**
     * The person spoke over the answer being spoken: playback stops at once and the rest of that
     * answer is dropped (its run is asked to stop when it is still streaming). Answers queued
     * behind it stay pending and are spoken after the person's turn.
     */
    fun bargeIn(model: LoopModel): Step {
        val speaking = model.speech.owner?.let(model.turn::find)
        val effects = buildList {
            if (model.outputActive) add(LoopEffect.StopMouth(SpeechStopReason.BARGE_IN))
            addAll(skipped(SpeechSkipReason.BARGE_IN, model.speech.outstanding.size))
            speaking?.let { add(LoopEffect.RequestInterrupt(it.key)) }
        }
        val turn = if (speaking == null) model.turn else stopping(model.turn, listOf(speaking))
        val listening = model.silenced().copy(phase = VoicePhase.LISTENING, turn = turn.copy(userSpeaking = true))
        return Step(listening, effects)
    }

    /**
     * The person interrupted (a tap or a key while answering): playback stops, every pending answer
     * is dropped and the open ones are asked to stop, and the loop listens.
     */
    fun interruptAll(model: LoopModel): Step {
        val replies = model.turn.replies
        val open = replies.filter { it.open }
        val dropped = model.speech.outstanding.size + replies.sumOf { it.held.size }
        val effects = buildList {
            if (model.outputActive) add(LoopEffect.StopMouth(SpeechStopReason.BUTTON))
            addAll(skipped(SpeechSkipReason.INTERRUPTED, dropped))
            open.forEach { add(LoopEffect.RequestInterrupt(it.key)) }
        }
        val turn = stopping(model.turn, open).copy(replies = emptyList(), tentative = null)
        return Step(model.silenced().copy(phase = VoicePhase.LISTENING, turn = turn), effects)
    }

    /** [turn] with [stopped] taken out of the pending answers and marked as interrupting. */
    private fun stopping(turn: TurnState, stopped: List<PendingReply>): TurnState {
        val keys = stopped.mapTo(mutableSetOf()) { it.key }
        return turn.copy(replies = turn.replies.filterNot { it.key in keys }, interrupting = turn.interrupting + keys)
    }
}

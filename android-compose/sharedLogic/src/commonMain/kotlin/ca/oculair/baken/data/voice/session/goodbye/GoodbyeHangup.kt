package ca.oculair.baken.data.voice.session.goodbye

import ca.oculair.baken.data.voice.VoiceDecision
import ca.oculair.baken.data.voice.VoicePhase
import ca.oculair.baken.data.voice.engine.VoiceEar
import ca.oculair.baken.data.voice.engine.VoiceEarEvent
import ca.oculair.baken.data.voice.loop.VoiceLoopState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlin.time.Duration

/**
 * Hangs up the turn-based loop after the person clearly says goodbye ([GoodbyeIntent], final transcripts only): the loop
 * answers that turn as usual (the one farewell), and once that answer has finished playing and nothing else is pending,
 * [onHangUp] runs after [grace] of quiet. The person speaking again at any point before it (a new turn, even a partial
 * one) cancels the hang-up and the loop carries on. Fed by [watching] (the ear's events) and [follow]ed loop states; all
 * decisions run on one coroutine, so the two feeds never race.
 */
internal class GoodbyeHangup(
    scope: CoroutineScope,
    private val grace: Duration,
    private val onHangUp: () -> Unit,
) {
    private sealed interface Input {
        data object Goodbye : Input
        data object Spoke : Input
        class Loop(val state: VoiceLoopState) : Input
        class Elapsed(val token: Int) : Input
    }

    private enum class Stage { NONE, ANSWERING, GRACE }

    // A dropped Spoke or Loop state could hang up on a person still talking, so nothing is ever dropped. The producers are
    // one call's ear events and loop states, read on the same scope, so the backlog stays small.
    // overflow: losing an input could end a call the person is still in; one call's events, drained continuously.
    private val inputs = Channel<Input>(Channel.UNLIMITED)
    private var stage = Stage.NONE
    private var answerSeen = false
    private var token = 0
    private var timer: Job? = null

    init {
        scope.launch {
            for (input in inputs) apply(input, scope)
        }
    }

    /** [ear] as the loop hears it, with its events also read for the goodbye. */
    fun watching(ear: VoiceEar): VoiceEar = object : VoiceEar by ear {
        override fun listen(): Flow<VoiceEarEvent> = flow {
            ear.listen().collect { event ->
                note(event)
                emit(event)
            }
        }
    }

    /** One state of the loop. */
    fun follow(state: VoiceLoopState) {
        inputs.trySend(Input.Loop(state))
    }

    private fun note(event: VoiceEarEvent) {
        val input = when (event) {
            is VoiceEarEvent.EndOfTurn ->
                if (event.utterance.decision.isAnswered() && GoodbyeIntent.isGoodbye(event.utterance.text)) Input.Goodbye else Input.Spoke
            VoiceEarEvent.SpeechStarted, is VoiceEarEvent.PartialTranscript, is VoiceEarEvent.TentativeEndOfTurn -> Input.Spoke
            else -> return
        }
        inputs.trySend(input)
    }

    private fun VoiceDecision.isAnswered(): Boolean = this !is VoiceDecision.EscalateToCall

    private fun apply(input: Input, scope: CoroutineScope) {
        when (input) {
            Input.Goodbye -> {
                cancel()
                stage = Stage.ANSWERING
            }
            Input.Spoke -> cancel()
            is Input.Loop -> loopMoved(input.state, scope)
            is Input.Elapsed -> if (stage == Stage.GRACE && input.token == token) {
                stage = Stage.NONE
                onHangUp()
            }
        }
    }

    private fun loopMoved(state: VoiceLoopState, scope: CoroutineScope) {
        when (stage) {
            Stage.NONE -> Unit
            Stage.ANSWERING -> answering(state, scope)
            Stage.GRACE -> if (state.userSpeaking || state.busy()) cancel()
        }
    }

    /** The farewell is being answered: the grace starts once that answer has been seen and the loop is at rest again. */
    private fun answering(state: VoiceLoopState, scope: CoroutineScope) {
        if (state.phase == VoicePhase.FAILED) return cancel()
        if (state.busy()) answerSeen = true
        if (answerSeen && state.atRest()) startGrace(scope)
    }

    /** An answer is awaited, pending or playing. */
    private fun VoiceLoopState.busy(): Boolean =
        pendingReplies > 0 || phase == VoicePhase.THINKING || phase == VoicePhase.SPEAKING

    /** Nothing is playing, awaited or being said, and no delegated answer is still due. */
    private fun VoiceLoopState.atRest(): Boolean =
        (phase == VoicePhase.LISTENING || phase == VoicePhase.IDLE) && !busy() && !userSpeaking && !awaitingLateReply

    private fun startGrace(scope: CoroutineScope) {
        stage = Stage.GRACE
        val mine = ++token
        timer = scope.launch {
            delay(grace)
            inputs.send(Input.Elapsed(mine))
        }
    }

    private fun cancel() {
        stage = Stage.NONE
        answerSeen = false
        token++
        timer?.cancel()
        timer = null
    }
}

package ca.oculair.baken.data.voice.pipeline

import ca.oculair.baken.data.voice.engine.IncomingReply
import ca.oculair.baken.data.voice.engine.IncomingReplies
import kotlinx.coroutines.flow.emptyFlow
import ca.oculair.baken.data.voice.CallEscalation
import ca.oculair.baken.data.voice.VoiceError
import ca.oculair.baken.data.voice.VoiceErrorCode
import ca.oculair.baken.data.voice.VoicePort
import ca.oculair.baken.data.voice.VoiceTurnRef
import ca.oculair.baken.data.voice.VoiceUtterance
import ca.oculair.baken.data.voice.engine.VoiceCancelOutcome
import ca.oculair.baken.data.voice.engine.VoiceReply
import ca.oculair.baken.data.voice.engine.VoiceReplyEvent
import ca.oculair.baken.data.voice.engine.VoiceResponder
import ca.oculair.baken.data.voice.host.client.turn.TriageRoute
import ca.oculair.baken.data.voice.host.client.turn.TurnEnd
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow

/**
 * The responder of the hands-free pipeline: it maps the host's typed triage to the loop's reply and
 * streams it.
 *
 * - An utterance the ear already triaged ([VoiceUtterance.turn] set; the loop calls a responder only
 *   for [VoiceDecision.Respond] and [VoiceDecision.Act]) follows that host turn: every sentence the
 *   host says, whole ([VoiceReplyEvent.Segment], so the mouth finds the audio the host sent for it),
 *   then its end. A quick action's confirmation is such a sentence.
 * - An utterance with no host turn (the ear's triage failed, or the ear is not this pipeline's) is
 *   triaged here, with the same [turns], so the person never loses a turn to an ear that could not
 *   reach the host: a failure here is the turn's failure with its code, and the loop offers the retry.
 *   The turn's other decisions are applied: an ignored turn ends with nothing said, an escalation says
 *   its acknowledgement and asks for the call ([VoiceReplyEvent.EscalateToCall]).
 *
 * A turn the host ended as escalated asks for the call too, whichever ear decided it. Cancelling stops
 * the host turn and reports how it ended; a turn that already ended reports it as finished.
 *
 * [respond] is called from one coroutine at a time (the loop's).
 */
internal class TriageResponder(
    private val turns: HostTurns,
    private val context: TriageContext = TriageContext.Primary,
    private val ids: TurnIds = TurnIds.Random,
    override val incoming: Flow<IncomingReply> = emptyFlow(),
) : VoiceResponder, IncomingReplies {
    override fun respond(utterance: VoiceUtterance): VoiceReply = HostTurnReply(turns, context, ids, utterance)
}

/** One reply: the triage when it is still to be done, then the host turn's sentences. */
private class HostTurnReply(
    private val turns: HostTurns,
    private val context: TriageContext,
    private val ids: TurnIds,
    private val utterance: VoiceUtterance,
) : VoiceReply {
    /** The host turn owned by this reply, set only during collection after claiming or opening it. */
    private val turn = MutableStateFlow<VoiceTurnRef?>(null)
    private val finished = MutableStateFlow(false)

    override val events: Flow<VoiceReplyEvent> = flow {
        try {
            // The ear's host turn, when its text is still there to follow; otherwise (no ear triage, or this is a retry of a
            // reply already followed) the turn is triaged here, as a new one.
            val claimed = utterance.turn?.let { host -> turns.sentences(host)?.let { host to it } }
            if (claimed != null) {
                turn.value = claimed.first
                follow(claimed.first, claimed.second)
            } else {
                triage()?.also { turn.value = it }?.let { host -> follow(host, turns.sentences(host)) }
            }
        } finally {
            finished.value = true
        }
    }

    /** Triages by itself; null when the turn ended there (already reported). */
    private suspend fun FlowCollector<VoiceReplyEvent>.triage(): VoiceTurnRef? {
        val id = ids.next()
        return when (val decided = turns.open(context.forTurn(id, utterance.text, null, null))) {
            is TurnTriage.Failed -> {
                // No host turn ever existed for it (or it ended undecided): the failure is this reply's.
                turns.forget(id)
                emit(decided.code?.let { VoiceReplyEvent.Failed(VoiceError(it, VoicePort.RESPONDER)) } ?: VoiceReplyEvent.Completed)
                null
            }
            is TurnTriage.Decided -> decide(decided)
        }
    }

    private suspend fun FlowCollector<VoiceReplyEvent>.decide(decided: TurnTriage.Decided): VoiceTurnRef? {
        when (decided.route) {
            TriageRoute.IGNORE -> return finishQuietly(decided.turn)
            TriageRoute.ESCALATE -> {
                decided.ack?.let { emit(VoiceReplyEvent.Segment(it)) }
                emit(VoiceReplyEvent.EscalateToCall(CallEscalation(decided.turn, decided.wantsSeedAudio)))
                emit(VoiceReplyEvent.Completed)
                return null
            }
            else -> return decided.turn
        }
    }

    private suspend fun FlowCollector<VoiceReplyEvent>.finishQuietly(host: VoiceTurnRef): VoiceTurnRef? {
        turns.forget(host)
        emit(VoiceReplyEvent.Completed)
        return null
    }

    private suspend fun FlowCollector<VoiceReplyEvent>.follow(host: VoiceTurnRef, sentences: Flow<TurnText>?) {
        sentences ?: return emit(failed(VoiceErrorCode.NOT_DELIVERED))
        var ended = false
        sentences.collect { item ->
            if (ended) return@collect
            when (item) {
                is TurnText.Sentence -> emit(VoiceReplyEvent.Segment(item.text, item.messageId))
                is TurnText.End -> {
                    ended = true
                    emit(endOf(item, host))
                }
            }
        }
        if (!ended) emit(VoiceReplyEvent.Completed)
    }

    /** How the host turn's end is told to the loop: a failure, a request for a call, or a plain end. */
    private suspend fun FlowCollector<VoiceReplyEvent>.endOf(end: TurnText.End, host: VoiceTurnRef): VoiceReplyEvent {
        val failure = end.failure
        return when {
            failure == VoiceErrorCode.CANCELLED -> VoiceReplyEvent.Failed(VoiceError(failure, VoicePort.RESPONDER))
            failure != null -> failed(failure)
            end.end == TurnEnd.ESCALATED -> {
                emit(VoiceReplyEvent.EscalateToCall(CallEscalation(host)))
                VoiceReplyEvent.Completed
            }
            // The agent did not answer in time: its late answer is a journal row, never spoken.
            end.end == TurnEnd.AGENT_UNAVAILABLE -> failed(VoiceErrorCode.TIMED_OUT)
            else -> VoiceReplyEvent.Completed
        }
    }

    private fun failed(code: VoiceErrorCode): VoiceReplyEvent = VoiceReplyEvent.Failed(VoiceError(code, VoicePort.RESPONDER))

    override suspend fun cancel(): VoiceCancelOutcome {
        val host = turn.value ?: return VoiceCancelOutcome.ALREADY_FINISHED
        if (finished.value) return VoiceCancelOutcome.ALREADY_FINISHED
        return turns.cancel(host)
    }
}

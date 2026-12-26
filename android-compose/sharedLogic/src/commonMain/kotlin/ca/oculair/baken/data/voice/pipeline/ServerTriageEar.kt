package ca.oculair.baken.data.voice.pipeline

import ca.oculair.baken.data.voice.CapturedAudioHandle
import ca.oculair.baken.data.voice.FollowUp
import ca.oculair.baken.data.voice.VoiceDecision
import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.VoiceTurnRef
import ca.oculair.baken.data.voice.VoiceUtterance
import ca.oculair.baken.data.voice.engine.VoiceEar
import ca.oculair.baken.data.voice.engine.VoiceEarEvent
import ca.oculair.baken.data.voice.host.client.turn.TriageRoute
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch

/**
 * The ear of the hands-free pipeline: it listens with [local] (the device's own recogniser, so it
 * emits exactly the events that ear does) and hands each finished turn's TEXT to the host, which
 * triages it ([HostTurns.open]): the host's decision becomes the turn's [VoiceUtterance]. Audio goes to
 * the host only where the context says it must ([TriageContext]); this ear never captures any.
 *
 * - **answer / lookup** (the agent answers): a plain [VoiceDecision.Respond] carrying the host turn;
 *   the responder streams the turn's reply, its acknowledgement first.
 * - **quick action**: [VoiceDecision.Act] with the typed action; the host's confirmation streams
 *   like a reply.
 * - **escalate**: [VoiceDecision.EscalateToCall]; the host's acknowledgement is the immediate reply and
 *   no responder runs. The loop hands the call out once it has been spoken.
 * - **ignore**: an empty utterance, so the loop listens on and nothing is said.
 * - A turn the host could not decide (unreachable, refused) goes on as a plain utterance with no host
 *   turn: the responder then starts the turn itself, so a failure is reported once, for that turn,
 *   with the loop's retry.
 *
 * Triage runs beside listening, not in front of it: events keep flowing while a turn waits on the
 * host, and triaged turns reach the loop in the order they ended. Offers made before a turn's end
 * ([VoiceEarEvent.TentativeEndOfTurn]) are not passed on: the host triages once, at the end. A
 * follow-up window ([openFollowUpWindow]) is the local ear's own outcome; the first turn heard in it
 * is marked as following the previous turn.
 *
 * Everything else ([commitTurn], [setOutputActive], [retry]) is the local ear's.
 */
internal class ServerTriageEar(
    private val local: VoiceEar,
    private val turns: HostTurns,
    private val context: TriageContext = TriageContext.Primary,
    private val ids: TurnIds = TurnIds.Random,
    /**
     * What the ear decides about listening once an answered turn has been spoken, read per turn: a
     * session the wake phrase started listens on for a bounded follow-up window, then goes back to
     * waiting for the phrase ([FollowUp.WINDOW]); a session a press started follows the loop's own
     * conversation mode.
     */
    private val afterAnswer: () -> FollowUp = { FollowUp.LOOP_MODE },
) : VoiceEar {
    private val last = atomic<VoiceTurnRef?>(null)
    private val windowOf = atomic<VoiceTurnRef?>(null)

    override fun listen(): Flow<VoiceEarEvent> = channelFlow {
        // A listen is a new opening of the microphone: a window left over from an earlier one is not this one's.
        windowOf.value = null
        // overflow: one entry per finished turn, consumed as soon as its triage settles; it ends with the listen.
        val settled = Channel<Deferred<VoiceEarEvent>>(Channel.UNLIMITED)
        launch { for (turn in settled) send(turn.await()) }
        try {
            local.listen().collect { event -> route(event, settled) }
        } finally {
            settled.close()
        }
    }

    /**
     * A turn's end is triaged beside listening and delivered in the order the turns ended; every
     * other event goes through at once (a barge-in is never held up by a turn waiting on the host).
     */
    private suspend fun ProducerScope<VoiceEarEvent>.route(event: VoiceEarEvent, settled: Channel<Deferred<VoiceEarEvent>>) {
        when (event) {
            is VoiceEarEvent.EndOfTurn -> settled.send(async { VoiceEarEvent.EndOfTurn(triaged(event.utterance)) })
            is VoiceEarEvent.TentativeEndOfTurn, VoiceEarEvent.TentativeWithdrawn -> Unit
            else -> send(event)
        }
    }

    private suspend fun triaged(heard: VoiceUtterance): VoiceUtterance {
        if (heard.isEmpty || heard.decision != VoiceDecision.Respond) return heard
        val turn = ids.next()
        val followUp = windowOf.getAndSet(null)
        val decided = turns.open(context.forTurn(turn, heard.text, followUp, null))
        last.value = turn
        val utterance = utteranceOf(heard, decided, turns, afterAnswer)
        if (utterance.turn == null) turns.forget(turn)
        return utterance
    }

    override fun commitTurn() = local.commitTurn()

    override fun setOutputActive(active: Boolean) = local.setOutputActive(active)

    override fun retry(handle: CapturedAudioHandle): Boolean = local.retry(handle)

    override fun openFollowUpWindow(): Boolean {
        val opened = local.openFollowUpWindow()
        if (opened) windowOf.value = last.value
        return opened
    }
}

internal fun utteranceOf(
    heard: VoiceUtterance,
    decided: TurnTriage,
    turns: HostTurns,
    afterAnswer: () -> FollowUp,
): VoiceUtterance = when (decided) {
    is TurnTriage.Failed -> if (decided.code == null) ignored(heard) else heard
    is TurnTriage.Decided -> routed(heard, decided, turns, afterAnswer)
}

/** The utterance the host's [decided] route makes of what was [heard]. */
private fun routed(
    heard: VoiceUtterance,
    decided: TurnTriage.Decided,
    turns: HostTurns,
    afterAnswer: () -> FollowUp,
): VoiceUtterance = when (decided.route) {
    TriageRoute.IGNORE -> ignored(heard).also { turns.forget(decided.turn) }
    TriageRoute.ESCALATE -> VoiceUtterance(
        text = heard.text,
        immediateReply = decided.ack,
        decision = VoiceDecision.EscalateToCall(decided.wantsSeedAudio),
        capture = heard.capture,
        turn = decided.turn,
        followUp = FollowUp.END,
    )
    TriageRoute.QUICK_ACTION -> responded(heard, decided, quickAction(decided), afterAnswer)
    TriageRoute.ANSWER, TriageRoute.LOOKUP -> responded(heard, decided, VoiceDecision.Respond, afterAnswer)
}

/** A quick action the host named is acted on; one it did not name is answered. */
private fun quickAction(decided: TurnTriage.Decided): VoiceDecision =
    decided.action?.let { VoiceDecision.Act(it) } ?: VoiceDecision.Respond

private fun responded(
    heard: VoiceUtterance,
    decided: TurnTriage.Decided,
    decision: VoiceDecision,
    afterAnswer: () -> FollowUp,
): VoiceUtterance = VoiceUtterance(
    heard.text, decision = decision, capture = heard.capture, turn = decided.turn, followUp = afterAnswer(),
)

/** Nothing was meant for the agent: an empty turn, so the loop listens on. */
private fun ignored(heard: VoiceUtterance): VoiceUtterance = VoiceUtterance(VoiceText.Empty, capture = heard.capture)

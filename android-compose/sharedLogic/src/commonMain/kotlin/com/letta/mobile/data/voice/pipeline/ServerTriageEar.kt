package com.letta.mobile.data.voice.pipeline

import com.letta.mobile.data.voice.CapturedAudioHandle
import com.letta.mobile.data.voice.VoiceDecision
import com.letta.mobile.data.voice.VoiceUtterance
import com.letta.mobile.data.voice.engine.EarSeed
import com.letta.mobile.data.voice.engine.VoiceEar
import com.letta.mobile.data.voice.engine.VoiceEarEvent
import com.letta.mobile.data.voice.host.HostVoiceException
import com.letta.mobile.data.voice.host.client.HostTriageLink
import com.letta.mobile.data.voice.host.client.TriageDecisions
import com.letta.mobile.data.voice.host.client.TriageReply
import com.letta.mobile.data.voice.host.client.TriageResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch

/**
 * The ear of the hands-free pipeline: it listens with [local] (the device's own recogniser, so it
 * emits exactly the events that ear does) and sends each finished turn's TEXT to the host for triage
 * ([HostTriageLink]); the host's typed answer becomes the turn's [VoiceUtterance]
 * (respond, answered by the ear with its immediate reply, act, escalate to a call, or an empty
 * utterance for a dismissed sound) and carries the host turn the responder then streams. Audio goes to
 * the host only when it asks ([TurnAudio]).
 *
 * Triage runs beside listening, not in front of it: events keep flowing while a turn is triaged, and
 * triaged turns reach the loop in the order they ended. A triage that fails (the host is
 * unreachable, a refusal) does not end the ear or the loop: the turn goes on as a plain utterance, so
 * the responder, which triages by itself when the ear did not, reports the failure for that turn with
 * its retry. Offers made before the end of a turn ([VoiceEarEvent.TentativeEndOfTurn]) are not passed
 * on: the host triages once, at the end, so an early offer's answer could never be matched to it.
 *
 * Everything else ([commitTurn], [setOutputActive], [retry], [seed], [openFollowUpWindow]) is the
 * local ear's.
 */
class ServerTriageEar(
    private val local: VoiceEar,
    private val link: HostTriageLink,
    private val context: TriageContext = TriageContext.Plain,
    private val audio: TurnAudio = TurnAudio.None,
) : VoiceEar {
    override fun listen(): Flow<VoiceEarEvent> = channelFlow {
        // overflow: one entry per finished turn, consumed as soon as its triage settles; it ends with the listen.
        val turns = Channel<Deferred<VoiceEarEvent>>(Channel.UNLIMITED)
        launch { for (turn in turns) send(turn.await()) }
        try {
            local.listen().collect { event -> route(event, turns) }
        } finally {
            turns.close()
        }
    }

    /**
     * A turn's end is triaged beside listening and delivered in the order the turns ended; every
     * other event goes through at once (a barge-in is never held up by a turn waiting on the host).
     * Offers before a turn's end are dropped: the host triages once, at the end.
     */
    private suspend fun ProducerScope<VoiceEarEvent>.route(event: VoiceEarEvent, turns: Channel<Deferred<VoiceEarEvent>>) {
        when (event) {
            is VoiceEarEvent.EndOfTurn -> turns.send(async { VoiceEarEvent.EndOfTurn(triaged(event.utterance)) })
            is VoiceEarEvent.TentativeEndOfTurn, VoiceEarEvent.TentativeWithdrawn -> Unit
            else -> send(event)
        }
    }

    private suspend fun triaged(utterance: VoiceUtterance): VoiceUtterance {
        if (utterance.isEmpty || utterance.decision != VoiceDecision.Respond) return utterance
        val outcome = runCatching { decide(utterance) }
        val error = outcome.exceptionOrNull()
        if (error is CancellationException) throw error
        if (error != null && error !is HostVoiceException) throw error
        return outcome.getOrNull()?.let { TriageDecisions.utterance(utterance.text, it).copy(capture = utterance.capture) } ?: utterance
    }

    private suspend fun decide(utterance: VoiceUtterance): TriageResult = when (val reply = link.triage(context.forTurn(utterance.text))) {
        is TriageReply.Triaged -> reply.result
        is TriageReply.AudioRequested -> link.supplyAudio(reply.turn, audio.clipOf(utterance))
    }

    override fun commitTurn() = local.commitTurn()

    override fun setOutputActive(active: Boolean) = local.setOutputActive(active)

    override fun retry(handle: CapturedAudioHandle): Boolean = local.retry(handle)

    override fun seed(preRoll: EarSeed): Boolean = local.seed(preRoll)

    override fun openFollowUpWindow(): Boolean = local.openFollowUpWindow()
}

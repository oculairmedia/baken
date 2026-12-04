package com.letta.mobile.data.voice.pipeline

import com.letta.mobile.data.voice.CallEscalation
import com.letta.mobile.data.voice.VoiceError
import com.letta.mobile.data.voice.VoiceErrorCode
import com.letta.mobile.data.voice.VoicePort
import com.letta.mobile.data.voice.VoiceTurnId
import com.letta.mobile.data.voice.VoiceUtterance
import com.letta.mobile.data.voice.engine.VoiceCancelOutcome
import com.letta.mobile.data.voice.engine.VoiceReply
import com.letta.mobile.data.voice.engine.VoiceReplyEvent
import com.letta.mobile.data.voice.engine.VoiceResponder
import com.letta.mobile.data.voice.host.HostVoiceException
import com.letta.mobile.data.voice.host.client.HostReplyEvent
import com.letta.mobile.data.voice.host.client.TriageDecisions
import com.letta.mobile.data.voice.host.client.TriageReply
import com.letta.mobile.data.voice.host.client.TriageResult
import com.letta.mobile.data.voice.host.client.VoiceTurnLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow

/**
 * The responder of the hands-free pipeline: it maps the host's typed triage result to the loop's
 * decisions and streams the reply.
 *
 * - An utterance the ear already triaged ([VoiceUtterance.turn] set) carries its decision: Respond
 *   and Act stream the host turn's reply ([VoiceTurnLink.reply]); the ear's immediate reply (the
 *   host's acknowledgement) was already spoken by the loop, so the stream is only what follows. An
 *   answered-by-the-ear or escalating utterance never reaches a responder (the loop does not call it
 *   for those).
 * - An utterance with no host turn (the ear had none, or its triage failed) is triaged here, with the
 *   same link, so the person never loses a turn to an ear that could not reach the host; a failure
 *   here is the turn's failure, reported with its code, and the loop offers the retry.
 *
 * The reply is the host's stream: text, parts, a late reply, a request to escalate to a call, and its
 * end or failure (a host failure carries its [com.letta.mobile.data.voice.host.HostVoiceErrorCode]'s
 * voice code). Cancelling asks the host to stop the turn and reports how it ended.
 *
 * [respond] is called from one coroutine at a time (the loop's).
 */
class TriageResponder(
    private val link: VoiceTurnLink,
    private val context: TriageContext = TriageContext.Plain,
) : VoiceResponder {
    override fun respond(utterance: VoiceUtterance): VoiceReply = HostTurnReply(link, context, utterance)
}

/** One reply: triage when it is still to be done, then the host turn's stream. */
private class HostTurnReply(
    private val link: VoiceTurnLink,
    private val context: TriageContext,
    private val utterance: VoiceUtterance,
) : VoiceReply {
    /** The host turn, once it is known; null before triage answered. */
    private val turn = MutableStateFlow<VoiceTurnId?>(utterance.turn)
    private val finished = MutableStateFlow(false)

    override val events: Flow<VoiceReplyEvent> = flow {
        try {
            val outcome = runCatching { run() }
            val error = outcome.exceptionOrNull()
            if (error is CancellationException) throw error
            if (error != null) emit(VoiceReplyEvent.Failed(failureOf(error)))
        } finally {
            finished.value = true
        }
    }

    private suspend fun FlowCollector<VoiceReplyEvent>.run() {
        val known = utterance.turn
        if (known != null) return stream(known)
        val result = triage()
        turn.value = result.turn
        TriageDecisions.opening(result).forEach { emit(it) }
        if (TriageDecisions.streams(result)) stream(result.turn)
    }

    private suspend fun triage(): TriageResult {
        val request = context.forTurn(utterance.text)
        return when (val reply = link.triage(request)) {
            is TriageReply.Triaged -> reply.result
            // Audio was never kept for this utterance: the host decides from the words alone.
            is TriageReply.AudioRequested -> link.supplyAudio(reply.turn, null)
        }
    }

    private suspend fun FlowCollector<VoiceReplyEvent>.stream(host: VoiceTurnId) {
        var ended = false
        link.reply(host).collect { event ->
            if (ended) return@collect
            ended = event is HostReplyEvent.Completed || event is HostReplyEvent.Failed
            emit(replyEventOf(event))
        }
        // A stream that ends without its own end is a complete reply: the host had nothing more to say.
        if (!ended) emit(VoiceReplyEvent.Completed)
    }

    private fun replyEventOf(event: HostReplyEvent): VoiceReplyEvent = when (event) {
        is HostReplyEvent.Text -> VoiceReplyEvent.Text(event.delta)
        HostReplyEvent.PartEnded -> VoiceReplyEvent.PartEnded
        HostReplyEvent.AwaitingLateReply -> VoiceReplyEvent.AwaitingLateReply
        is HostReplyEvent.Escalate -> VoiceReplyEvent.EscalateToCall(CallEscalation(event.reason, turn.value))
        HostReplyEvent.Completed -> VoiceReplyEvent.Completed
        is HostReplyEvent.Failed -> VoiceReplyEvent.Failed(VoiceError(event.code.voiceCode, VoicePort.RESPONDER))
    }

    private fun failureOf(error: Throwable): VoiceError {
        val code = (error as? HostVoiceException)?.code?.voiceCode ?: VoiceErrorCode.ENGINE_FAILED
        return VoiceError(code, VoicePort.RESPONDER)
    }

    override suspend fun cancel(): VoiceCancelOutcome {
        val host = turn.value ?: return VoiceCancelOutcome.ALREADY_FINISHED
        if (finished.value) return VoiceCancelOutcome.ALREADY_FINISHED
        val outcome = runCatching { link.cancel(host) }
        val error = outcome.exceptionOrNull()
        if (error is CancellationException) throw error
        return outcome.getOrDefault(VoiceCancelOutcome.UNRESPONSIVE)
    }
}

package com.letta.mobile.data.voice.pipeline

import com.letta.mobile.data.voice.AudioLevel
import com.letta.mobile.data.voice.VoiceActionDecision
import com.letta.mobile.data.voice.VoiceActionKind
import com.letta.mobile.data.voice.VoiceErrorCode
import com.letta.mobile.data.voice.VoiceText
import com.letta.mobile.data.voice.VoiceTurnRef
import com.letta.mobile.data.voice.audio.AudioPlayer
import com.letta.mobile.data.voice.audio.PcmChunk
import com.letta.mobile.data.voice.audio.PcmFormat
import com.letta.mobile.data.voice.engine.VoiceCancelOutcome
import com.letta.mobile.data.voice.host.client.turn.HostAgentRef
import com.letta.mobile.data.voice.host.client.turn.HostConversationRef
import com.letta.mobile.data.voice.host.client.turn.HostTurnException
import com.letta.mobile.data.voice.host.client.turn.HostTurnItem
import com.letta.mobile.data.voice.host.client.turn.HostTurnLink
import com.letta.mobile.data.voice.host.client.turn.HostTurnRequest
import com.letta.mobile.data.voice.host.client.turn.ReplyKind
import com.letta.mobile.data.voice.host.client.turn.TriageRoute
import com.letta.mobile.data.voice.host.client.turn.TurnEnd
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow

/** The words and audio of one sentence a fake host says. */
internal class SaidSentence(val text: String, val samples: Int = 480)

/** How a fake host decides a turn. */
internal sealed interface HostScript {
    /** The agent answers: an optional acknowledgement, then [sentences]. */
    data class Answer(val ack: String? = null, val sentences: List<SaidSentence>, val route: TriageRoute = TriageRoute.ANSWER) : HostScript

    /** A quick action: its typed result and the spoken confirmation. */
    data class Quick(val action: VoiceActionDecision, val confirmation: String) : HostScript

    /** The conversation needs a call; [ack] is said before it opens. */
    data class Escalate(val ack: String? = null, val seedAudio: Boolean = false) : HostScript

    /** Not addressed to the agent. */
    data object Ignore : HostScript

    /** The host fails the turn with [code]. */
    data class Fail(val code: VoiceErrorCode) : HostScript

    /** The answer, with the stream held open after the decision until [HostSimulator.release] (to test cancelling a turn mid-reply). */
    data class Slow(val sentences: List<SaidSentence>) : HostScript
}

/** A host that answers each turn the way its [script] says and records what the client sent. */
internal class HostSimulator(
    var script: (HostTurnRequest) -> HostScript = { HostScript.Answer(sentences = listOf(SaidSentence("Sure."))) },
) :
    HostTurnLink {
    /** Every request, in order. */
    val requests = mutableListOf<HostTurnRequest>()

    /** The turns the client asked to cancel. */
    val cancelled = mutableListOf<VoiceTurnRef>()

    /** How the host answers a cancel. */
    var cancelOutcome: VoiceCancelOutcome = VoiceCancelOutcome.STOPPED

    /** Turns whose stream is currently collected. */
    var open = 0
        private set

    // overflow: test-only; released by the test.
    private val gate = Channel<Unit>(Channel.UNLIMITED)

    fun release() {
        gate.trySend(Unit)
    }

    override fun startTurn(request: HostTurnRequest): Flow<HostTurnItem> = flow {
        requests += request
        open++
        try {
            emit(HostTurnItem.Accepted(HostAgentRef("agent-a"), HostConversationRef("conv-1")))
            when (val plan = script(request)) {
                is HostScript.Answer -> answer(plan)
                is HostScript.Quick -> {
                    emit(HostTurnItem.Decision(TriageRoute.QUICK_ACTION))
                    emit(HostTurnItem.QuickAction(plan.action))
                    speak(0, ReplyKind.CONFIRMATION, SaidSentence(plan.confirmation))
                    emit(HostTurnItem.Done(TurnEnd.QUICK_ACTION))
                }
                is HostScript.Escalate -> {
                    emit(HostTurnItem.Decision(TriageRoute.ESCALATE, plan.seedAudio))
                    plan.ack?.let { speak(0, ReplyKind.ACK, SaidSentence(it)) }
                    emit(HostTurnItem.Done(TurnEnd.ESCALATED))
                }
                HostScript.Ignore -> {
                    emit(HostTurnItem.Decision(TriageRoute.IGNORE))
                    emit(HostTurnItem.Done(TurnEnd.IGNORED))
                }
                is HostScript.Fail -> throw HostTurnException(plan.code)
                is HostScript.Slow -> {
                    emit(HostTurnItem.Decision(TriageRoute.ANSWER))
                    gate.receive()
                    plan.sentences.forEachIndexed { index, sentence -> speak(index, ReplyKind.ANSWER, sentence) }
                    emit(HostTurnItem.Done(TurnEnd.ANSWERED))
                }
            }
        } finally {
            open--
        }
    }

    private suspend fun FlowCollector<HostTurnItem>.answer(plan: HostScript.Answer) {
        emit(HostTurnItem.Decision(plan.route))
        var ordinal = 0
        plan.ack?.let { speak(ordinal++, ReplyKind.ACK, SaidSentence(it)) }
        plan.sentences.forEach { speak(ordinal++, ReplyKind.ANSWER, it) }
        emit(HostTurnItem.Done(TurnEnd.ANSWERED))
    }

    private suspend fun FlowCollector<HostTurnItem>.speak(ordinal: Int, kind: ReplyKind, sentence: SaidSentence) {
        emit(HostTurnItem.ReplyText(kind, ordinal, VoiceText(sentence.text)))
        emit(HostTurnItem.Speech(ordinal, PcmChunk(ShortArray(sentence.samples) { 1 }, PcmFormat(SAMPLE_RATE, 1))))
    }

    override suspend fun cancelTurn(turn: VoiceTurnRef): VoiceCancelOutcome {
        cancelled += turn
        return cancelOutcome
    }

    companion object {
        const val SAMPLE_RATE = 24_000
    }
}

/** A speaker that records what it was asked to play, in order, and how many samples each stream held. */
internal class RecordingSpeaker : AudioPlayer {
    val streams = mutableListOf<Int>()

    override suspend fun play(chunks: Flow<PcmChunk>, onLevel: (AudioLevel) -> Unit) {
        var samples = 0
        chunks.collect { samples += it.samples.size }
        streams += samples
    }
}

internal val quickTimer = VoiceActionDecision(VoiceActionKind("timer_set"), mapOf("seconds" to "300"))

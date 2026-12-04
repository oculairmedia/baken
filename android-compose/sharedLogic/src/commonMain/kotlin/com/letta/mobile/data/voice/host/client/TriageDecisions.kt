package com.letta.mobile.data.voice.host.client

import com.letta.mobile.data.voice.CallEscalation
import com.letta.mobile.data.voice.VoiceDecision
import com.letta.mobile.data.voice.VoiceText
import com.letta.mobile.data.voice.VoiceUtterance
import com.letta.mobile.data.voice.engine.VoiceReplyEvent

/** Maps the host's typed triage onto the loop's own vocabulary. */
internal object TriageDecisions {
    /**
     * The utterance the loop sees for [text] once the host decided [result]: respond (the agent
     * answers, with the acknowledgement as the immediate reply), answered by the ear (the host's own
     * answer is the immediate reply), act, escalate to a call, or an empty one for a dismissed turn.
     * The host turn travels with it so the responder can stream that turn's reply.
     */
    fun utterance(text: VoiceText, result: TriageResult): VoiceUtterance = when (result) {
        is TriageResult.Respond -> VoiceUtterance(text, result.ack, VoiceDecision.Respond, turn = result.turn, followUp = result.followUp)
        is TriageResult.Answered ->
            VoiceUtterance(text, result.reply, VoiceDecision.AnsweredByEar, turn = result.turn, followUp = result.followUp)
        is TriageResult.Act ->
            VoiceUtterance(text, result.ack, VoiceDecision.Act(result.action), turn = result.turn, followUp = result.followUp)
        is TriageResult.Escalate ->
            VoiceUtterance(text, result.ack, VoiceDecision.EscalateToCall(result.reason), turn = result.turn, followUp = result.followUp)
        is TriageResult.Dismissed -> VoiceUtterance(VoiceText.Empty, turn = result.turn)
    }

    /** The reply events a responder that triaged by itself emits first: what it speaks at once, then what follows. */
    fun opening(result: TriageResult): List<VoiceReplyEvent> = when (result) {
        is TriageResult.Respond -> speak(result.ack)
        is TriageResult.Answered -> speak(result.reply) + VoiceReplyEvent.Completed
        is TriageResult.Act -> speak(result.ack)
        is TriageResult.Escalate -> speak(result.ack) + VoiceReplyEvent.EscalateToCall(CallEscalation(result.reason, result.turn)) +
            VoiceReplyEvent.Completed
        is TriageResult.Dismissed -> listOf(VoiceReplyEvent.Completed)
    }

    /** Whether the host streams more for this result after [opening]. */
    fun streams(result: TriageResult): Boolean = result is TriageResult.Respond || result is TriageResult.Act

    private fun speak(text: VoiceText?): List<VoiceReplyEvent> =
        if (text == null || text.isBlank) emptyList() else listOf(VoiceReplyEvent.Text(text), VoiceReplyEvent.PartEnded)
}

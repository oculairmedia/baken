package com.letta.mobile.data.notify.heartbeat

import com.letta.mobile.data.chat.voicecall.VoiceCallFixtures
import com.letta.mobile.data.notify.AttentionDecision
import com.letta.mobile.data.notify.AttentionEvent
import com.letta.mobile.data.notify.AttentionGate
import com.letta.mobile.data.notify.AttentionPrefs
import com.letta.mobile.data.notify.AttentionSuppression
import com.letta.mobile.data.repository.ConversationInspectorMessage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** Filing a live voice call is not the agent answering the person: neither the entry nor its acknowledgement notifies. */
class VoiceCallNotificationTest {
    private fun message(id: String, type: String, summary: String) =
        ConversationInspectorMessage(id = id, messageType = type, date = null, runId = null, stepId = null, otid = null, summary = summary)

    @Test
    fun theHeartbeatSkipsTheBareAcknowledgementOfAFiledCall() {
        val newestFirst = listOf(
            message("stop", "stop_reason", "Stop: end_turn"),
            message("ack", "assistant_message", "Noted."),
            message("think", "reasoning_message", "File it."),
            message("entry", "user_message", VoiceCallFixtures.entry()),
            message("reply", "assistant_message", "Hello!"),
            message("prompt", "user_message", "Hi"),
        )
        assertEquals(HeartbeatNotifiable.VoiceCallFiled, HeartbeatNotifiables.pick(newestFirst))
    }

    @Test
    fun aRealReplyAfterACallStillNotifies() {
        val real = message("real", "assistant_message", "Noted, and I booked the dentist for noon tomorrow like you asked.")
        val afterCall = listOf(real, message("entry", "user_message", VoiceCallFixtures.entry()))
        assertEquals(HeartbeatNotifiable.Found(real), HeartbeatNotifiables.pick(afterCall))

        val laterTurn = message("later", "assistant_message", "Noted.")
        val newestFirst = listOf(
            laterTurn,
            message("prompt", "user_message", "Just say noted"),
            message("ack", "assistant_message", "Noted."),
            message("entry", "user_message", VoiceCallFixtures.entry()),
        )
        assertEquals(HeartbeatNotifiable.Found(laterTurn), HeartbeatNotifiables.pick(newestFirst), "a person's own turn is linked to them")
    }

    @Test
    fun theFinishedTurnToastIsSuppressedForAFiledCall() {
        val gate = AttentionGate(prefs = { AttentionPrefs() }, focus = { false })
        val filed = AttentionEvent.TurnDone("agent", "conv", "1", filesVoiceCall = true)
        assertEquals(AttentionDecision.Suppress(AttentionSuppression.VoiceCallFiled), gate.decide(filed))
        assertIs<AttentionDecision.Post>(gate.decide(AttentionEvent.TurnDone("agent", "conv", "2")))
    }
}

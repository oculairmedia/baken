package com.letta.mobile.data.controller.node.iroh.voice.v2.routes

import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.VoiceCallLine
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.VoiceCallRecord
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.VoiceSpeaker
import com.letta.mobile.data.voice.host.v2.base.VoiceCallId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * A journaled call comes back into the next call's context as what the person said on it, never as what the voice said: the
 * small voice model copies its own recent lines, so feeding them back would make a bad habit reinforce itself call after call.
 */
class LiveTranscriptJournalTest {
    /** Rows newest first, as the App Server returns them. */
    private fun rows(vararg rows: Pair<String, Pair<String, String>>) = JsonArray(
        rows.map { (id, body) ->
            buildJsonObject {
                put("id", id); put("role", body.first)
                put("content", JsonArray(listOf(buildJsonObject { put("type", "text"); put("text", body.second) })))
            }
        },
    )

    private fun call(vararg lines: Pair<VoiceSpeaker, String>) = VoiceCallRecord(
        VoiceCallId("call-1"), 0, 60_000,
        lines.mapIndexed { index, (speaker, text) -> VoiceCallLine(speaker, index * 1_000L, text) },
    ).render()

    @Test
    fun aJournaledCallKeepsTheUsersLinesAndLeavesOutTheVoicesOwn() {
        val entry = call(
            VoiceSpeaker.USER to "What's your name?",
            VoiceSpeaker.VOICE to "I don't have a name, I'm just the agent here.",
            VoiceSpeaker.USER to "Remind me about the dentist on Friday.",
        )
        val transcript = assertNotNull(parseTranscript(rows("u1" to ("user" to entry))))
        assertEquals(
            listOf(TranscriptRole.User to "What's your name?", TranscriptRole.User to "Remind me about the dentist on Friday."),
            transcript.spans.map { it.role to it.text },
        )
        val evidence = composeHandoff(transcript, null).evidence.orEmpty()
        assertFalse("I don't have a name" in evidence, evidence)
        assertTrue("User: Remind me about the dentist on Friday." in evidence, evidence)
    }

    @Test
    fun theChatAgentsOrdinaryRepliesStayInTheContext() {
        val entry = call(VoiceSpeaker.USER to "Hi.", VoiceSpeaker.VOICE to "Hello from the voice.")
        val transcript = assertNotNull(
            parseTranscript(
                rows(
                    "a2" to ("assistant" to "Your dentist is at 3pm."),
                    "u2" to ("user" to "When is my dentist?"),
                    "a1" to ("assistant" to "Noted."),
                    "u1" to ("user" to entry),
                    "a0" to ("assistant" to "Earlier answer."),
                ),
            ),
        )
        assertEquals(
            listOf(
                TranscriptRole.Assistant to "Earlier answer.",
                TranscriptRole.User to "Hi.",
                TranscriptRole.User to "When is my dentist?",
                TranscriptRole.Assistant to "Your dentist is at 3pm.",
            ),
            transcript.spans.map { it.role to it.text },
        )
    }

    @Test
    fun aJournaledCallWithOnlyTheVoicesLinesContributesNothing() {
        val entry = call(VoiceSpeaker.VOICE to "I'm just the agent here.", VoiceSpeaker.VOICE to "Anything else?")
        val transcript = assertNotNull(parseTranscript(rows("a1" to ("assistant" to "Noted."), "u1" to ("user" to entry))))
        assertEquals(emptyList(), transcript.spans, "${transcript.spans}")
        val handoff = composeHandoff(transcript, null)
        assertTrue(handoff.isEmpty, "no empty block is left behind: $handoff")
    }
}

package ca.oculair.baken.data.controller.node.iroh.voice.v2.routes

import ca.oculair.baken.data.controller.node.iroh.voice.v2.turn.VoiceCallLine
import ca.oculair.baken.data.controller.node.iroh.voice.v2.turn.VoiceCallRecord
import ca.oculair.baken.data.controller.node.iroh.voice.v2.turn.VoiceSpeaker
import ca.oculair.baken.data.voice.host.v2.base.VoiceCallId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * A journaled call comes back into the next call's context as one historical line in the summary, never as turns: not, for the
 * legacy adapter, what the voice said (the small voice model copies its own recent lines, so feeding them back would make a bad
 * habit reinforce itself call after call), and not the person's own questions on it (quoted as turns,
 * the newest read as a live, unanswered request:
 * letta-mobile-sxhpv, call-35549814).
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
    fun aJournaledCallIsOneHistoricalSummaryLineAndNeverATurn() {
        val entry = call(
            VoiceSpeaker.USER to "What's your name?",
            VoiceSpeaker.VOICE to "I don't have a name, I'm just the agent here.",
            VoiceSpeaker.USER to "Remind me about the dentist on Friday.",
        )
        val transcript = assertNotNull(parseTranscript(rows("u1" to ("user" to entry))))
        assertEquals(emptyList(), transcript.spans, "no turn from the call: ${transcript.spans}")
        val handoff = composeHandoff(transcript, null)
        val said = listOfNotNull(handoff.summary, handoff.evidence).joinToString("\n")
        assertFalse("I don't have a name" in said, said)
        assertFalse("User: " in said, "no line of the call reads as the person's turn: $said")
        assertTrue(handoff.summary.orEmpty().startsWith("Earlier voice call"), "${handoff.summary}")
        assertTrue("dentist" in handoff.summary.orEmpty(), "what it was about survives: ${handoff.summary}")
        assertNull(handoff.evidence, "nothing is quoted: $handoff")
    }

    /** A voice backend that does not copy its own lines is told what it said, as history and never as a turn. */
    @Test
    fun aBackendThatMayHearItsOwnWordsIsToldWhatItSaidOnTheLastCall() {
        val entry = call(
            VoiceSpeaker.USER to "Book the dentist for me.",
            VoiceSpeaker.VOICE to "I will book the dentist for Friday at three.",
            VoiceSpeaker.USER to "Thanks, bye.",
            VoiceSpeaker.VOICE to "Bye!",
        )
        val rows = rows("a1" to ("assistant" to "Noted."), "u1" to ("user" to entry))
        val told = composeHandoff(assertNotNull(parseTranscript(rows, voiceWords = true)), null, HandoffBudget(Tokens(2_000)))
        val summary = told.summary.orEmpty()
        assertTrue("You told them on that call" in summary && "Friday" in summary, summary)
        assertFalse("Bye!" in summary, "a goodbye is not worth telling: $summary")
        assertNull(told.evidence, "still not a turn: $told")
        val untold = composeHandoff(assertNotNull(parseTranscript(rows)), null, HandoffBudget(Tokens(2_000)))
        assertFalse("Friday" in untold.summary.orEmpty(), "the legacy adapter is not: ${untold.summary}")
    }

    /** A call that was seeded can end after the voice's first answer: that answer is all there is to remember. */
    @Test
    fun aCallThatEndedAfterTheVoicesFirstAnswerIsStillTold() {
        val entry = call(VoiceSpeaker.VOICE to "Your dentist appointment is on Friday at three.")
        val rows = rows("a1" to ("assistant" to "Noted."), "u1" to ("user" to entry))
        val told = composeHandoff(assertNotNull(parseTranscript(rows, voiceWords = true)), null, HandoffBudget(Tokens(2_000)))
        val summary = told.summary.orEmpty()
        assertTrue("over and nothing pending" in summary && "Friday" in summary, summary)
        assertNull(told.evidence, "still not a turn: $told")
        val legacy = composeHandoff(assertNotNull(parseTranscript(rows)), null, HandoffBudget(Tokens(2_000)))
        assertFalse("Friday" in legacy.summary.orEmpty(), "the legacy adapter is not told: ${legacy.summary}")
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

    /**
     * The incident's shape: a typed question and its answer, a call and its "Noted.", then a second call not yet acknowledged.
     * The turns are the typed exchange as it was, ending on the answer; the calls are history; a typed follow-up after them
     * ("same with Vancouver") still has the exchange it refers to right before it.
     */
    @Test
    fun theIncidentsShapeKeepsTheTypedExchangeAndEndsOnItsAnswer() {
        val toronto = "Can you tell me what's happening in Toronto this weekend?"
        val answer = "There is a jazz festival downtown and a night market on Saturday."
        val first = call(VoiceSpeaker.USER to "What about Lisbon?", VoiceSpeaker.VOICE to "Alfama, for the viewpoints.")
        val second = call(VoiceSpeaker.USER to "And Georgetown?", VoiceSpeaker.VOICE to "Georgetown has a jazz night.")
        val history = arrayOf(
            "u2" to ("user" to second), "a1" to ("assistant" to "Noted."), "u1" to ("user" to first),
            "a0" to ("assistant" to answer), "u0" to ("user" to toronto),
        )
        val handoff = composeHandoff(assertNotNull(parseTranscript(rows(*history))), null)
        assertEquals("User: $toronto\nAssistant: $answer", handoff.evidence, "the typed exchange, ending on its answer")
        val summary = handoff.summary.orEmpty()
        assertTrue(listOf("Alfama", "jazz night").none { it in summary }, "nothing the voice said: $summary")
        assertTrue("Earlier voice call" in summary, summary)
        val followUp = composeHandoff(assertNotNull(parseTranscript(rows("u3" to ("user" to "same with Vancouver"), *history))), null)
        assertEquals(
            listOf("User: $toronto", "Assistant: $answer", "User: same with Vancouver"),
            followUp.evidence.orEmpty().lines(),
            "the follow-up resolves against the exchange right before it",
        )
    }
}

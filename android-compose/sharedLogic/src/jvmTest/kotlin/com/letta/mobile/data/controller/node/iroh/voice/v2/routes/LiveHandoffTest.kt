package com.letta.mobile.data.controller.node.iroh.voice.v2.routes

import com.letta.mobile.data.model.MessageId
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LiveHandoffTest {
    private fun span(role: TranscriptRole, text: String, id: String = "m") = TranscriptSpan(role, MessageId(id), text)
    private fun user(text: String) = span(TranscriptRole.User, text)
    private fun assistant(text: String) = span(TranscriptRole.Assistant, text)

    @Test fun tokenEstimateReproducesTheSharedVectors() {
        val root = generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }
            .first { File(it, "docs/reference/contracts/voice-live-context").isDirectory }
        val vectors = Json.parseToJsonElement(
            File(root, "docs/reference/contracts/voice-live-context/fixtures/token-estimates.json").readText(),
        ).jsonObject.getValue("vectors").jsonArray
        assertTrue(vectors.size >= 25)
        for (vector in vectors.map { it.jsonObject }) {
            val text = vector.getValue("text").jsonPrimitive.content
            assertEquals(vector.getValue("tokens").jsonPrimitive.content.toInt(), estimateTokens(text), text)
        }
    }

    @Test fun tokenEstimateCountsBytesForScriptsThatCostOneTokenPerByte() {
        assertTrue(estimateTokens("移行は来週に延期することにしました。") > 20)
        assertTrue(estimateTokens("hello world") <= 4)
        assertEquals(0, estimateTokens(""))
    }

    @Test fun everythingThatFitsIsKeptWordForWord() {
        val transcript = LiveTranscript(listOf(user("hi"), assistant("Hello! What can I do for you?")))
        val handoff = composeHandoff(transcript, null)
        assertEquals("User: hi\nAssistant: Hello! What can I do for you?", handoff.evidence)
        assertNull(handoff.summary)
    }

    @Test fun olderUserAsksSurviveAsASummaryWhenSmallTalkFillsTheWindow() {
        val ask = "We need to move billing to Postgres 16 and keep the migration reversible, can you check staging disk?"
        val chatter = (0 until 12).map {
            if (it % 2 == 0) user("Nice weather today number $it.") else assistant("Yes it is lovely out $it.")
        }
        val handoff = composeHandoff(LiveTranscript(listOf(user(ask)) + chatter), null)
        assertTrue(handoff.summary.orEmpty().contains("Postgres 16"), handoff.summary)
        assertTrue(handoff.evidence.orEmpty().contains("number 10"))
    }

    @Test fun titleAndCompactionLeadTheSummary() {
        val transcript = LiveTranscript(
            (0 until 10).map { user("Message number $it with enough words to count as real speech.") },
            compaction = "The user is migrating the billing service. Everything else is detail.",
        )
        val summary = composeHandoff(transcript, "Billing migration").summary.orEmpty()
        assertTrue(summary.startsWith("Topic: Billing migration."), summary)
        assertTrue(summary.contains("Earlier summary: The user is migrating the billing service."), summary)
    }

    @Test fun budgetsHoldForHostileInput() {
        val huge = "supercalifragilistic ".repeat(4000)
        val jp = "移行は来週に延期することにしました。".repeat(300)
        val spans = listOf(user(huge), assistant(jp), user(huge), assistant(jp), user("last one: do the thing?"))
        val handoff = composeHandoff(LiveTranscript(spans, compaction = huge), "T".repeat(80))
        assertTrue(estimateTokens(handoff.evidence.orEmpty()) <= EVIDENCE_TOKENS)
        assertTrue(estimateTokens(handoff.summary.orEmpty()) <= SUMMARY_TOKENS)
        assertTrue(handoff.tokens <= HANDOFF_TOKENS, "${handoff.tokens}")
        assertTrue(handoff.evidence.orEmpty().endsWith("User: last one: do the thing?"))
    }

    @Test fun theNewestTurnIsAlwaysPresentEvenWhenHuge() {
        val handoff = composeHandoff(LiveTranscript(listOf(user("early question about Tuesday?"), user("y ".repeat(5000)))), null)
        assertTrue(handoff.evidence.orEmpty().lines().last().startsWith("User: y y"))
        assertTrue(estimateTokens(handoff.evidence.orEmpty()) <= EVIDENCE_TOKENS)
    }

    @Test fun modelPinnedOldTurnStaysVerbatimButCannotCrowdOutTheNewest() {
        val spans = (0 until 12).map { user("Filler turn $it that says nothing in particular at all.") }.toMutableList()
        spans[0] = user("Defer Copper; keep Indigo first.")
        val handoff = composeHandoff(LiveTranscript(spans), null, pinned = setOf(0))
        val lines = handoff.evidence.orEmpty().lines()
        assertEquals("User: Defer Copper; keep Indigo first.", lines.first())
        assertTrue(lines.last().contains("Filler turn 11"))
        assertTrue(estimateTokens(handoff.evidence.orEmpty()) <= EVIDENCE_TOKENS)
    }

    @Test fun lineNeverCarriesLineBreaksOrMessageIds() {
        val line = assertNotNull(composeHandoff(LiveTranscript(listOf(user("a\n\nb\n  c"))), null).evidence)
        assertEquals("User: a b c", line)
        assertFalse(line.contains("ui-msg"))
    }

    @Test fun clipKeepsBothEndsAndFits() {
        val text = "START " + "middle ".repeat(500) + "FINISH"
        val clipped = clipTokens(text, 20)
        assertTrue(clipped.startsWith("START") && clipped.endsWith("FINISH") && clipped.contains("..."))
        assertTrue(estimateTokens(clipped) <= 20)
        assertEquals("short", clipTokens("short", 20))
    }
}

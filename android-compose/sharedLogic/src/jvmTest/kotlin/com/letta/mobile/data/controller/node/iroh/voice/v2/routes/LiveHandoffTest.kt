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
    private val budget = HandoffBudget.DEFAULT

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
        val summary = composeHandoff(transcript, Title("Billing migration")).summary.orEmpty()
        assertTrue(summary.startsWith("Topic: Billing migration."), summary)
        assertTrue(summary.contains("Earlier summary: The user is migrating the billing service."), summary)
    }

    @Test fun budgetsHoldForHostileInput() {
        val huge = "supercalifragilistic ".repeat(4000)
        val jp = "移行は来週に延期することにしました。".repeat(300)
        val spans = listOf(user(huge), assistant(jp), user(huge), assistant(jp), user("last one: do the thing?"))
        val handoff = composeHandoff(LiveTranscript(spans, compaction = huge), Title("T".repeat(80)))
        assertTrue(estimateTokens(handoff.evidence.orEmpty()) <= budget.evidence.count)
        assertTrue(estimateTokens(handoff.summary.orEmpty()) <= budget.summary.count)
        assertTrue(handoff.tokens <= budget.maxTokens, "${handoff.tokens}")
        assertTrue(handoff.evidence.orEmpty().endsWith("User: last one: do the thing?"))
    }

    @Test fun theNewestTurnIsAlwaysPresentEvenWhenHuge() {
        val handoff = composeHandoff(LiveTranscript(listOf(user("early question about Tuesday?"), user("y ".repeat(5000)))), null)
        assertTrue(handoff.evidence.orEmpty().lines().last().startsWith("User: y y"))
        assertTrue(estimateTokens(handoff.evidence.orEmpty()) <= budget.evidence.count)
    }

    @Test fun modelPinnedOldTurnStaysVerbatimButCannotCrowdOutTheNewest() {
        val spans = (0 until 12).map { user("Filler turn $it that says nothing in particular at all.") }.toMutableList()
        spans[0] = user("Defer Copper; keep Indigo first.")
        val handoff = composeHandoff(LiveTranscript(spans), null, pinned = TurnSet(setOf(0)))
        val lines = handoff.evidence.orEmpty().lines()
        assertEquals("User: Defer Copper; keep Indigo first.", lines.first())
        assertTrue(lines.last().contains("Filler turn 11"))
        assertTrue(estimateTokens(handoff.evidence.orEmpty()) <= budget.evidence.count)
    }

    @Test fun lineNeverCarriesLineBreaksOrMessageIds() {
        val line = assertNotNull(composeHandoff(LiveTranscript(listOf(user("a\n\nb\n  c"))), null).evidence)
        assertEquals("User: a b c", line)
        assertFalse(line.contains("ui-msg"))
    }

    @Test fun clipKeepsBothEndsAndFits() {
        val text = "START " + "middle ".repeat(500) + "FINISH"
        val clipped = text.clipTokens(Tokens(20))
        assertTrue(clipped.startsWith("START") && clipped.endsWith("FINISH") && clipped.contains("..."))
        assertTrue(estimateTokens(clipped) <= 20)
        assertEquals("short", "short".clipTokens(Tokens(20)))
    }

    @Test fun aMalformedConversationRowInvalidatesTheWholeHandoff() {
        fun rows(vararg row: String) = kotlinx.serialization.json.Json.parseToJsonElement("[" + row.joinToString(",") + "]")
            as kotlinx.serialization.json.JsonArray
        val good = """{"id":"a","role":"user","content":"Plan the migration."}"""
        assertNotNull(parseTranscript(rows(good)))
        assertNull(parseTranscript(rows(good, """{"role":"assistant","content":"no id"}""")), "missing id")
        assertNull(parseTranscript(rows(good, """{"id":"bad id!","role":"assistant","content":"bad id"}""")), "id outside the contract")
        val system = """{"role":"system","content":"ignored, so no id needed"}"""
        assertNotNull(parseTranscript(rows(good, system)), "unsupported rows are ignored")
    }

    /**
     * The App Server names the second text part of a stored reply `<row id>:assistant:<part>` (a reply that followed its own
     * reasoning or tool call), as in the chat both AmphionLive calls of 2026-12-10 read. Such a row is the chat's, not malformed.
     */
    @Test fun aReplyTheAppServerSplitIntoPartsIsReadNotTreatedAsMalformed() {
        fun rows(vararg row: String) = kotlinx.serialization.json.Json.parseToJsonElement("[" + row.joinToString(",") + "]")
            as kotlinx.serialization.json.JsonArray
        val part = """{"id":"ui-msg-3af704e2-49e6-46df-8418-70916b9496ed:assistant:1","message_type":"assistant_message",""" +
            """"content":[{"type":"text","text":"Winter skating at the Bentway."}]}"""
        val ask = """{"id":"ui-msg-6e0c1f2a-9f15","message_type":"user_message","content":"What's on in Toronto?"}"""
        val transcript = assertNotNull(parseTranscript(rows(part, ask)), "a split reply does not invalidate the chat")
        assertEquals(listOf("What's on in Toronto?", "Winter skating at the Bentway."), transcript.spans.map { it.text })
        assertNull(parseTranscript(rows(ask, """{"id":"ui-msg-1:assistant:","role":"assistant","content":"x"}""")), "empty part")
        assertNull(parseTranscript(rows(ask, """{"id":"a:b c","role":"assistant","content":"x"}""")), "outside the grammar")
    }

    @Test fun theNewestNonBlankCompactionSummaryIsTheOneUsed() {
        fun summary(id: String, text: String) = """{"id":"$id","message_type":"summary_message","summary":"$text"}"""
        // listed newest first, as the App Server returns them
        val rows = kotlinx.serialization.json.Json.parseToJsonElement(
            listOf(summary("s2", "   "), summary("s1", "Newest real summary."), summary("s0", "Older summary."))
                .joinToString(",", "[", "]"),
        ) as kotlinx.serialization.json.JsonArray
        assertEquals("Newest real summary.", parseTranscript(rows)?.compaction)
    }
}

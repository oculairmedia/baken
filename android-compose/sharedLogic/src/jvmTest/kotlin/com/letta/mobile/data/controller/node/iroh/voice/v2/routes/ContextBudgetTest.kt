package com.letta.mobile.data.controller.node.iroh.voice.v2.routes

import com.letta.mobile.data.model.MessageId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The handoff budget belongs to the voice engine: configurable, validated, and the only size the composer reads. */
class ContextBudgetTest {
    private fun turn(index: Int) = TranscriptSpan(
        if (index % 2 == 0) TranscriptRole.User else TranscriptRole.Assistant, MessageId("m$index"),
        "Turn number $index about the quarterly billing migration, with its own distinct detail number $index to remember.",
    )

    private val chat = LiveTranscript((0 until 60).map(::turn), compaction = "The user is migrating the billing service to Postgres.")

    private fun lines(handoff: LiveHandoff) = handoff.evidence.orEmpty().lines().filter { it.isNotBlank() }

    @Test fun defaultIsTheValueThePersonaPlexPromptWasSizedFor() {
        assertEquals(Tokens(200), ContextBudget.DEFAULT.maxTokens)
        assertSame(ContextBudget.PERSONAPLEX, ContextBudget.DEFAULT)
        // Every share reproduces the constant it replaced, so the default changes no output.
        val b = ContextBudget.DEFAULT
        assertEquals(
            listOf(100, 100, 56, 50, 10, 14, 4, 6, 44, 12, 40, 28),
            listOf(
                b.evidence, b.summary, b.span, b.pinned, b.minSpan, b.item, b.minItem, b.lead, b.gist, b.minGist,
                b.gistScoreCap, b.compaction,
            ).map { it.count },
        )
    }

    @Test fun aLargerBudgetKeepsMoreTurnsAndALongerSummary() {
        val small = composeHandoff(chat, Title("Billing"), ContextBudget.of(100)!!)
        val normal = composeHandoff(chat, Title("Billing"), ContextBudget.DEFAULT)
        val large = composeHandoff(chat, Title("Billing"), ContextBudget.of(800)!!)
        assertTrue(lines(small).size < lines(normal).size, "${lines(small).size} < ${lines(normal).size}")
        assertTrue(lines(normal).size < lines(large).size, "${lines(normal).size} < ${lines(large).size}")
        assertTrue(small.tokens < normal.tokens && normal.tokens < large.tokens)
        assertTrue(small.summary.orEmpty().length <= large.summary.orEmpty().length)
    }

    @Test fun everyBudgetIsRespectedAndTheNewestTurnIsAlwaysPresent() {
        for (tokens in listOf(40, 60, 100, 200, 400, 1000, 4000)) {
            val budget = ContextBudget.of(tokens)!!
            val handoff = composeHandoff(chat, Title("Billing"), budget)
            assertTrue(handoff.tokens <= budget.maxTokens, "$tokens: ${handoff.tokens}")
            assertTrue(Tokens.of(handoff.evidence.orEmpty()) <= budget.evidence, "$tokens evidence")
            assertTrue(Tokens.of(handoff.summary.orEmpty()) <= budget.summary, "$tokens summary")
            val newest = handoff.evidence.orEmpty().lines().last()
            assertTrue(newest.startsWith("Assistant: "), "$tokens: the newest turn (59, the assistant's) is kept: $newest")
            // Clipped from the middle to a span's share of the budget, so only a span wide enough keeps its tail whole.
            if (tokens >= 70) assertTrue(newest.contains("number 59"), "$tokens: $newest")
        }
    }

    @Test fun aSmallBudgetStillSaysWhatTheChatWasAbout() {
        val handoff = composeHandoff(chat, Title("Billing"), ContextBudget.of(60)!!)
        assertTrue(handoff.summary.orEmpty().contains("Billing"), handoff.summary)
    }

    @Test fun valuesOutsideTheEngineRangeAreRejected() {
        for (bad in listOf(null, -1, 0, 1, 39, 4001, Int.MAX_VALUE, Int.MIN_VALUE)) assertNull(ContextBudget.of(bad), "$bad")
        for (good in listOf(40, 200, 375, 4000)) assertEquals(Tokens(good), ContextBudget.of(good)?.maxTokens)
    }

    @Test fun environmentOverridesAndFallsBackToTheDefaultOnAnythingInvalid() {
        fun budget(value: String?) = ContextBudget.fromEnvironment { if (it == ContextBudget.ENV) value else null }.maxTokens.count
        assertEquals(200, budget(null))
        assertEquals(200, budget(""))
        assertEquals(200, budget("  "))
        assertEquals(600, budget("600"))
        assertEquals(600, budget(" 600 "))
        for (bad in listOf("abc", "12.5", "-5", "0", "39", "4001", "99999999999", "1e3", "0x20", "200 tokens")) {
            assertEquals(200, budget(bad), "'$bad' must fall back to the default, not half-apply")
        }
    }

    @Test fun theEnvironmentVariableIsTheDocumentedOne() = assertEquals("BAKEN_LIVE_CONTEXT_TOKENS", ContextBudget.ENV)

    @Test fun aPluginManifestBudgetIsTheHandoffsAfterThePersona() {
        // voice-backend-plugin-v1: context.max_tokens covers persona + summary + turns, net of the plugin's own overhead.
        assertEquals(Tokens(375 - 60), ContextBudget.netOfPersona(375, 60)?.maxTokens)
        assertEquals(Tokens(3000 - 60), ContextBudget.netOfPersona(3000, 60)?.maxTokens)
        assertNull(ContextBudget.netOfPersona(80, 60), "a persona that leaves nothing for the chat is a configuration error")
        assertNull(ContextBudget.netOfPersona(50, 60))
    }

    @Test fun theBudgetReachesThePreparedFrameAndChangesIt() = kotlinx.coroutines.test.runTest {
        val request = LiveContextRequest(
            com.letta.mobile.data.voice.host.v2.base.VoiceCallId("call"), com.letta.mobile.data.model.AgentId("agent"),
            com.letta.mobile.data.model.ConversationId("chat"),
        )
        val rows = kotlinx.serialization.json.JsonArray(
            chat.spans.reversed().map { span ->
                kotlinx.serialization.json.buildJsonObject {
                    put("id", kotlinx.serialization.json.JsonPrimitive(span.message.value))
                    put("role", kotlinx.serialization.json.JsonPrimitive(span.role.label.lowercase()))
                    put("content", kotlinx.serialization.json.JsonPrimitive(span.text))
                }
            },
        )
        suspend fun evidenceLines(budget: ContextBudget): Int {
            val context = assertNotNull(LiveContextPreparation(request, { true }, budget = budget).prepare { rows })
            val frame = kotlinx.serialization.json.Json.parseToJsonElement(context.frame()) as kotlinx.serialization.json.JsonObject
            return (frame["evidence"] as kotlinx.serialization.json.JsonPrimitive).content.lines().size
        }
        assertTrue(evidenceLines(ContextBudget.of(100)!!) < evidenceLines(ContextBudget.of(800)!!))
    }
}

package ca.oculair.baken.data.controller.node.iroh.voice.v2.routes

import ca.oculair.baken.data.model.MessageId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The handoff budget belongs to the voice engine: configurable, validated, and the only size the composer reads. */
class HandoffBudgetTest {
    private fun turn(index: Int) = TranscriptSpan(
        if (index % 2 == 0) TranscriptRole.User else TranscriptRole.Assistant, MessageId("m$index"),
        "Turn number $index about the quarterly billing migration, with its own distinct detail number $index to remember.",
    )

    private val chat = LiveTranscript((0 until 60).map(::turn), compaction = "The user is migrating the billing service to Postgres.")

    private fun lines(handoff: LiveHandoff) = handoff.evidence.orEmpty().lines().filter { it.isNotBlank() }

    @Test fun defaultIsTheValueThePersonaPlexPromptWasSizedFor() {
        assertEquals(Tokens(200), HandoffBudget.DEFAULT.maxTokens)
        assertSame(HandoffBudget.PERSONAPLEX, HandoffBudget.DEFAULT)
        // Every share reproduces the constant it replaced, so the default changes no output.
        val b = HandoffBudget.DEFAULT
        assertEquals(
            listOf(100, 100, 56, 50, 10, 14, 4, 6, 44, 12, 40, 28),
            listOf(
                b.evidence, b.summary, b.span, b.pinned, b.minSpan, b.item, b.minItem, b.lead, b.gist, b.minGist,
                b.gistScoreCap, b.compaction,
            ).map { it.count },
        )
    }

    @Test fun aLargerBudgetKeepsMoreTurnsAndALongerSummary() {
        val small = composeHandoff(chat, Title("Billing"), HandoffBudget.of(100)!!)
        val normal = composeHandoff(chat, Title("Billing"), HandoffBudget.DEFAULT)
        val large = composeHandoff(chat, Title("Billing"), HandoffBudget.of(800)!!)
        assertTrue(lines(small).size < lines(normal).size, "${lines(small).size} < ${lines(normal).size}")
        assertTrue(lines(normal).size < lines(large).size, "${lines(normal).size} < ${lines(large).size}")
        assertTrue(small.tokens < normal.tokens && normal.tokens < large.tokens)
        assertTrue(small.summary.orEmpty().length <= large.summary.orEmpty().length)
    }

    @Test fun everyBudgetIsRespectedAndTheNewestTurnIsAlwaysPresent() {
        for (tokens in listOf(40, 60, 100, 200, 400, 1000, 6000, 32_000)) {
            val budget = HandoffBudget.of(tokens)!!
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
        val handoff = composeHandoff(chat, Title("Billing"), HandoffBudget.of(60)!!)
        assertTrue(handoff.summary.orEmpty().contains("Billing"), handoff.summary)
    }

    @Test fun valuesOutsideTheEngineRangeAreRejected() {
        for (bad in listOf(null, -1, 0, 1, 39, 32_001, Int.MAX_VALUE, Int.MIN_VALUE)) assertNull(HandoffBudget.of(bad), "$bad")
        for (good in listOf(40, 200, 375, 6000, 32_000)) assertEquals(Tokens(good), HandoffBudget.of(good)?.maxTokens)
    }

    @Test fun environmentOverridesAndFallsBackToTheDefaultOnAnythingInvalid() {
        fun budget(value: String?) = HandoffBudget.fromEnvironment { if (it == HandoffBudget.ENV) value else null }.maxTokens.count
        assertEquals(200, budget(null))
        assertEquals(200, budget(""))
        assertEquals(200, budget("  "))
        assertEquals(600, budget("600"))
        assertEquals(600, budget(" 600 "))
        for (bad in listOf("abc", "12.5", "-5", "0", "39", "32001", "99999999999", "1e3", "0x20", "200 tokens")) {
            assertEquals(200, budget(bad), "'$bad' must fall back to the default, not half-apply")
        }
    }

    @Test fun theEnvironmentVariableIsTheDocumentedOne() = assertEquals("BAKEN_LIVE_CONTEXT_TOKENS", HandoffBudget.ENV)

    @Test fun aPluginManifestBudgetIsTheHandoffsAfterThePersona() {
        // voice-backend-plugin-v1: context.max_tokens covers persona + summary + turns, net of the plugin's own overhead.
        assertEquals(Tokens(375 - 60), HandoffBudget.netOfPersona(375, 60)?.maxTokens)
        assertEquals(Tokens(3000 - 60), HandoffBudget.netOfPersona(3000, 60)?.maxTokens)
        assertNull(HandoffBudget.netOfPersona(80, 60), "a persona that leaves nothing for the chat is a configuration error")
        assertNull(HandoffBudget.netOfPersona(50, 60))
    }

    @Test fun theBudgetReachesThePreparedFrameAndChangesIt() = kotlinx.coroutines.test.runTest {
        val request = LiveContextRequest(
            ca.oculair.baken.data.voice.host.v2.base.VoiceCallId("call"), ca.oculair.baken.data.model.AgentId("agent"),
            ca.oculair.baken.data.model.ConversationId("chat"),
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
        suspend fun evidenceLines(budget: HandoffBudget): Int {
            val context = assertNotNull(LiveContextPreparation(request, { true }, budget = budget).prepare { rows })
            val frame = kotlinx.serialization.json.Json.parseToJsonElement(context.frame()) as kotlinx.serialization.json.JsonObject
            return (frame["evidence"] as kotlinx.serialization.json.JsonPrimitive).content.lines().size
        }
        assertTrue(evidenceLines(HandoffBudget.of(100)!!) < evidenceLines(HandoffBudget.of(800)!!))
    }

    @Test fun theBudgetIsDerivedFromTheLandedPluginManifestsThemselves() {
        val persona = "You are Lester, speaking with the user by voice. You are in a live call with the user now. " +
            "Don't introduce yourself or say your name unless asked."
        val personaTokens = estimateTokens(persona)
        val manifests = ca.oculair.baken.data.voice.backend.BackendFixtures.all()
            .filter { fixture -> fixture.frames.any { it.type == "hello.ack" } }
            .associate { it.file to it.manifest().context }
        assertTrue(manifests.size >= 4, "the contract's fixtures carry several engines' manifests: ${manifests.keys}")
        for ((file, context) in manifests) {
            val budget = assertNotNull(HandoffBudget.fromManifest(context, persona), file)
            assertEquals(Tokens(context.maxTokens - personaTokens), budget.maxTokens, file)
            assertTrue(Tokens(context.maxTokens) > budget.maxTokens, "$file: the handoff is what is left after the persona")
        }
        val personaplex = assertNotNull(manifests.values.firstOrNull { it.maxTokens == 375 }, "the PersonaPlex manifest says 375")
        assertTrue(HandoffBudget.fromManifest(personaplex, persona)!!.maxTokens < Tokens(375))
        val bigger = manifests.values.filter { it.maxTokens > 375 }.map { HandoffBudget.fromManifest(it, persona)!! }
        val larger = bigger.all { it.maxTokens > HandoffBudget.DEFAULT.maxTokens }
        assertTrue(bigger.isNotEmpty() && larger, "larger engines get larger handoffs")
    }

    @Test fun aPersonaThatLeavesNothingForTheChatIsAConfigurationError() {
        val tiny = ca.oculair.baken.data.voice.backend.BackendFixtures.all().first { f -> f.frames.any { it.type == "hello.ack" } }
            .manifest().context.copy(maxTokens = 30)
        assertNull(HandoffBudget.fromManifest(tiny, "word ".repeat(100)))
    }
}

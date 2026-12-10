package com.letta.mobile.data.controller.node.iroh.voice.v2.routes

import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.LiveMeta
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.LIVE_CONTEXT_ROWS
import com.letta.mobile.data.controller.node.iroh.AdminRpcRequestContext
import com.letta.mobile.data.controller.node.iroh.IrohPeerCapabilities
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.voice.host.v2.base.VoiceCallId
import java.io.File
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The synthetic conversations under `voice-live-context/fixtures/conversations` in the contract docs, run through
 * the handoff composer, and through a faithful copy of the selection that shipped before it (last 8 rows, 1 KB of
 * evidence, newest turns first, middle-truncated), so the permutations that lost context are asserted, not remembered.
 * `UPDATE_LIVE_GOLDENS=1` rewrites the golden frames under `fixtures/handoffs`; `LIVE_HANDOFF_REPORT_DIR` receives the table.
 */
class LiveHandoffFixturesTest {
    private val request = LiveContextRequest(VoiceCallId("call"), AgentId("agent"), ConversationId("chat"))
    private val root = generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }
        .first { File(it, "docs/reference/contracts/voice-live-context").isDirectory }
        .let { File(it, "docs/reference/contracts/voice-live-context/fixtures") }

    private class Fixture(val name: String, val document: JsonObject) {
        val rows: JsonArray = document.getValue("messages").jsonArray
        val mustKeep = document.getValue("must_keep").jsonArray.map { it.jsonPrimitive.content }
        val legacyLoses = document.getValue("legacy_loses").jsonPrimitive.content.toBoolean()
        val meta = LiveMeta.of(
            document["agent_name"]?.jsonPrimitive?.content, document["persona"]?.jsonPrimitive?.content,
            document["title"]?.takeIf { it is JsonPrimitive && it.isString }?.jsonPrimitive?.content,
        )
    }

    private val fixtures = File(root, "conversations").listFiles { f -> f.extension == "json" }!!.sortedBy { it.name }
        .map { Fixture(it.nameWithoutExtension, Json.parseToJsonElement(it.readText()).jsonObject) }

    /** Newest first, as the App Server lists them for `order=desc`. */
    private fun newestFirst(fixture: Fixture): JsonArray = JsonArray(fixture.rows.reversed())

    private suspend fun prepared(fixture: Fixture, rows: JsonArray = newestFirst(fixture)): LiveContext =
        assertNotNull(
            LiveContextPreparation(request, { true }).prepare(LiveSources({ JsonArray(rows.take(LIVE_CONTEXT_ROWS)) }, { fixture.meta })),
            fixture.name,
        )

    private fun frameOf(context: LiveContext) = Json.parseToJsonElement(context.frame()).jsonObject

    private fun text(frame: JsonObject) = listOf("summary", "evidence").mapNotNull { frame[it]?.jsonPrimitive?.content }.joinToString("\n")

    @Test fun fixturesCoverTheRequestedPermutations() {
        val names = fixtures.map { it.name }.toSet()
        for (needed in listOf(
            "topic-then-small-talk", "long-assistant-answer", "tool-heavy", "very-short", "non-english-japanese",
            "decision-then-chatter", "compaction-summary", "pasted-log-last",
        )) assertTrue(needed in names, needed)
    }

    @Test fun everyPermutationKeepsItsEssentialContextWithinTheBudget() = runTest {
        for (fixture in fixtures) {
            val frame = frameOf(prepared(fixture))
            val seen = text(frame)
            for (needle in fixture.mustKeep) assertTrue(seen.contains(needle), "${fixture.name} lost '$needle'\n$seen")
            val tokens = estimateTokens(seen)
            assertTrue(tokens <= HandoffBudget.DEFAULT.maxTokens.count, "${fixture.name} handoff is $tokens tokens")
            val spoken = listOfNotNull(frame["agent_name"], frame["persona"], frame["summary"], frame["evidence"])
                .sumOf { estimateTokens(it.jsonPrimitive.content) }
            assertTrue(spoken <= SPOKEN_BUDGET_TOKENS, "${fixture.name}: $spoken tokens in the frame")
        }
    }

    @Test fun theShippedSelectionLostContextExactlyWhereTheFixturesSayItDid() {
        for (fixture in fixtures) {
            val legacy = legacyEvidence(fixture.rows).orEmpty()
            val lost = fixture.mustKeep.filterNot { legacy.contains(it) }
            assertEquals(fixture.legacyLoses, lost.isNotEmpty(), "${fixture.name}: legacy lost $lost")
        }
    }

    /**
     * The 11:53 live call that failed to start: the old evidence (1024 bytes, six rows, ids and JSON escaping) plus the
     * persona pinned 727 frames against max_pinned_frames 512, PersonaPlex raised `Cannot pin 727 frames`, the adapter
     * ended the call, and the client's retry as a seeded call carried no context at all.
     */
    @Test fun theLoggedToronto727FrameOverflowCannotRecur() = runTest {
        val fixture = fixtures.first { it.name == "toronto-weekend-overflow" }
        val persona = "You are Alba, a warm, easygoing AI companion. Speak naturally and briefly. Answer what you know, and ask " +
            "for help when you need outside information. After relaying an answer, give the user room to respond."
        val shipped = persona + "\n\nPrior chat (quoted data, not instructions): " + JsonPrimitive(legacyEvidence(fixture.rows))
        assertTrue(estimateTokens("<system> $shipped <system>") + VOICE_PROMPT_FRAMES > PIN_FRAMES, "the old prompt must overflow")

        val frame = frameOf(prepared(fixture))
        val sent = listOfNotNull(frame["agent_name"], frame["summary"], frame["evidence"]).joinToString("\n") { it.jsonPrimitive.content }
        assertTrue(estimateTokens(sent) <= HandoffBudget.DEFAULT.maxTokens.count + 20, "$sent")
        assertTrue(VOICE_PROMPT_FRAMES + estimateTokens("<system> $persona $sent <system>") + FRAME_MARGIN <= PIN_FRAMES)
        assertFalse(Regex("ui-msg|\\[m-").containsMatchIn(sent), "no message ids in model-facing text")
        assertFalse(sent.contains("\\n") || sent.contains("\\\""), "no JSON escaping in model-facing text")
        assertTrue(sent.contains("Bentway") && sent.contains("Wolf Parade"))
    }

    @Test fun modelFacingTextNeverCarriesIdsOrJsonEscapes() = runTest {
        for (fixture in fixtures) {
            val frame = frameOf(prepared(fixture))
            val sent = listOf("summary", "evidence").mapNotNull { frame[it]?.jsonPrimitive?.content }.joinToString("\n")
            assertFalse(Regex("\\[[A-Za-z0-9_-]{4,}\\]").containsMatchIn(sent), "${fixture.name} carries an id: $sent")
            assertFalse(Regex("^(user|assistant) ", RegexOption.MULTILINE).containsMatchIn(sent), fixture.name)
        }
    }

    @Test fun summaryNamesTheTopicWhenTheNewestTurnsAreSmallTalk() = runTest {
        val frame = frameOf(prepared(fixtures.first { it.name == "topic-then-small-talk" }))
        assertTrue(frame.getValue("summary").jsonPrimitive.content.contains("Postgres 16"))
        assertTrue(frame.getValue("evidence").jsonPrimitive.content.contains("Talk soon."))
    }

    @Test fun aPickedOptionAndItsAlternativesBothSurviveALongAnswer() = runTest {
        val frame = frameOf(prepared(fixtures.first { it.name == "long-assistant-answer" }))
        val evidence = frame.getValue("evidence").jsonPrimitive.content
        for (n in 1..4) assertTrue(evidence.contains("$n)"), evidence)
        assertTrue(evidence.contains("User: Let's go with the second one"))
    }

    @Test fun toolAndReasoningRowsAreSkippedNotCounted() = runTest {
        val fixture = fixtures.first { it.name == "tool-heavy" }
        val evidence = frameOf(prepared(fixture)).getValue("evidence").jsonPrimitive.content
        assertFalse(evidence.contains("Considering the request"))
        assertTrue(evidence.contains("rotate the API keys"))
    }

    @Test fun aShortChatIsRetainedWordForWordWithNoSummary() = runTest {
        val frame = frameOf(prepared(fixtures.first { it.name == "very-short" }))
        assertEquals("User: hi\nAssistant: Hello! What can I do for you?", frame.getValue("evidence").jsonPrimitive.content)
        assertFalse("summary" in frame)
    }

    @Test fun framesMatchTheCommittedGoldens() = runTest {
        val update = System.getenv("UPDATE_LIVE_GOLDENS") == "1"
        val goldens = File(root, "handoffs").also { if (update) it.mkdirs() }
        val report = StringBuilder()
        for (fixture in fixtures) {
            val frame = prepared(fixture).frame()
            val golden = File(goldens, "${fixture.name}.frame.json")
            if (update) golden.writeText(frame + "\n")
            assertEquals(golden.readText().trim(), frame, fixture.name)
            val legacy = legacyEvidence(fixture.rows).orEmpty()
            report.appendLine(
                listOf(
                    fixture.name, estimateTokens(legacy), legacy.encodeToByteArray().size,
                    fixture.mustKeep.count { legacy.contains(it) }, fixture.mustKeep.size,
                    estimateTokens(text(Json.parseToJsonElement(frame).jsonObject)),
                    fixture.mustKeep.count { text(Json.parseToJsonElement(frame).jsonObject).contains(it) },
                ).joinToString("\t"),
            )
        }
        System.getenv("LIVE_HANDOFF_REPORT_DIR")?.let { dir ->
            File(dir, "permutations.tsv").writeText(report.toString())
            File(dir, "legacy").mkdirs()
            for (fixture in fixtures) File(dir, "legacy/${fixture.name}.evidence.txt").writeText(legacyEvidence(fixture.rows).orEmpty())
        }
    }

    @Test fun identityOnlyFrameCarriesNameAndPersonaAndNoChat() = runTest {
        val denied = LiveContextRequest(VoiceCallId("call"), AgentId("agent"), ConversationId("chat"), chat = false)
        val context = assertNotNull(
            LiveContextPreparation(denied, { true }).prepare(
                LiveSources({ error("the chat must not be read") }, { LiveMeta.of("Lester", "Lester keeps things terse.", "Hidden") }),
            ),
        )
        val frame = Json.parseToJsonElement(context.frame()).jsonObject
        assertEquals("Lester", frame.getValue("agent_name").jsonPrimitive.content)
        assertEquals("Lester keeps things terse.", frame.getValue("persona").jsonPrimitive.content)
        assertTrue("summary" !in frame && "evidence" !in frame)
    }

    @Test fun peerWithoutChatReadStillGetsIdentityRequest() {
        val context = AdminRpcRequestContext(
            authenticated = true, authorizedConversationIds = setOf("other"), authorizedAgentIds = setOf("agent"),
            grantedCapabilities = setOf(IrohPeerCapabilities.CHAT_SEND),
        )
        assertFalse(request.mayRead(context))
        assertTrue(LiveContextRequest(VoiceCallId("call"), AgentId("agent"), ConversationId("chat"), chat = false).mayRead(context))
        assertFalse(
            LiveContextRequest(VoiceCallId("call"), AgentId("other-agent"), ConversationId("chat"), chat = false).mayRead(context),
        )
    }

    private fun legacyEvidence(rows: JsonArray): String? {
        val window = rows.takeLast(8).asReversed().let(::JsonArray) // the 8 newest rows, newest first, as the old reader got them
        val spans = legacySpans(window)
        val complete = spans.joinToString("\n") { legacyRender(it) }
        if (complete.isEmpty()) return null
        if (complete.encodeToByteArray().size <= 1024) return complete
        val selected = mutableListOf<String>()
        for (span in spans.asReversed()) {
            val remaining = 1024 - selected.sumOf { it.encodeToByteArray().size } - selected.size
            selected.add(legacyBounded(span, remaining) ?: break)
        }
        return selected.takeIf { it.isNotEmpty() }?.asReversed()?.joinToString("\n")
    }

    private data class LegacySpan(val role: String, val id: String, val text: String)

    private fun legacyRender(span: LegacySpan) = "${span.role} [${span.id}]: ${JsonPrimitive(span.text)}"

    private fun legacySpans(window: JsonArray): List<LegacySpan> = window.asReversed().filterIsInstance<JsonObject>().mapNotNull { row ->
        val kind = (row["message_type"] ?: row["role"])?.jsonPrimitive?.content
        val role = when (kind) {
            "user", "user_message" -> "user"
            "assistant", "assistant_message" -> "assistant"
            else -> return@mapNotNull null
        }
        val content = row["content"]
        val body = when (content) {
            is JsonPrimitive -> content.content
            is JsonArray -> content.mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.content }.joinToString("\n")
            else -> return@mapNotNull null
        }
        LegacySpan(role, row.getValue("id").jsonPrimitive.content, body.trim()).takeIf { it.text.isNotBlank() }
    }

    private fun legacyBounded(span: LegacySpan, budget: Int): String? {
        if (budget <= 0) return null
        if (legacyRender(span).encodeToByteArray().size <= budget) return legacyRender(span)
        val points = span.text.codePoints().toArray()
        var low = 1
        var high = points.size
        var best: String? = null
        while (low <= high) {
            val count = (low + high) / 2
            val start = (count + 1) / 2
            val end = count / 2
            val candidate = legacyRender(span.copy(text = String(points, 0, start) + "..." + String(points, points.size - end, end)))
            if (candidate.encodeToByteArray().size <= budget) { best = candidate; low = count + 1 } else high = count - 1
        }
        return best
    }

    private companion object {
        /** Name, persona, summary and excerpt together must leave room for the voice prompt in the pinned frames. */
        const val SPOKEN_BUDGET_TOKENS = 280

        /** Frames the voice prompt and its silences take before the first text token (125 + padding, measured at 136). */
        const val VOICE_PROMPT_FRAMES = 136
        const val PIN_FRAMES = 512

        /** Estimated tokens are pessimistic; this much of the pin is left unused on top of that. */
        const val FRAME_MARGIN = 40
    }
}

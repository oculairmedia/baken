package ca.oculair.baken.data.timeline

import ca.oculair.baken.data.chat.projection.ChatDisplayMode
import ca.oculair.baken.ui.common.GroupPosition
import ca.oculair.baken.data.chat.projection.buildChatRenderModel
import ca.oculair.baken.data.chat.projection.groupMessagesForRender
import ca.oculair.baken.data.chat.projection.timelineEventToUiMessage
import ca.oculair.baken.data.model.AssistantMessage
import ca.oculair.baken.data.model.LettaMessage
import ca.oculair.baken.data.model.ToolCall
import ca.oculair.baken.data.model.ToolCallMessage
import ca.oculair.baken.data.model.UserMessage
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * End-to-end regression guard for letta-mobile-45e2k: a live Skill invocation followed by a
 * synthetic `<skill_content name="asus-router">...</skill_content>` payload (string or multipart
 * JSON, user- or assistant-shaped) must be dropped across live stream ingest, hydration merge,
 * full render-model build, and direct grouping, while preserving the canonical Skill tool call
 * and ordinary user prose mentioning `<skill_content>`.
 *
 * Kotlin/Native commonTest naming: punctuation-free camelCase only.
 */
class LiveSkillContentLeakRegressionTest {

    @Test
    fun liveSkillContentEnvelopeIsDroppedAcrossIngestHydrationAndGrouping() {
        val skillPayload = asusRouterSkillEnvelope()
        val multipartPayload = JsonArray(
            listOf(
                buildJsonObject {
                    put("type", JsonPrimitive("text"))
                    put("text", JsonPrimitive(skillPayload))
                },
            ),
        )
        val userProse = "Does <skill_content> stay hidden when loaded by a Skill tool? " +
            "This is ordinary user-authored documentation prose explaining how skill tags behave across live stream and reconnect reconciliation so it exceeds two hundred characters."

        val liveFrames: List<LettaMessage> = listOf(
            UserMessage(id = "msg-user-real", contentRaw = JsonPrimitive(userProse), seqId = 1),
            ToolCallMessage(
                id = "msg-skill-call",
                toolCall = ToolCall(name = "Skill", arguments = """{"skill":"asus-router"}""", toolCallId = "call-skill-1"),
                runId = "run-45e2k",
                seqId = 2,
            ),
            UserMessage(id = "msg-skill-env-str", contentRaw = JsonPrimitive(skillPayload), runId = "run-45e2k", seqId = 3),
            UserMessage(id = "msg-skill-env-part", contentRaw = multipartPayload, runId = "run-45e2k", seqId = 4),
            AssistantMessage(id = "msg-skill-env-asst", contentRaw = JsonPrimitive(skillPayload), runId = "run-45e2k", seqId = 5),
            AssistantMessage(id = "msg-reply", contentRaw = JsonPrimitive("Router status checked."), runId = "run-45e2k", seqId = 6),
        )

        val liveTimeline = liveFrames.fold(Timeline(conversationId = CONVERSATION_ID)) { timeline, frame ->
            reduceStreamFrame(
                TimelineReducerInput(
                    prev = timeline,
                    frame = frame,
                    pendingToolReturnsByCallId = persistentMapOf(),
                ),
            ).next
        }

        val hydratedTimeline = liveTimeline.mergeServerMessages(liveFrames).first
        val uiMessages = hydratedTimeline.events.mapNotNull { timelineEventToUiMessage(it) }
        val renderModel = buildChatRenderModel(uiMessages, ChatDisplayMode.Interactive)
        val grouped = groupMessagesForRender(uiMessages.map { it to GroupPosition.None })

        assertTrue(uiMessages.none { it.content.contains("<skill_content") && it.id != "msg-user-real" })
        assertTrue(renderModel.visibleMessages.none { it.content.contains("ASUS Router Operating Instructions") })
        assertTrue(renderModel.visibleMessages.any { it.role == "user" && it.content == userProse })
        assertEquals(1, uiMessages.count { it.toolCalls.orEmpty().any { call -> call.name == "Skill" } })
        assertTrue(grouped.isNotEmpty())
    }

    private fun asusRouterSkillEnvelope(): String =
        "<skill_content name=\"asus-router\">\n" +
            "---\n" +
            "name: asus-router\n" +
            "description: Inspect and manage the home ASUS router over SSH.\n" +
            "---\n\n" +
            "# ASUS Router Operating Instructions\n\n" +
            "Run diagnostics via ssh admin@192.168.50.1 and check nvram status before modifying wireless settings.\n" +
            "Resource directory: /root/.letta/skills/asus-router/scripts\n" +
            "</skill_content>"

    private companion object {
        const val CONVERSATION_ID = "local-conv-409"
    }
}

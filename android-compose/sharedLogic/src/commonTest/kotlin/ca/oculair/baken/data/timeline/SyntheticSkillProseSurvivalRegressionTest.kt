package ca.oculair.baken.data.timeline

import ca.oculair.baken.data.chat.projection.ChatDisplayMode
import ca.oculair.baken.data.chat.projection.buildChatRenderModel
import ca.oculair.baken.data.chat.projection.timelineEventToUiMessage
import ca.oculair.baken.data.model.AssistantMessage
import ca.oculair.baken.data.model.SyntheticSkillEnvelopeDetector
import ca.oculair.baken.data.model.UserMessage
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Red-first regression guard for letta-mobile-ss80n: ordinary long prose (>= 200 chars) that
 * merely quotes `<skill>`, `<skill_content>`, or `</skill>` inline must survive detection,
 * live ingest, server reconciliation, and chat projection, while real v1/v2 skill envelopes
 * continue to be suppressed.
 *
 * Kotlin/Native commonTest naming: punctuation-free camelCase only.
 */
class SyntheticSkillProseSurvivalRegressionTest {

    @Test
    fun longUserAndAssistantProseQuotingSkillTagsSurvivesDetectionAndReconcile() {
        val longUserProse = "Please explain <skill_content> and <skill id=\"example\"> tags. " +
            "This is an ordinary documentation question from a human asking how </skill> tags " +
            "are rendered in the timeline, not a loaded synthetic skill document."
        val longAssistantProse = "When a Skill tool runs, the backend injects a synthetic payload " +
            "wrapped in <skill_content name=\"slug\"> and </skill_content> tags. Ordinary prose " +
            "like this explanation quoting those tags inline must remain visible in the chat."

        assertTrue(longUserProse.length >= 200)
        assertTrue(longAssistantProse.length >= 200)
        assertFalse(SyntheticSkillEnvelopeDetector.isSyntheticSkillEnvelope("user", longUserProse))
        assertFalse(SyntheticSkillEnvelopeDetector.isSyntheticSkillEnvelope("assistant", longAssistantProse))

        val userMsg = UserMessage(id = "msg-prose-user", contentRaw = JsonPrimitive(longUserProse), seqId = 1)
        val assistantMsg = AssistantMessage(id = "msg-prose-asst", contentRaw = JsonPrimitive(longAssistantProse), seqId = 2)

        val liveTimeline = listOf(userMsg, assistantMsg).fold(Timeline(conversationId = "conv-ss80n")) { acc, frame ->
            reduceStreamFrame(
                TimelineReducerInput(
                    prev = acc,
                    frame = frame,
                    pendingToolReturnsByCallId = persistentMapOf(),
                ),
            ).next
        }
        val liveUiMessages = liveTimeline.events.mapNotNull { timelineEventToUiMessage(it) }
        assertTrue(liveUiMessages.any { it.id == "msg-prose-user" && it.content == longUserProse })
        assertTrue(liveUiMessages.any { it.id == "msg-prose-asst" && it.content == longAssistantProse })

        val reconciledFromEmpty = Timeline(conversationId = "conv-ss80n-reconcile")
            .mergeServerMessages(listOf(userMsg, assistantMsg))
            .first
        val reconciledUiMessages = reconciledFromEmpty.events.mapNotNull { timelineEventToUiMessage(it) }
        assertTrue(reconciledUiMessages.any { it.id == "msg-prose-user" && it.content == longUserProse })
        assertTrue(reconciledUiMessages.any { it.id == "msg-prose-asst" && it.content == longAssistantProse })

        val renderModel = buildChatRenderModel(reconciledUiMessages, ChatDisplayMode.Interactive)
        assertTrue(renderModel.visibleMessages.any { it.id == "msg-prose-user" && it.content == longUserProse })
        assertTrue(renderModel.visibleMessages.any { it.id == "msg-prose-asst" && it.content == longAssistantProse })
    }
}

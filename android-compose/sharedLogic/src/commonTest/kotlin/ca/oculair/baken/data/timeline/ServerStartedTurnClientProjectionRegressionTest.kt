package ca.oculair.baken.data.timeline

import ca.oculair.baken.data.chat.projection.ChatDisplayMode
import ca.oculair.baken.data.chat.projection.buildChatRenderModel
import ca.oculair.baken.data.chat.projection.timelineEventToUiMessage
import ca.oculair.baken.data.model.AssistantMessage
import ca.oculair.baken.data.model.LettaMessage
import ca.oculair.baken.data.model.StopReason
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Shared client-side regression guard for letta-mobile-ydmm3: after a client turn closes,
 * consecutive server-started turns (e.g. background task completions or agent-to-agent arrivals)
 * delivered with fresh run IDs and no local optimistic turn must project directly into the
 * visible chat timeline without requiring a reload or a new human message.
 *
 * Host-side journaling and fanout are covered in ServerStartedTurnFeedTest.
 * Kotlin/Native commonTest naming: punctuation-free camelCase only.
 */
class ServerStartedTurnClientProjectionRegressionTest {

    @Test
    fun serverStartedTurnsAfterClosedClientTurnProjectWithoutReload() {
        val frames: List<LettaMessage> = listOf(
            assistantMessage(id = "msg-client-1", runId = "local-run-1206", seqId = 1, text = "Still running: task_42."),
            StopReason(id = "stop-client-1", reason = "end_turn", runId = "local-run-1206", seqId = 2),
            assistantMessage(id = "msg-server-1", runId = "local-run-1207", seqId = 3, text = "task_42 finished; dispatching review."),
            StopReason(id = "stop-server-1", reason = "end_turn", runId = "local-run-1207", seqId = 4),
            assistantMessage(id = "msg-server-2", runId = "local-run-1208", seqId = 5, text = "Review passed and merged."),
            StopReason(id = "stop-server-2", reason = "end_turn", runId = "local-run-1208", seqId = 6),
        )

        val finalTimeline = frames.fold(Timeline(conversationId = CONVERSATION_ID)) { timeline, frame ->
            reduceStreamFrame(
                TimelineReducerInput(
                    prev = timeline,
                    frame = frame,
                    pendingToolReturnsByCallId = persistentMapOf(),
                ),
            ).next
        }

        val uiMessages = finalTimeline.events.mapNotNull { timelineEventToUiMessage(it) }
        val renderModel = buildChatRenderModel(uiMessages, ChatDisplayMode.Interactive)
        val assistantReplies = renderModel.visibleMessages.filter { it.role == "assistant" }.map { it.content }

        assertEquals(
            listOf(
                "Still running: task_42.",
                "task_42 finished; dispatching review.",
                "Review passed and merged.",
            ),
            assistantReplies,
        )
    }

    private fun assistantMessage(id: String, runId: String, seqId: Int, text: String): LettaMessage =
        AssistantMessage(
            id = id,
            contentRaw = JsonPrimitive(text),
            runId = runId,
            logicalMessageId = "otid-$id",
            seqId = seqId,
        )

    private companion object {
        const val CONVERSATION_ID = "local-conv-95806538"
    }
}

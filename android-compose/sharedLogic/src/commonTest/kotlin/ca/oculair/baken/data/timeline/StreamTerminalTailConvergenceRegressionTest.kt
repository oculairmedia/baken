package ca.oculair.baken.data.timeline

import ca.oculair.baken.data.chat.projection.ChatDisplayMode
import ca.oculair.baken.data.chat.projection.buildChatRenderModel
import ca.oculair.baken.data.chat.projection.timelineEventToUiMessage
import ca.oculair.baken.data.model.AssistantMessage
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * End-to-end regression guard for letta-mobile-9lgfu: out-of-order terminal settlement and
 * hydration merge must converge to the exact complete assistant text in both timeline state and
 * the projected chat render model.
 *
 * Kotlin/Native commonTest naming: punctuation-free camelCase only.
 */
class StreamTerminalTailConvergenceRegressionTest {

    @Test
    fun staleTerminalSettlementNeverTruncatesFinalWordsInProjectedRenderModel() {
        val fullText = "Filing it now and waiting was the right call."
        val stalePrefix = "Filing it now and waiting was the "

        val livePrefix = assistantFrame(content = stalePrefix, runId = "iroh-run-1", seqId = 10)
        val liveComplete = assistantFrame(content = fullText, runId = "iroh-run-1", seqId = 11)
        val staleTerminal = assistantFrame(content = stalePrefix, runId = "run-settled-1", seqId = 9)

        val liveFirst = reduceAll(livePrefix, liveComplete, staleTerminal)
        val terminalFirst = reduceAll(staleTerminal, livePrefix, liveComplete)
        val hydrated = liveFirst.mergeServerMessages(listOf(staleTerminal)).first

        assertEquals(fullText, projectedAssistantContent(liveFirst))
        assertEquals(fullText, projectedAssistantContent(terminalFirst))
        assertEquals(fullText, projectedAssistantContent(hydrated))
    }

    private fun assistantFrame(content: String, runId: String, seqId: Int) = AssistantMessage(
        id = "msg-9lgfu",
        contentRaw = JsonPrimitive(content),
        runId = runId,
        logicalMessageId = "otid-9lgfu",
        seqId = seqId,
    )

    private fun reduceAll(vararg frames: AssistantMessage): Timeline =
        frames.fold(Timeline(conversationId = CONVERSATION_ID)) { timeline, frame ->
            reduceStreamFrame(
                TimelineReducerInput(
                    prev = timeline,
                    frame = frame,
                    pendingToolReturnsByCallId = persistentMapOf(),
                ),
            ).next
        }

    private fun projectedAssistantContent(timeline: Timeline): String {
        val uiMessages = timeline.events.mapNotNull { timelineEventToUiMessage(it) }
        val model = buildChatRenderModel(uiMessages, ChatDisplayMode.Interactive)
        return model.visibleMessages.single { it.role == "assistant" }.content
    }

    private companion object {
        const val CONVERSATION_ID = "conv-9lgfu-e2e"
    }
}

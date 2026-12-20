package ca.oculair.baken.data.chat.send

import ca.oculair.baken.data.model.AssistantMessage
import ca.oculair.baken.data.transport.WsTimelineEvent
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Regression guard for letta-mobile-o68nw: streamed deltas for an in-flight run must never bleed
 * into another open chat (neither another agent nor another conversation of the same agent).
 *
 * Kotlin/Native commonTest naming: punctuation-free camelCase only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class CrossChatStreamBleedRegressionTest : ChatSendCoordinatorConversationFixture() {

    private data class DispatchOutcome(
        val ingestedIds: List<String>,
        val routedConversations: List<String?>,
        val streaming: Boolean,
    )

    private suspend fun TestScope.dispatchBackgroundDelta(
        agentId: String,
        messageId: String,
        body: String,
    ): DispatchOutcome {
        val timeline = RecordingTimelineWriter()
        val ui = RecordingUiSink()
        val routedConversations = mutableListOf<String?>()
        val coordinator = coordinator(
            timeline = timeline,
            ui = ui,
            transport = FakeChannelTransport(mutableListOf()),
            scope = backgroundScope,
            recordRuntimeEvent = { _, conversationId -> routedConversations += conversationId },
        ) { CONV_B }
        coordinator.handleEvent(
            WsTimelineEvent.MessageDelta(
                message = AssistantMessage(
                    id = messageId,
                    contentRaw = JsonPrimitive(body),
                    runId = "run-$messageId",
                ),
                conversationId = CONV_A,
                turnId = "turn-$messageId",
                agentId = agentId,
            ),
        )
        return DispatchOutcome(
            ingestedIds = timeline.ingestedMessages.map { it.id },
            routedConversations = routedConversations,
            streaming = ui.isStreaming(),
        )
    }

    @Test
    fun foreignAgentStreamDeltaNeverBleedsIntoOpenChat() = runTest(UnconfinedTestDispatcher()) {
        val outcome = dispatchBackgroundDelta(
            agentId = "agent-other",
            messageId = "msg-foreign",
            body = "Foreign agent output",
        )
        assertTrue(outcome.ingestedIds.isEmpty(), "Foreign agent delta must not ingest into open chat")
        assertTrue(outcome.routedConversations.isEmpty(), "Foreign agent delta must not route to any runtime conversation")
        assertFalse(outcome.streaming, "Foreign agent delta must not mark open chat as streaming")
    }

    @Test
    fun sameAgentOtherConversationDeltaRoutesToNamedConversationNeverOpenConversation() =
        runTest(UnconfinedTestDispatcher()) {
            val outcome = dispatchBackgroundDelta(
                agentId = AGENT_ID,
                messageId = "msg-conv-a",
                body = "Background conversation reply",
            )
            assertEquals(listOf("msg-conv-a"), outcome.ingestedIds)
            assertEquals(listOf<String?>(CONV_A), outcome.routedConversations)
            assertFalse(CONV_B in outcome.routedConversations, "Delta for CONV_A must never route into open CONV_B")
            assertFalse(outcome.streaming, "Background conversation delta must not mark open CONV_B as streaming")
        }

    private companion object {
        const val AGENT_ID = "agent-1"
        const val CONV_A = "conv-a"
        const val CONV_B = "conv-b"
    }
}

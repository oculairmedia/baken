package ca.oculair.baken.data.chat.send

import ca.oculair.baken.data.model.AssistantMessage
import ca.oculair.baken.data.transport.WsTimelineEvent
import kotlinx.coroutines.ExperimentalCoroutinesApi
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

    @Test
    fun foreignAgentStreamDeltaNeverBleedsIntoOpenChat() = runTest(UnconfinedTestDispatcher()) {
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
                    id = "msg-foreign",
                    contentRaw = JsonPrimitive("Foreign agent output"),
                    runId = "run-foreign",
                ),
                conversationId = CONV_A,
                turnId = "turn-foreign",
                agentId = "agent-other",
            ),
        )

        assertTrue(timeline.ingestedMessages.isEmpty(), "Foreign agent delta must not ingest into open chat")
        assertTrue(routedConversations.isEmpty(), "Foreign agent delta must not route to any runtime conversation")
        assertFalse(ui.isStreaming(), "Foreign agent delta must not mark open chat as streaming")
    }

    @Test
    fun sameAgentOtherConversationDeltaRoutesToNamedConversationNeverOpenConversation() =
        runTest(UnconfinedTestDispatcher()) {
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
                        id = "msg-conv-a",
                        contentRaw = JsonPrimitive("Background conversation reply"),
                        runId = "run-conv-a",
                    ),
                    conversationId = CONV_A,
                    turnId = "turn-conv-a",
                    agentId = AGENT_ID,
                ),
            )

            assertEquals(listOf("msg-conv-a"), timeline.ingestedMessages.map { it.id })
            assertEquals(listOf<String?>(CONV_A), routedConversations)
            assertFalse(CONV_B in routedConversations, "Delta for CONV_A must never route into open CONV_B")
            assertFalse(ui.isStreaming(), "Background conversation delta must not mark open CONV_B as streaming")
        }

    private companion object {
        const val AGENT_ID = "agent-1"
        const val CONV_A = "conv-a"
        const val CONV_B = "conv-b"
    }
}

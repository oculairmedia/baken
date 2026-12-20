package ca.oculair.baken.data.chat.projection

import ca.oculair.baken.data.model.ToolCall
import ca.oculair.baken.data.model.ToolCallMessage
import ca.oculair.baken.data.model.UiApprovalResponse
import ca.oculair.baken.data.model.UiMessage
import ca.oculair.baken.data.runtime.PendingApprovalDetails
import ca.oculair.baken.data.timeline.Timeline
import ca.oculair.baken.data.timeline.TimelineReducerInput
import ca.oculair.baken.data.timeline.reduceStreamFrame
import ca.oculair.baken.runtime.RuntimeUserInputTools
import kotlinx.collections.immutable.persistentMapOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Regression guard for letta-mobile-byard: an AskUserQuestion emitted as a plain ToolCallMessage
 * joined with the host's parked PendingApprovalDetails snapshot must project an actionable
 * UiApprovalRequest (requiresUserInput == true) and clear cleanly once answered.
 *
 * Kotlin/Native commonTest naming: punctuation-free camelCase only.
 */
class AskUserQuestionCardProjectionRegressionTest {

    @Test
    fun askUserQuestionToolCallJoinedWithParkedApprovalProjectsActionableCardAndClearsWhenAnswered() {
        val toolCallFrame = ToolCallMessage(
            id = "msg-byard-ask",
            toolCall = ToolCall(
                name = RuntimeUserInputTools.ASK_USER_QUESTION,
                arguments = """{"questions":[{"question":"Proceed with deploy?"}]}""",
                toolCallId = TOOL_CALL_ID,
            ),
            runId = "run-byard-1",
            seqId = 1,
        )

        val timeline = reduceStreamFrame(
            TimelineReducerInput(
                prev = Timeline(conversationId = "local-conv-411"),
                frame = toolCallFrame,
                pendingToolReturnsByCallId = persistentMapOf(),
            ),
        ).next

        val uiMessages = timeline.events.mapNotNull { timelineEventToUiMessage(it) }
        val parked = PendingApprovalDetails(
            approvalId = APPROVAL_ID,
            toolCallId = TOOL_CALL_ID,
            toolName = RuntimeUserInputTools.ASK_USER_QUESTION,
        )
        val joined = withPendingApprovalDetails(uiMessages, mapOf(TOOL_CALL_ID to parked))
        val pending = pendingUserInputApproval(joined)

        assertNotNull(pending, "AskUserQuestion joined with parked details must surface a pending approval card")
        assertEquals(APPROVAL_ID, pending.requestId)
        assertTrue(pending.requiresUserInput())
        assertEquals(RuntimeUserInputTools.ASK_USER_QUESTION, pending.toolCalls.single().name)

        val answeredMessages = joined + UiMessage(
            id = "msg-byard-resp",
            role = "user",
            content = "",
            timestamp = "2026-09-14T19:50:25Z",
            approvalResponse = UiApprovalResponse(requestId = APPROVAL_ID, approved = true),
        )
        assertNull(pendingUserInputApproval(answeredMessages))
    }

    private companion object {
        const val TOOL_CALL_ID = "call_byard_411"
        const val APPROVAL_ID = "perm-call_byard_411"
    }
}

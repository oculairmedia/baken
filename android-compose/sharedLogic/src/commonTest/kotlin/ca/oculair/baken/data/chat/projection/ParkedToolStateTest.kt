package ca.oculair.baken.data.chat.projection

import ca.oculair.baken.data.model.UiApprovalRequest
import ca.oculair.baken.data.model.UiApprovalToolCall
import ca.oculair.baken.data.model.UiToolApprovalDecision
import ca.oculair.baken.data.model.UiToolCall
import ca.oculair.baken.data.runtime.PendingApprovalDetails
import kotlin.test.Test
import kotlin.test.assertEquals

class ParkedToolStateTest {
    // Round 7: history contained a Bash request but neither a status nor a tool return.
    private val arguments = """{"command":"printf approved >> write1"}"""
    private val call = UiToolCall(name = "Bash", arguments = arguments, result = null, status = null, toolCallId = "calltest0")
    private val request = UiApprovalRequest(
        requestId = "perm-calltest0",
        toolCalls = listOf(UiApprovalToolCall("calltest0", "Bash", arguments), UiApprovalToolCall("other", "Bash", arguments)),
        details = PendingApprovalDetails("perm-calltest0", "calltest0", "Bash"),
    )

    @Test
    fun onlyParkedCallWaitsAcrossReload() {
        for (settled in listOf(false, true)) {
            val row = call.copy(settled = settled)
            val ordinary = if (settled) ToolTimelineState.Succeeded else ToolTimelineState.Running
            assertEquals(ToolTimelineState.AwaitingApproval, classifyToolCallState(row, request))
            assertEquals(ordinary, classifyToolCallState(row, request.copy(details = null)))
            assertEquals(ordinary, classifyToolCallState(row.copy(toolCallId = "other"), request))
        }
    }

    @Test
    fun decisionAndReturnSupersedePendingDetails() {
        val approved = call.copy(approvalDecision = UiToolApprovalDecision.Approved)
        val rejected = call.copy(approvalDecision = UiToolApprovalDecision.Rejected, settled = true)
        assertEquals(ToolTimelineState.Running, classifyToolCallState(approved, request))
        assertEquals(ToolTimelineState.Succeeded, classifyToolCallState(approved.copy(result = "ok"), request))
        assertEquals(ToolTimelineState.Rejected, classifyToolCallState(rejected, request))
    }
}

package ca.oculair.baken.data.mapper

import ca.oculair.baken.data.model.ApprovalDecisionStatus
import ca.oculair.baken.data.model.ApprovalResponseMessage
import ca.oculair.baken.data.model.ApprovalResult
import ca.oculair.baken.data.model.UnknownMessage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ApprovalResponseMappingTest {
    @Test
    fun requestAndPerCallDecisionsStayIndependent() {
        val response = ApprovalResponseMessage(
            id = "response",
            approvalRequestId = "request",
            approve = false,
            reason = "overall",
            approvals = listOf(
                ApprovalResult(),
                ApprovalResult(toolCallId = " "),
                ApprovalResult(toolCallId = " call ", approve = true, status = "future", reason = "individual"),
            ),
        )
        val payload = assertNotNull(response.toAppMessage()?.approvalResponse)
        assertEquals("request", payload.requestId)
        assertEquals(false, payload.approved)
        assertEquals("overall", payload.reason)
        val decision = payload.approvals.single()
        assertEquals(" call ", decision.toolCallId)
        assertEquals(true, decision.approved)
        assertEquals(ApprovalDecisionStatus.Unknown("future"), decision.status)
        assertEquals("individual", decision.reason)
    }

    @Test
    fun absentDecisionsAreEmptyAndUnknownMessagesAreDropped() {
        val response = ApprovalResponseMessage(id = "response")
        assertTrue(assertNotNull(response.toAppMessage()?.approvalResponse).approvals.isEmpty())
        assertNull(UnknownMessage(id = "unknown").toAppMessage())
    }
}

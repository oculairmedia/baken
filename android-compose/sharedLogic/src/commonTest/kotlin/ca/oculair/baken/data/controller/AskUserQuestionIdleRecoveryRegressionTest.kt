package ca.oculair.baken.data.controller

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.runtime.APPROVAL_NOT_PENDING_ERROR
import ca.oculair.baken.data.runtime.InputAckFixture
import ca.oculair.baken.data.runtime.TurnEngineTestAckingClient
import ca.oculair.baken.data.runtime.TurnEngineTestFrames
import ca.oculair.baken.data.runtime.approvalDecision
import ca.oculair.baken.data.runtime.approvalRequestId
import ca.oculair.baken.data.transport.appserver.AppServerApprovalResponseDecision
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerPermissionMode
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.runtime.ConversationId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * Regression guard for letta-mobile-sckls: returning after an idle disconnect and answering a
 * still-pending AskUserQuestion must reattach the runtime, target the real `can_use_tool` gate id
 * with the structured `updatedInput`, and surface a typed rejection if another surface already
 * answered the question.
 *
 * Kotlin/Native commonTest naming: punctuation-free camelCase only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AskUserQuestionIdleRecoveryRegressionTest {

    @Test
    fun askUserQuestionAnswerSucceedsAfterIdleDisconnectAndRuntimeReattach() = runTest {
        val client = TurnEngineTestAckingClient(frames, InputAckFixture.Started)
        val controller = newController(client)
        try {
            controller.startRuntime(AGENT_ID, CONVERSATION_ID, mode = AppServerPermissionMode.Standard)
            runCurrent()
            client.emit(askUserQuestionControlRequest())
            runCurrent()

            controller.onTransportDisconnected("idle timeout")
            controller.markConnected()
            controller.startRuntime(AGENT_ID, CONVERSATION_ID, mode = AppServerPermissionMode.Standard, recoverApprovals = true)
            client.emit(askUserQuestionControlRequest())
            runCurrent()

            val answerPayload = buildJsonObject {
                put("answers", buildJsonObject { put("Deploy now?", "Yes") })
            }
            val result = controller.submitApproval(
                ControllerApprovalAnswer(
                    agentId = AGENT_ID,
                    conversationId = CONVERSATION_ID,
                    approvalRequestId = "display-approval-id",
                    approve = true,
                    toolCallId = TOOL_CALL_ID,
                    updatedInput = answerPayload,
                ),
            )

            assertEquals(ApprovalSubmitResult.Accepted, result)
            val sent = client.approvalInputs().single()
            assertEquals(REAL_GATE_ID, sent.approvalRequestId())
            val decision = assertIs<AppServerApprovalResponseDecision.Allow>(sent.approvalDecision())
            assertEquals(answerPayload, decision.updatedInput)
        } finally {
            controller.close()
        }
    }

    @Test
    fun askUserQuestionAlreadyAnsweredElsewhereReturnsTypedRejection() = runTest {
        val client = TurnEngineTestAckingClient(frames, InputAckFixture.Started).apply {
            approvalAck = InputAckFixture.rejected(APPROVAL_NOT_PENDING_ERROR)
        }
        val controller = newController(client)
        try {
            controller.startRuntime(AGENT_ID, CONVERSATION_ID, mode = AppServerPermissionMode.Standard, recoverApprovals = true)
            runCurrent()

            val result = controller.submitApproval(
                ControllerApprovalAnswer(
                    agentId = AGENT_ID,
                    conversationId = CONVERSATION_ID,
                    approvalRequestId = "display-approval-id",
                    approve = true,
                    toolCallId = TOOL_CALL_ID,
                    updatedInput = buildJsonObject {
                        put("answers", buildJsonObject { put("Deploy now?", "Yes") })
                    },
                ),
            )

            assertEquals(ApprovalSubmitResult.Rejected(APPROVAL_NOT_PENDING_ERROR), result)
        } finally {
            controller.close()
        }
    }

    private fun TestScope.newController(client: TurnEngineTestAckingClient) = DefaultAppServerController(
        client = client,
        requestIdFactory = { "req-sckls" },
        parentCoroutineContext = Dispatchers.Unconfined,
    )

    private fun askUserQuestionControlRequest() = AppServerInboundFrame.ControlRequest(
        requestId = REAL_GATE_ID,
        request = buildJsonObject {
            put("subtype", "can_use_tool")
            put("tool_name", "AskUserQuestion")
            put("tool_call_id", TOOL_CALL_ID)
            put("input", buildJsonObject { put("question", "Deploy now?") })
        },
        agentId = AGENT_ID.value,
        conversationId = CONVERSATION_ID.value,
    )

    private companion object {
        val AGENT_ID = AgentId("agent-sckls")
        val CONVERSATION_ID = ConversationId("conv-sckls")
        const val TOOL_CALL_ID = "toolu_sckls_01"
        const val REAL_GATE_ID = "perm-call_sckls_01"
        val frames = TurnEngineTestFrames(AppServerRuntimeScope(AGENT_ID.value, CONVERSATION_ID.value))
    }
}

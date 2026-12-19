package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.runtime.BackendId
import ca.oculair.baken.runtime.ConversationId
import ca.oculair.baken.runtime.RuntimeEventPayload
import ca.oculair.baken.runtime.RuntimeId
import ca.oculair.baken.runtime.RuntimeRunStatus
import ca.oculair.baken.runtime.ToolApprovalDecision
import ca.oculair.baken.runtime.ToolApprovalDecisionValue
import ca.oculair.baken.runtime.ToolApprovalId
import ca.oculair.baken.runtime.ToolApprovalScope
import ca.oculair.baken.runtime.ToolCallId
import ca.oculair.baken.runtime.TurnCommand
import ca.oculair.baken.runtime.TurnInput
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

/** RH-3a: moving blocks fresh prompts, never the approval needed to finish the running turn. */
@OptIn(ExperimentalCoroutinesApi::class)
class AppServerTurnEnginePlacementGateTest {
    private val input = TurnCommand(
        backendId = BackendId("iroh-node-server"),
        runtimeId = RuntimeId("iroh-node:agent-1:conv-1"),
        agentId = AgentId("agent-1"),
        conversationId = ConversationId("conv-1"),
        input = TurnInput.UserMessage(localMessageId = "local-1", text = "hello"),
    )

    @Test
    fun aMovingGateRejectsEachNewInputButAllowsAnApprovalResponse() = runTest {
        val client = TurnEngineTestAckingClient(
            TurnEngineTestFrames(AppServerRuntimeScope("agent-1", "conv-1")),
            InputAckFixture.NoDisposition,
        )
        val engine = AppServerTurnEngine(client = client, requestIdFactory = { TEST_INPUT_REQUEST_ID })
        var checked = 0
        val refusal = Json.parseToJsonElement(
            """{"error":"not_holder: agent lives on n1","placement":{"state":"moving","retry_after_ms":2000}}""",
        ).jsonObject
        engine.placementRefusal = {
            checked++
            refusal
        }
        repeat(2) {
            val failure = engine.runTurn(input).toList().single().payload as RuntimeEventPayload.RunLifecycleChanged
            assertEquals(RuntimeRunStatus.Failed, failure.status)
            assertEquals(refusal, Json.parseToJsonElement(requireNotNull(failure.reason)))
        }
        assertTrue(client.acknowledgedInputs.isEmpty())
        assertTrue(client.plainInputs.isEmpty())
        val decision = ToolApprovalDecision(
            ToolApprovalId("approval-1"), ToolCallId("call-1"), ToolApprovalDecisionValue.Denied, ToolApprovalScope.Once,
        )
        val answer = input.copy(input = TurnInput.ToolApprovalResponse(decision))
        val turn = launch { engine.runTurn(answer).collect {} }
        runCurrent()
        assertEquals(2, checked)
        assertEquals(1, client.approvalInputs().size)
        turn.cancelAndJoin()
    }
}

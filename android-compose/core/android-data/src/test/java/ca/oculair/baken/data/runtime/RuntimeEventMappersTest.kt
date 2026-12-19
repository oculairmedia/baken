package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ApprovalRequestMessage
import ca.oculair.baken.data.model.ApprovalResponseMessage
import ca.oculair.baken.data.model.ApprovalResult
import ca.oculair.baken.data.model.ToolCall
import ca.oculair.baken.data.model.ToolCallMessage
import ca.oculair.baken.data.model.ToolReturnMessage
import ca.oculair.baken.data.transport.WsTimelineEvent
import ca.oculair.baken.runtime.BackendCapabilities
import ca.oculair.baken.runtime.BackendDescriptor
import ca.oculair.baken.runtime.BackendId
import ca.oculair.baken.runtime.BackendKind
import ca.oculair.baken.runtime.ConversationId
import ca.oculair.baken.runtime.EpochMillis
import ca.oculair.baken.runtime.RuntimeEventDraft
import ca.oculair.baken.runtime.RuntimeEventEnvelope
import ca.oculair.baken.runtime.RuntimeEventId
import ca.oculair.baken.runtime.RuntimeEventOffset
import ca.oculair.baken.runtime.RuntimeEventPayload
import ca.oculair.baken.runtime.RuntimeEventProjector
import ca.oculair.baken.runtime.RuntimeProjection
import ca.oculair.baken.runtime.RuntimeRunStatus
import ca.oculair.baken.runtime.RuntimeId
import ca.oculair.baken.runtime.ToolApprovalDecisionValue
import ca.oculair.baken.runtime.ToolApprovalId
import ca.oculair.baken.runtime.ToolCallId
import ca.oculair.baken.runtime.ToolExecutionStatus
import ca.oculair.baken.runtime.ToolName
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeEventMappersTest {
    private val backend = BackendDescriptor(
        backendId = BackendId("remote-letta:backend-a"),
        runtimeId = RuntimeId("remote-letta:backend-a"),
        kind = BackendKind.RemoteLetta,
        label = "https://backend-a.example.test",
        capabilities = BackendCapabilities(
            supportsStreaming = true,
            supportsMemFs = true,
                supportsToolEvents = true,
                supportsToolExecution = true,
            supportsApprovals = true,
            supportsAgentFileImport = true,
            supportsAgentFileExport = true,
        ),
    )

    @Test
    fun `websocket turn lifecycle maps to shared runtime event draft`() {
        val drafts = WsTimelineEvent.TurnStarted(
            turnId = "turn-1",
            agentId = "agent-1",
            conversationId = "conversation-1",
            runId = "run-1",
        ).toRuntimeEventDrafts(backend)

        val draft = drafts.single()
        val payload = draft.payload as RuntimeEventPayload.RunLifecycleChanged

        assertEquals(backend.backendId, draft.backendId)
        assertEquals(backend.runtimeId, draft.runtimeId)
        assertEquals(AgentId("agent-1"), draft.agentId)
        assertEquals(ConversationId("conversation-1"), draft.conversationId)
        assertEquals(RuntimeRunStatus.Started, payload.status)
    }

    @Test
    fun `tool return before tool call projects into one execution`() {
        val returnDrafts = ToolReturnMessage(
            id = "return-message-1",
            toolReturnRaw = JsonPrimitive("file contents"),
            status = "success",
            toolCallId = "call-1",
            runId = "run-1",
        ).toRuntimeEventDrafts(
            backend = backend,
            fallbackAgentId = AgentId("agent-1"),
            fallbackConversationId = ConversationId("conversation-1"),
        )
        val callDrafts = ToolCallMessage(
            id = "call-message-1",
            toolCalls = listOf(
                ToolCall(
                    toolCallId = "call-1",
                    name = "read_file",
                    arguments = """{"path":"/memory/profile.md"}""",
                ),
            ),
            runId = "run-1",
        ).toRuntimeEventDrafts(
            backend = backend,
            fallbackAgentId = AgentId("agent-1"),
            fallbackConversationId = ConversationId("conversation-1"),
        )

        val projection = RuntimeEventProjector.replay(
            seed = RuntimeProjection(backend.backendId, backend.runtimeId),
            events = (returnDrafts + callDrafts).mapIndexed { index, draft ->
                draft.toEnvelope(offset = index + 1L)
            },
        )

        val tool = projection.toolExecutions.getValue(ToolCallId("call-1"))
        assertEquals(ToolName("read_file"), tool.name)
        assertEquals(ToolExecutionStatus.Succeeded, tool.status)
        assertEquals("file contents", tool.body)
    }

    @Test
    fun `approval request and response map through shared approval contracts`() {
        val requestDrafts = ApprovalRequestMessage(
            id = "approval-1",
            toolCall = ToolCall(
                toolCallId = "call-approval",
                name = "shell",
                arguments = """{"command":"rm -rf /tmp/demo"}""",
            ),
            runId = "run-1",
        ).toRuntimeEventDrafts(
            backend = backend,
            fallbackAgentId = AgentId("agent-1"),
            fallbackConversationId = ConversationId("conversation-1"),
        )
        val responseDrafts = ApprovalResponseMessage(
            id = "approval-response-1",
            approvals = listOf(
                ApprovalResult(
                    toolCallId = "call-approval",
                    approve = false,
                    reason = "dangerous",
                ),
            ),
            approvalRequestId = "approval-1",
            runId = "run-1",
        ).toRuntimeEventDrafts(
            backend = backend,
            fallbackAgentId = AgentId("agent-1"),
            fallbackConversationId = ConversationId("conversation-1"),
        )

        val projection = RuntimeEventProjector.replay(
            seed = RuntimeProjection(backend.backendId, backend.runtimeId),
            events = (requestDrafts + responseDrafts).mapIndexed { index, draft ->
                draft.toEnvelope(offset = index + 1L)
            },
        )

        assertTrue(ToolApprovalId("approval-1") !in projection.pendingApprovals)
        assertEquals(
            ToolApprovalDecisionValue.Denied,
            projection.resolvedApprovals.getValue(ToolApprovalId("approval-1")).decision,
        )
    }

    private fun RuntimeEventDraft.toEnvelope(offset: Long): RuntimeEventEnvelope = RuntimeEventEnvelope(
        offset = RuntimeEventOffset(offset),
        eventId = RuntimeEventId("event-$offset"),
        backendId = backendId,
        runtimeId = runtimeId,
        agentId = agentId,
        conversationId = conversationId,
        runId = runId,
        createdAt = EpochMillis(1_700_000_000_000 + offset),
        source = source,
        payload = payload,
    )
}

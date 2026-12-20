package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.controller.DefaultAppServerController
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerPermissionMode
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.runtime.BackendId
import ca.oculair.baken.runtime.ConversationId
import ca.oculair.baken.runtime.RuntimeEventDraft
import ca.oculair.baken.runtime.RuntimeEventPayload
import ca.oculair.baken.runtime.RuntimeId
import ca.oculair.baken.runtime.RuntimeRunStatus
import ca.oculair.baken.runtime.TurnCommand
import ca.oculair.baken.runtime.TurnInput
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Regression guard for letta-mobile-df1sq: child subagent failures (subagent_id-tagged or
 * foreign-agent_id error_message frames) and private child reasoning must never leak into the
 * parent turn's stream or fail the parent turn while the parent remains healthy.
 *
 * Kotlin/Native commonTest naming: punctuation-free camelCase only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SubagentParentTurnIsolationRegressionTest {

    @Test
    fun fiveChildDispatchFailuresAndPrivateReasoningNeverFailOrPolluteParentTurn() = runTest {
        val client = TurnEngineTestAckingClient(frames, InputAckFixture.Started)
        val controller = DefaultAppServerController(
            client = client,
            requestIdFactory = { "req-df1sq" },
            parentCoroutineContext = Dispatchers.Unconfined,
        )
        try {
            controller.startRuntime(PARENT_AGENT, PARENT_CONV, mode = AppServerPermissionMode.Standard)
            runCurrent()

            val drafts = mutableListOf<RuntimeEventDraft>()
            val turn = launch { controller.runTurn(parentCommand).collect { drafts += it } }
            runCurrent()

            (1..5).forEach { index ->
                client.emit(childErrorDelta(seq = index.toLong(), subagentId = "sub-$index"))
            }
            client.emit(childReasoningDelta(seq = 6L, subagentId = "sub-1"))
            client.emit(foreignAgentErrorDelta(seq = 7L))
            client.emit(parentAssistantDelta(seq = 8L, text = "Parent turn remained healthy."))
            runCurrent()
            turn.cancel()

            val failedStatuses = drafts
                .mapNotNull { it.payload as? RuntimeEventPayload.RunLifecycleChanged }
                .filter { it.status == RuntimeRunStatus.Failed }
            val streamBodies = drafts
                .mapNotNull { it.payload as? RuntimeEventPayload.RemoteStreamFrame }
                .map { it.body }

            assertTrue(failedStatuses.isEmpty(), "child failures must not fail parent turn: $failedStatuses")
            assertTrue(streamBodies.none { it.contains("PRIVATE_CHILD_REASONING") })
            assertTrue(streamBodies.none { it.contains("Child dispatch rejected") })
            assertTrue(streamBodies.any { it.contains("Parent turn remained healthy.") })
        } finally {
            controller.close()
        }
    }

    private fun childErrorDelta(seq: Long, subagentId: String) = AppServerInboundFrame.StreamDelta(
        runtime = PARENT_SCOPE,
        eventSeq = seq,
        emittedAt = "2026-08-21T00:00:0${seq}Z",
        idempotencyKey = "child-err-$seq",
        subagentId = subagentId,
        delta = buildJsonObject {
            put("message_type", "error_message")
            put("detail", "Child dispatch rejected before model execution")
        },
    )

    private fun childReasoningDelta(seq: Long, subagentId: String) = AppServerInboundFrame.StreamDelta(
        runtime = PARENT_SCOPE,
        eventSeq = seq,
        emittedAt = "2026-08-21T00:00:0${seq}Z",
        idempotencyKey = "child-reason-$seq",
        subagentId = subagentId,
        delta = buildJsonObject {
            put("message_type", "reasoning_message")
            put("reasoning", "PRIVATE_CHILD_REASONING")
        },
    )

    private fun foreignAgentErrorDelta(seq: Long) = AppServerInboundFrame.StreamDelta(
        runtime = PARENT_SCOPE,
        eventSeq = seq,
        emittedAt = "2026-08-21T00:00:0${seq}Z",
        idempotencyKey = "foreign-err-$seq",
        delta = buildJsonObject {
            put("message_type", "error_message")
            put("agent_id", "agent-child-foreign")
            put("detail", "Child dispatch rejected before model execution")
        },
    )

    private fun parentAssistantDelta(seq: Long, text: String) = AppServerInboundFrame.StreamDelta(
        runtime = PARENT_SCOPE,
        eventSeq = seq,
        emittedAt = "2026-08-21T00:00:0${seq}Z",
        idempotencyKey = "parent-msg-$seq",
        delta = buildJsonObject {
            put("message_type", "assistant_message")
            put("id", "msg-parent-1")
            put("run_id", "parent-run-1")
            put("content", text)
        },
    )

    private companion object {
        val PARENT_AGENT = AgentId("agent-parent-df1sq")
        val PARENT_CONV = ConversationId("conv-parent-df1sq")
        val PARENT_SCOPE = AppServerRuntimeScope(PARENT_AGENT.value, PARENT_CONV.value)
        val frames = TurnEngineTestFrames(PARENT_SCOPE, runId = "parent-run-1")
        val parentCommand = TurnCommand(
            backendId = BackendId("backend-df1sq"),
            runtimeId = RuntimeId("runtime-df1sq"),
            agentId = PARENT_AGENT,
            conversationId = PARENT_CONV,
            input = TurnInput.UserMessage(localMessageId = "local-df1sq", text = "dispatch workers"),
        )
    }
}

package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.turn.TurnLeasePhase

import app.cash.turbine.test
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.transport.appserver.AppServerChannel
import ca.oculair.baken.data.transport.appserver.AppServerClient
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.runtime.BackendId
import ca.oculair.baken.runtime.ConversationId
import ca.oculair.baken.runtime.RuntimeId
import ca.oculair.baken.runtime.RuntimeRunStatus
import ca.oculair.baken.runtime.RuntimeEventPayload
import ca.oculair.baken.runtime.TurnCommand
import ca.oculair.baken.runtime.TurnInput
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * P3 (real cancel): [AppServerTurnEngine.abort] must address an `abort_message`
 * to the cached runtime scope with the caller-supplied (canonical) run id, so
 * the transport can ask the server to tear down the exact in-flight run.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AppServerTurnEngineAbortTest {

    @Test
    fun onlyAPositiveReplyForTheExactNamedRequestConfirmsAbort() {
        val listener = TurnInputAcknowledgementListener {}
        val request = AppServerCommand.AbortMessage(runtime, requestId = "abort-1", runId = "run-1")
        val reply = AppServerInboundFrame.AbortMessageResponse("abort-1", runtime, aborted = true, success = true)
        listener.observeAbort(request, reply.copy(aborted = false))
        listener.observeAbort(request, reply.copy(success = false))
        listener.observeAbort(request, reply.copy(requestId = "earlier"))
        listener.observeAbort(request, reply.copy(runtime = runtime.copy(conversationId = "other")))
        listener.observeAbort(request.copy(runId = null), reply)
        assertNull(listener.confirmedAbort)
        listener.observeAbort(request, reply)
        assertEquals("run-1", listener.confirmedAbort?.value)
    }

    @Test
    fun anAbortAnswerCannotSettleASuccessorLeaseOrConnection() {
        val owner = TurnLease(1, "runtime", runtime.agentId, runtime.conversationId, 0, TurnLeasePhase.Streaming, runId = "run-1")
        fun freshSlot() = TurnLeaseSlot(TurnRuntimeKey(runtime.agentId, runtime.conversationId))
        var slot = freshSlot()
        slot.lease = owner
        assertTrue(owner.stillOwnsAbort(slot, "run-1", generation = 0))
        assertFalse(owner.stillOwnsAbort(slot, "run-1", generation = 1))
        slot.lease = owner.copy(token = 2)
        assertFalse(owner.stillOwnsAbort(slot, "run-1", generation = 0))
        slot = freshSlot()
        slot.lease = owner.copy(connectionGeneration = 1)
        assertFalse(owner.stillOwnsAbort(slot, "run-1", generation = 1))
        slot = freshSlot()
        slot.lease = owner.copy(runId = "run-2")
        assertFalse(owner.stillOwnsAbort(slot, "run-1", generation = 0))
    }

    @Test
    fun aLocalCancellationCannotBorrowAnEquivalentServerPayload() {
        val listener = TurnInputAcknowledgementListener {}
        val frame = TestRun("run-1").turnFinished(1, TestStopReason.Cancelled)
        val draft = assertNotNull(frame.toTerminalDraft(command))
        listener.observeMappedTerminal(frame, listOf(draft))
        val lifecycle = assertIs<RuntimeEventPayload.RunLifecycleChanged>(draft.payload)
        assertSame(frame, listener.terminalFor(draft.copy().payload))
        assertNull(listener.terminalFor(lifecycle.copy()))
    }

    @Test
    fun abortBeforeAnyRuntimeReturnsNull() = runTest {
        val client = RecordingAbortClient()
        val engine = AppServerTurnEngine(client = client, requestIdFactory = { "req" })
        assertNull(engine.abort("run-1"), "abort must be a no-op before a runtime is started")
        assertTrue(client.abortCommands.isEmpty())
    }

    @Test
    fun abortAddressesCachedRuntimeWithGivenRunId() = runTest {
        val client = RecordingAbortClient()
        val engine = AppServerTurnEngine(client = client, requestIdFactory = { "runtime-start-1" })

        // Run a full turn so the engine caches the runtime scope.
        engine.runTurn(command).test {
            assertIs<RuntimeEventPayload.RunLifecycleChanged>(awaitItem().payload)
            client.emitStopReason()
            assertEquals("stop_reason", assertIs<RuntimeEventPayload.RemoteStreamFrame>(awaitItem().payload).messageType)
            val completed = assertIs<RuntimeEventPayload.RunLifecycleChanged>(awaitItem().payload)
            assertEquals(RuntimeRunStatus.Completed, completed.status)
            awaitComplete()
        }

        val response = engine.abort("real-run-42")
        assertTrue(response != null && response.success)
        assertEquals(1, client.abortCommands.size)
        val sent = client.abortCommands.single()
        assertEquals("agent-1", sent.runtime.agentId)
        assertEquals("conv-1", sent.runtime.conversationId)
        assertEquals("real-run-42", sent.runId)
    }

    private companion object {
        val command = TurnCommand(
            backendId = BackendId("iroh-app-server"),
            runtimeId = RuntimeId("iroh:test"),
            agentId = AgentId("agent-1"),
            conversationId = ConversationId("conv-1"),
            input = TurnInput.UserMessage(localMessageId = "local-1", text = "hi"),
        )
        val runtime = AppServerRuntimeScope("agent-1", "conv-1")
    }

    private class RecordingAbortClient : AppServerClient {
        override val events: Flow<AppServerReceivedFrame> = MutableSharedFlow(extraBufferCapacity = 16)
        val abortCommands = mutableListOf<AppServerCommand.AbortMessage>()

        override suspend fun runtimeStart(command: AppServerCommand.RuntimeStart): AppServerInboundFrame.RuntimeStartResponse =
            AppServerInboundFrame.RuntimeStartResponse(
                requestId = command.requestId,
                success = true,
                runtime = AppServerRuntimeScope(
                    agentId = requireNotNull(command.agentId),
                    conversationId = requireNotNull(command.conversationId),
                ),
            )

        override suspend fun input(command: AppServerCommand.Input) = Unit

        override suspend fun sync(command: AppServerCommand.Sync): AppServerInboundFrame.SyncResponse =
            error("sync unused")

        override suspend fun abort(command: AppServerCommand.AbortMessage): AppServerInboundFrame.AbortMessageResponse {
            abortCommands += command
            return AppServerInboundFrame.AbortMessageResponse(
                requestId = command.requestId ?: "",
                runtime = command.runtime,
                aborted = true,
                success = true,
            )
        }

        override suspend fun adminRpc(command: AppServerCommand.AdminRpc): AppServerInboundFrame.AdminRpcResponse =
            error("adminRpc unused")

        override suspend fun sendExternalToolResponse(command: AppServerCommand.ExternalToolCallResponse) = Unit

        fun emitStopReason() {
            (events as MutableSharedFlow<AppServerReceivedFrame>).tryEmit(
                AppServerReceivedFrame(
                    channel = AppServerChannel.Stream,
                    frame = AppServerInboundFrame.StreamDelta(
                        runtime = runtime,
                        eventSeq = 2,
                        emittedAt = "2026-07-01T00:00:01Z",
                        idempotencyKey = "evt-stop",
                        delta = buildJsonObject {
                            put("message_type", "stop_reason")
                            put("run_id", "run-1")
                        },
                    ),
                    raw = buildJsonObject {
                        put("type", "stream_delta")
                        put("idempotency_key", "evt-stop")
                        put(
                            "delta",
                            buildJsonObject {
                                put("message_type", "stop_reason")
                                put("run_id", "run-1")
                            },
                        )
                    },
                ),
            )
        }
    }
}

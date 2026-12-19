package ca.oculair.baken.data.controller.reconnect

import ca.oculair.baken.data.controller.AppServerControllerState
import ca.oculair.baken.data.controller.DefaultAppServerController
import ca.oculair.baken.data.controller.registry.InMemoryRuntimeRegistry
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.runtime.AppServerTurnEngine
import ca.oculair.baken.data.transport.appserver.AppServerClient
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.runtime.BackendId
import ca.oculair.baken.runtime.ConversationId
import ca.oculair.baken.runtime.RuntimeEventPayload
import ca.oculair.baken.runtime.RuntimeId
import ca.oculair.baken.runtime.RuntimeRunStatus
import ca.oculair.baken.runtime.TurnCommand
import ca.oculair.baken.runtime.TurnInput
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest

class ControllerDisconnectInvalidationTest {
    private class RecordingClient(
        private val onBeforeRuntimeStartReturn: (suspend () -> Unit)? = null,
    ) : AppServerClient {
        override val events: Flow<AppServerReceivedFrame> = MutableSharedFlow()
        val runtimeStarts = mutableListOf<AppServerCommand.RuntimeStart>()

        override suspend fun runtimeStart(
            command: AppServerCommand.RuntimeStart,
        ): AppServerInboundFrame.RuntimeStartResponse {
            runtimeStarts += command
            onBeforeRuntimeStartReturn?.invoke()
            return AppServerInboundFrame.RuntimeStartResponse(
                requestId = command.requestId,
                success = true,
                runtime = AppServerRuntimeScope(
                    agentId = requireNotNull(command.agentId),
                    conversationId = requireNotNull(command.conversationId),
                ),
            )
        }

        override suspend fun input(command: AppServerCommand.Input) = Unit

        override suspend fun sync(command: AppServerCommand.Sync): AppServerInboundFrame.SyncResponse =
            AppServerInboundFrame.SyncResponse(
                requestId = command.requestId ?: "sync",
                runtime = command.runtime,
                success = true,
            )

        override suspend fun abort(
            command: AppServerCommand.AbortMessage,
        ): AppServerInboundFrame.AbortMessageResponse =
            AppServerInboundFrame.AbortMessageResponse(
                requestId = command.requestId ?: "abort",
                runtime = command.runtime,
                aborted = true,
                success = true,
            )

        override suspend fun adminRpc(
            command: AppServerCommand.AdminRpc,
        ): AppServerInboundFrame.AdminRpcResponse =
            AppServerInboundFrame.AdminRpcResponse(requestId = command.requestId, success = true)

        override suspend fun sendExternalToolResponse(command: AppServerCommand.ExternalToolCallResponse) = Unit
    }

    @Test
    fun disconnectClearsCanonicalScopesSoTheNextStartReattaches() = runTest {
        val client = RecordingClient()
        val controller = DefaultAppServerController(client = client)

        controller.startRuntime(AgentId("agent-1"), ConversationId("conv-1"))
        controller.startRuntime(AgentId("agent-1"), ConversationId("conv-1"))
        assertEquals(1, client.runtimeStarts.size, "second start must hit the cache")

        controller.onTransportDisconnected("socket lost")
        assertIs<AppServerControllerState.Disconnected>(controller.state.first())

        // Canonical scopes are generation-local: after disconnect the next start
        // must re-issue runtime_start instead of serving the dead generation's scope.
        controller.startRuntime(AgentId("agent-1"), ConversationId("conv-1"))
        assertEquals(2, client.runtimeStarts.size)

        controller.markConnected()
        assertIs<AppServerControllerState.Connected>(controller.state.first())
    }

    @Test
    fun startedRuntimesAreRecordedDurablyForReconnect() = runTest {
        val client = RecordingClient()
        val registry = InMemoryRuntimeRegistry()
        val controller = DefaultAppServerController(client = client, runtimeRegistry = registry)

        controller.startRuntime(AgentId("agent-1"), ConversationId("conv-1"), cwd = "/workspace")
        controller.onTransportDisconnected("process restart")

        // The durable record survives the disconnect even though the in-memory
        // cache was cleared — this is what the reconnect flow reattaches from.
        val record = registry.load("agent-1:conv-1")
        assertNotNull(record)
        assertEquals(AgentId("agent-1"), record.agentId)
        assertEquals(ConversationId("conv-1"), record.conversationId)
        assertEquals("/workspace", record.cwd)
        assertNotNull(record.canonicalRuntime)
        assertNotNull(record.lastStartedAt)
    }

    @Test
    fun ensureRuntimeFailsWhenGenerationRollsDuringStart() = runTest {
        var generation = 0L
        val client = RecordingClient(
            onBeforeRuntimeStartReturn = { generation += 1 },
        )
        val engine = AppServerTurnEngine(
            client = client,
            requestIdFactory = { "req-1" },
            connectionGenerationProvider = { generation },
        )

        // letta-mobile-by4vm.7: a failed start is a Failed terminal for the caller, not an escaped exception.
        val drafts = engine.runTurn(
            TurnCommand(
                backendId = BackendId("test"),
                runtimeId = RuntimeId("rt"),
                agentId = AgentId("agent-1"),
                conversationId = ConversationId("conv-1"),
                input = TurnInput.UserMessage(localMessageId = "local-1", text = "hi"),
            ),
        ).toList()
        val failed = assertIs<RuntimeEventPayload.RunLifecycleChanged>(drafts.single().payload)
        assertEquals(RuntimeRunStatus.Failed, failed.status)
        assertEquals(
            "App Server turn could not start: Connection generation superseded during runtime_start",
            failed.reason,
        )
        assertEquals(1, client.runtimeStarts.size)
    }

    @Test
    fun runTurnWithoutStartRuntimePersistsRegistryRecord() = runTest {
        val client = RecordingClient()
        val registry = InMemoryRuntimeRegistry()
        val controller = DefaultAppServerController(
            client = client,
            runtimeRegistry = registry,
            parentCoroutineContext = kotlinx.coroutines.Dispatchers.Unconfined,
        )
        try {
            // Drive ensureRuntime via runTurn (no prior startRuntime).
            val drafts = mutableListOf<ca.oculair.baken.runtime.RuntimeEventDraft>()
            val turnJob = launch {
                controller.runTurn(
                    TurnCommand(
                        backendId = BackendId("test"),
                        runtimeId = RuntimeId("rt"),
                        agentId = AgentId("agent-1"),
                        conversationId = ConversationId("conv-1"),
                        input = TurnInput.UserMessage(localMessageId = "local-1", text = "hi"),
                    ),
                ).collect { drafts += it }
            }
            kotlinx.coroutines.delay(50)
            turnJob.cancel()

            val record = registry.load("agent-1:conv-1")
            assertNotNull(record)
            assertEquals(AgentId("agent-1"), record.agentId)
            assertEquals(1, client.runtimeStarts.size)
        } finally {
            controller.close()
        }
    }
}

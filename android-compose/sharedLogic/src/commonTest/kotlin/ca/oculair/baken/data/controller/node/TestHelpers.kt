package ca.oculair.baken.data.controller.node

import ca.oculair.baken.data.controller.AppServerController
import ca.oculair.baken.data.controller.AppServerControllerState
import ca.oculair.baken.data.controller.CanonicalRuntime
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.transport.appserver.AppServerEndpoint
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerPermissionMode
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.runtime.ConversationId
import ca.oculair.baken.runtime.RuntimeEventDraft
import ca.oculair.baken.runtime.TurnCommand
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/**
 * Shared test utilities for node tests.
 */

/**
 * Fake node client for testing.
 * Returns a pre-configured controller for all connection attempts.
 */
internal class FakeNodeClient(
    private val controller: AppServerController,
) : NodeClient {
    override suspend fun connectTo(endpoint: AppServerEndpoint): RemoteNodeHandle {
        return RemoteNodeHandle(controller)
    }
}

/**
 * Fake controller for testing.
 * Returns successful responses for all operations.
 */
class FakeAppServerController : AppServerController {
    override val state: Flow<AppServerControllerState> = flowOf(AppServerControllerState.Connected)

    override suspend fun startRuntime(
        agentId: AgentId,
        conversationId: ConversationId,
        cwd: String?,
        mode: AppServerPermissionMode?,
        recoverApprovals: Boolean,
        forceDeviceStatus: Boolean,
    ): CanonicalRuntime {
        return CanonicalRuntime(
            scope = AppServerRuntimeScope(
                agentId = agentId.value,
                conversationId = conversationId.value,
                actingUserId = "fake-user",
            ),
        )
    }

    override fun runTurn(command: TurnCommand): Flow<RuntimeEventDraft> {
        return flowOf()
    }

    override suspend fun sync(
        runtime: AppServerRuntimeScope,
        recoverApprovals: Boolean,
        forceDeviceStatus: Boolean,
        resumeInterruptedTurn: Boolean,
    ): AppServerInboundFrame.SyncResponse {
        return AppServerInboundFrame.SyncResponse(
            requestId = "fake-sync",
            runtime = runtime,
            success = true,
        )
    }

    override suspend fun abort(
        runtime: AppServerRuntimeScope,
        runId: String?,
    ): AppServerInboundFrame.AbortMessageResponse {
        return AppServerInboundFrame.AbortMessageResponse(
            requestId = "fake-abort",
            runtime = runtime,
            aborted = true,
            success = true,
        )
    }
}

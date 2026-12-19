package ca.oculair.baken.feature.chat.coordination

import ca.oculair.baken.data.chat.approval.ApprovalOutboxCoordinator
import ca.oculair.baken.data.model.process.ProcessId
import ca.oculair.baken.data.chat.approval.OutboxApproval
import ca.oculair.baken.data.chat.approval.OutboxSubmitResult
import ca.oculair.baken.data.repository.api.ISubagentRepository
import ca.oculair.baken.data.repository.agentOfTask
import ca.oculair.baken.data.runtime.ApprovalRelayClient
import ca.oculair.baken.data.runtime.PendingApprovalDetails
import ca.oculair.baken.data.runtime.RelayedPermissionModes
import ca.oculair.baken.data.transport.api.IChannelTransport
import ca.oculair.baken.data.transport.api.stopBackgroundProcess
import ca.oculair.baken.data.transport.appserver.AppServerPermissionMode
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.ui.chat.session.ChatPermissionModeSource
import ca.oculair.baken.ui.chat.session.ChatPermissionModeUiState
import javax.inject.Inject
import ca.oculair.baken.ui.chat.session.chip
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * letta-mobile-bzvro.40: what the Android chat needs from its Iroh host's approval relay: the parked
 * requests (joined onto the timeline so they draw as cards with their rules and diffs) and the
 * conversation's permission-mode chip. Thin binding over the sharedLogic classes.
 */
class ChatApprovalRelay @Inject constructor(
    private val client: ApprovalRelayClient,
    private val modes: RelayedPermissionModes,
    private val transport: IChannelTransport,
    /** letta-mobile-bzvro.14: answers made while the link is down, replayed after the reconnect. */
    val outbox: ApprovalOutboxCoordinator,
    /** Resolves an agent-task row's dispatched child agent, so its stop reaches `subagent_stop`. */
    private val subagents: ISubagentRepository,
) {
    val deviceStatuses get() = transport.deviceStatuses

    suspend fun stopBackgroundProcess(runtime: AppServerRuntimeScope, processId: String) =
        transport.stopBackgroundProcess(runtime, ProcessId(processId), subagents::agentOfTask)

    val pendingDetails: StateFlow<Map<String, PendingApprovalDetails>> get() = client.pending

    /** The chip for [runtime], or null (no chip) while the host cannot read or change modes; see [ca.oculair.baken.ui.chat.session.chip]. */
    fun permissionMode(runtime: AppServerRuntimeScope?): Flow<ChatPermissionModeUiState?> =
        runtime?.let { modes.chip(it, transport.state) { transport.hostNodeId } } ?: flowOf(null)

    suspend fun setPermissionMode(runtime: AppServerRuntimeScope, mode: AppServerPermissionMode): Boolean =
        modes.supported && modes.set(runtime, mode)

    /** The answer for [toolCallId] was accepted: its card goes now. */
    fun resolve(toolCallId: String) = client.resolve(ca.oculair.baken.runtime.ToolCallId(toolCallId))
}

/**
 * letta-mobile-bzvro.40: one chat screen's view of a [ChatApprovalRelay] for [agentId]'s
 * conversations (outbox delivery and the mode chip); inert when the screen has no relay. Parked and
 * queued requests reach the screen through [ChatApprovalController.approvals] (letta-mobile-by4vm.93).
 */
internal class ChatApprovalBinding(private val relay: ChatApprovalRelay?, private val agentId: String) {
    /**
     * letta-mobile-bzvro.14: [entry] through the outbox (sent now, or queued while the link is down);
     * null when this screen has none, or its backend is not a channel transport (HTTP sends directly).
     */
    suspend fun deliver(entry: OutboxApproval, overChannel: Boolean): OutboxSubmitResult? =
        relay?.outbox?.takeIf { overChannel }?.submit(entry)

    /**
     * The chip for whichever conversation [conversationIds] names now, as the page's shared
     * [ChatPermissionModeSource]; a change goes to the conversation [current] names.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun permissionModes(scope: CoroutineScope, conversationIds: Flow<String?>, current: () -> String?) = object : ChatPermissionModeSource {
        override val permissionMode: Flow<ChatPermissionModeUiState?> =
            relay?.let { conversationIds.map(::runtimeOf).distinctUntilChanged().flatMapLatest(it::permissionMode) } ?: flowOf(null)

        override fun setPermissionMode(mode: AppServerPermissionMode) {
            val owner = relay ?: return
            val runtime = runtimeOf(current()) ?: return
            scope.launch { owner.setPermissionMode(runtime, mode) }
        }
    }

    private fun runtimeOf(conversationId: String?): AppServerRuntimeScope? {
        val conversation = conversationId?.takeIf { it.isNotBlank() } ?: return null
        return agentId.takeIf { it.isNotBlank() }?.let { AppServerRuntimeScope(it, conversation) }
    }
}

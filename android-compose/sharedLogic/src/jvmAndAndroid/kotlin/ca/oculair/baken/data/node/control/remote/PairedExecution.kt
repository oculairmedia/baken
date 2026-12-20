package ca.oculair.baken.data.node.control.remote

import ca.oculair.baken.data.node.reattach.ConversationHolder
import ca.oculair.baken.data.node.reattach.ConversationHolderSource
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.resolveConversationReadTarget
import ca.oculair.baken.data.pairing.confirmed.ConfirmedHostSession
import ca.oculair.baken.data.node.control.ExecutionPicker
import ca.oculair.baken.data.node.control.ExecutionPickerFactory
import ca.oculair.baken.data.node.control.ExecutionPickerSource
import ca.oculair.baken.data.node.control.confirmsHolder
import ca.oculair.baken.data.node.control.redirectedEpoch
import ca.oculair.baken.data.node.placement.AgentReplication
import ca.oculair.baken.data.node.placement.AgentReplicationSource
import ca.oculair.baken.data.node.placement.ReplicationIndicator
import ca.oculair.baken.data.transport.api.IChannelTransport
import ca.oculair.baken.data.transport.iroh.IrohChannelTransport
import ca.oculair.baken.data.transport.iroh.IrohConnectionHandle
import ca.oculair.baken.util.runCatchingCancellable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.shareIn

/**
 * Binds the picker and indicator to the same authenticated dial. [transports] supplies the selected remote transport
 * or null on the local runtime. A remote disconnect must not expose actions on an unrelated local core.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PairedExecution(
    scope: CoroutineScope,
    transports: Flow<IChannelTransport?>,
    localPickers: ExecutionPickerSource?,
    localReplication: AgentReplicationSource?,
    confirmations: ConfirmedHostSession? = null,
) {
    private val routes = transports.flatMapLatest { transport ->
        if (transport is IrohChannelTransport) {
            transport.readyHandle.map { handle -> handle?.let { PairedRoute(transport, it, confirmations) } }
        } else {
            flowOf(null)
        }.map { (transport == null) to it }
    }.shareIn(scope, SharingStarted.Lazily, replay = 1)

    /** Only the selected route creates a picker; no placement requests until the picker is observed. */
    val pickers = ExecutionPickerSource(routes.flatMapLatest { (local, route) ->
        if (local) localPickers?.factories ?: flowOf(null) else flowOf(route)
    })

    /** Remote placement confirms the holder but says nothing about a replica on this device. */
    val replication = AgentReplicationSource { agent ->
        routes.flatMapLatest { (local, route) ->
            if (local) localReplication?.of(agent) ?: flowOf(null) else route?.indicator(agent) ?: flowOf(null)
        }
    }
}

/** A dial's picker and indicator share move notifications only for the observed agent. */
internal class PairedRoute(
    private val transport: IrohChannelTransport,
    private val handle: IrohConnectionHandle,
    private val confirmations: ConfirmedHostSession? = null,
) : ExecutionPickerFactory, ConversationHolderSource {
    override fun holder(agentId: String, conversationId: String, scope: CoroutineScope): ConversationHolder? {
        val agent = AgentId(agentId)
        val conversation = ConversationId(conversationId)
        val receipts = confirmations ?: return null
        if (agent.value.isBlank() || conversation.value.isBlank()) return null
        val owner = resolveConversationReadTarget(conversation)?.second
        if (owner != null && owner != agent) return null
        return PairedConversation(scope, HolderOrigin(transport, handle, receipts, agent, conversation), update)
    }

    val update = MutableStateFlow<MoveUpdate?>(null)

    suspend fun host() = PairedHost.verify(transport, handle)

    override fun create(agent: AgentId, scope: CoroutineScope): ExecutionPicker {
        val actions = PairedActions(this, agent)
        return ExecutionPicker(agent, actions.input(), actions, scope)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun indicator(agent: AgentId): Flow<AgentReplication?> = update.mapLatest { event ->
        val move = event?.takeIf { it.agent == agent }
        if (move?.moving == true) return@mapLatest AgentReplication(ReplicationIndicator.Moving, null)
        runCatchingCancellable {
            val placement = host().placement(agent)
            val epoch = placement.placement?.epoch ?: return@runCatchingCancellable null
            check(placement.confirmsHolder(agent, epoch) || placement.redirectedEpoch(agent) == epoch)
            val name = move?.name?.takeIf { epoch.claimant == move.target.hex } ?: "Device ${epoch.claimant.take(8)}"
            AgentReplication(ReplicationIndicator.RemoteHolder, name)
        }.getOrNull()
    }
}

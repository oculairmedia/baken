package ca.oculair.baken.data.node.control.remote

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.IrohServerAddress
import ca.oculair.baken.data.node.attach.NodeSessionDialer
import ca.oculair.baken.data.node.carrier.NodeAddress
import ca.oculair.baken.data.node.pairedCarrier
import ca.oculair.baken.data.node.control.ControlEpoch
import ca.oculair.baken.data.node.control.redirectedEpoch
import ca.oculair.baken.data.pairing.confirmed.ConfirmedHost
import ca.oculair.baken.data.pairing.confirmed.ConfirmedHostSession
import ca.oculair.baken.data.transport.identity.TransportPeerId
import ca.oculair.baken.data.transport.iroh.DirectAppServerDialer
import ca.oculair.baken.data.transport.iroh.IrohChannelTransport
import ca.oculair.baken.data.transport.iroh.IrohConnectionHandle
import ca.oculair.baken.data.transport.iroh.IrohDiagnostics
import ca.oculair.baken.data.transport.iroh.attachedFeeds
import ca.oculair.baken.data.transport.iroh.IrohTurnSubmission
import ca.oculair.baken.runtime.TurnInput
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

internal class HolderOrigin(
    private val transport: IrohChannelTransport,
    val handle: IrohConnectionHandle,
    private val confirmations: ConfirmedHostSession,
    val agent: AgentId,
    private val conversation: ConversationId,
) {
    private val signer = handle.pairedEndpoint?.first?.let { TransportPeerId(IrohDiagnostics.endpointIdHex(it.id())) }
    private val source = transport.hostNodeId?.let(::TransportPeerId)
    val receipts = signer?.let(confirmations::observe) ?: kotlinx.coroutines.flow.flowOf(emptyMap())

    suspend fun redirect(): ControlEpoch? = PairedHost.verify(transport, handle).placement(agent).redirectedEpoch(agent)

    fun refused() = handle.refusedDraft.value?.takeIf { it.agentId == agent.value && it.conversationId == conversation.value }

    fun options(hosts: Map<TransportPeerId, ConfirmedHost>): List<ConfirmedHost> {
        val primary = hosts[source ?: return emptyList()] ?: return emptyList()
        return hosts.values.filter { current(primary, it) }
    }

    private fun current(primary: ConfirmedHost, destination: ConfirmedHost): Boolean =
        signer != null && confirmations.isCurrent(signer, primary, destination)

    /** Borrow the primary's signing endpoint, not its credentials. Never share the read-only sibling lease. */
    suspend fun attach(destination: ConfirmedHost, epoch: ControlEpoch, use: suspend (HolderTurn) -> Unit) {
        val primary = receipts.first().getValue(checkNotNull(source))
        check(current(primary, destination))
        val serverUrl = "iroh://${destination.dialAddress}"
        check(IrohServerAddress.parse(serverUrl).endpointIdHex == destination.nodeId.value)
        transport.withPairedEndpoint(primary.nodeId.value, agent.value) { endpoint, valid, _, _ ->
            check(handle.pairedEndpoint?.first === endpoint)
            fun live() = valid() && current(primary, destination)
            check(live())
            coroutineScope {
                val carrier = pairedCarrier(endpoint, this)
                val dialer = NodeSessionDialer(carrier, NodeAddress(destination.dialAddress), this)
                val once = AtomicBoolean()
                val secondary = IrohChannelTransport(this, directDialer = DirectAppServerDialer { config ->
                    check(live() && once.compareAndSet(false, true))
                    dialer.dial(config)
                })
                try {
                    secondary.connect(serverUrl, "", handle.config.deviceId, handle.config.clientVersion)
                    val candidate = checkNotNull(secondary.readyHandle.first())
                    check(candidate.isConnectionAlive && secondary.hostNodeId == destination.nodeId.value)
                    val turn = HolderTurn(secondary, candidate, epoch, ::live)
                    turn.verify()
                    transport.attachedFeeds.whileAttached(agent to conversation, secondary, stop = { record ->
                        turn.verify()
                        candidate.turnEngine?.let { engine ->
                            ca.oculair.baken.data.controller.AppServerRunControls(engine)
                                .stop(record.agentId, record.conversationId, record.serverRunId)
                        } ?: false
                    }) { use(turn) }
                } finally {
                    withContext(NonCancellable) { secondary.close() }
                }
            }
        }
    }

    internal inner class HolderTurn(
        private val secondary: IrohChannelTransport,
        private val candidate: IrohConnectionHandle,
        private val epoch: ControlEpoch,
        private val live: () -> Boolean,
    ) {
        suspend fun verify() {
            check(live())
            val from = PairedHost.verify(transport, handle)
            val to = PairedHost.verify(secondary, candidate)
            check(to.core.hex == epoch.claimant && from.core != to.core)
            check(from.session.verifiedHolder(agent, to.session, epoch, from.core.hex) === to.session)
            check(live())
        }

        suspend fun routeQueuedMessages(target: String, owner: CoroutineScope) {
            check(epoch.claimant == target && owner.isActive)
            verify()
            val release = transport.turnDispatcher.routeVerified(agent.value, conversation.value) {
                check(owner.isActive)
                verify()
                check(owner.isActive)
                candidate
            }
            owner.coroutineContext.job.invokeOnCompletion { release() }
        }

        suspend fun awaitLoss() = secondary.readyHandle.first { it !== candidate }

        suspend fun submit(text: String): Boolean {
            verify()
            val draft = refused()
            // Never forward unseen attachment bytes from the old host to a newly selected endpoint.
            val original = draft?.input?.takeIf { it.text == text && it.contentPartsJson == null }
            val input = original ?: TurnInput.UserMessage(UUID.randomUUID().toString(), text)
            val submission = IrohTurnSubmission(agent.value, conversation.value, input)
            val accepted = transport.turnDispatcher.attached(submission, candidate)
            if (accepted) handle.refusedDraft.compareAndSet(draft, null)
            return accepted
        }
    }
}

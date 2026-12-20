package ca.oculair.baken.data.node

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.HostId
import ca.oculair.baken.data.model.IrohServerAddress
import ca.oculair.baken.data.model.resolveConversationReadTarget
import ca.oculair.baken.data.node.attach.NodeSessionAppServerTransport
import ca.oculair.baken.data.node.carrier.NodeAddress
import ca.oculair.baken.data.node.carrier.NodeCarrier
import ca.oculair.baken.data.node.carrier.NodeCarrierException
import ca.oculair.baken.data.node.carrier.NodeCredential
import ca.oculair.baken.data.node.carrier.NodeOpenRequest
import ca.oculair.baken.data.node.carrier.NodeSession
import ca.oculair.baken.data.node.carrier.iroh.IrohNodeCarrier
import ca.oculair.baken.data.pairing.PairedHost
import ca.oculair.baken.data.transport.iroh.DEFAULT_READY_TIMEOUT
import ca.oculair.baken.data.transport.iroh.IrohChannelTransport
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject

/**
 * One explicit choice from the shell's paired hosts. Replace this object on every
 * selection or pairing change, even if a new pairing has the same endpoint id.
 */
internal class PairedSiblingSelection private constructor(
    val primary: HostId,
    val target: HostId,
    val agent: AgentId,
    val conversation: ConversationId,
    private val address: NodeAddress,
) {
    companion object {
        fun select(
            paired: Collection<PairedHost>,
            primary: HostId,
            target: HostId,
            agent: AgentId,
            conversation: ConversationId,
        ): PairedSiblingSelection? {
            val owner = resolveConversationReadTarget(conversation)?.second
            if (primary == target || agent.value.isBlank() || conversation.value.isBlank()) return null
            if (owner != null && owner != agent) {
                return null
            }
            val destination = paired.endpoint(target)
            if (destination == null || paired.endpoint(primary) == null) return null
            return PairedSiblingSelection(primary, target, agent, conversation, NodeAddress(destination.dialAddress))
        }

        private fun Collection<PairedHost>.endpoint(id: HostId): PairedHost? = try {
            singleOrNull { it.nodeId == id.value }?.takeIf { IrohServerAddress.parse(it.serverUrl).endpointIdHex == id.value }
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    internal suspend fun <T : Any> attach(
        selected: StateFlow<PairedSiblingSelection?>,
        primaryCurrent: () -> Boolean,
        carrier: (CoroutineScope) -> NodeCarrier,
        confirms: (JsonObject) -> Boolean,
        use: suspend CoroutineScope.(PairedSiblingLease) -> T?,
    ): T? {
        fun authorized() = selected.value === this && primaryCurrent()
        if (!authorized()) return null
        val revoked = AtomicBoolean()
        return try {
            coroutineScope {
                val lifetime = this
                fun revoke() {
                    revoked.set(true)
                    lifetime.cancel()
                }
                var opened: NodeSession? = null
                var lease: PairedSiblingLease? = null
                try {
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        selected.first { it !== this@PairedSiblingSelection }
                        revoke()
                    }
                    ensureActive()
                    // Keep the handoff inside the timeout so even a cancelled return closes its link.
                    val session = withTimeoutOrNull(DEFAULT_READY_TIMEOUT) {
                        if (authorized()) open(carrier(lifetime), lifetime)?.also { opened = it } else null
                    } ?: return@coroutineScope null
                    if (!authorized() || session.node.value != target.value) {
                        return@coroutineScope null
                    }
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        session.closure.first { it != null }
                        revoke()
                    }
                    val transport = NodeSessionAppServerTransport(session, lifetime, appToolRelay = null)
                    val access = PairedSiblingLease(this@PairedSiblingSelection, session.capabilities.host, transport, ::revoke) {
                        lifetime.isActive && session.closure.value == null && authorized()
                    }
                    lease = access
                    if (access.agreesWith(confirms)) use(access).takeIf { access.isCurrent() } else null
                } finally {
                    lease?.retire()
                    coroutineContext.cancelChildren()
                    withContext(NonCancellable) { opened?.close() }
                }
            }
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            if (!revoked.get()) throw cancelled
            null
        }
    }

    private suspend fun open(carrier: NodeCarrier, scope: CoroutineScope): NodeSession? = try {
        NodeSession.open(carrier, NodeOpenRequest(address, NodeCredential.CarrierIdentity), scope)
    } catch (_: NodeCarrierException) {
        null
    }
}

/**
 * Borrow the ready channel's endpoint for one bounded second session. The callback
 * owns its collectors. Leaving it, reselecting, losing either link or losing the
 * primary's original authorization ends the lease. No dial is retried here.
 * [confirms] must verify the typed placement and epoch for [PairedSiblingSelection.agent]
 * against the source and destination results, in that order, before [use] sees a feed.
 */
internal suspend fun <T : Any> IrohChannelTransport.withPairedSibling(
    selected: StateFlow<PairedSiblingSelection?>,
    confirms: (AgentId, JsonObject, JsonObject) -> Boolean,
    use: suspend CoroutineScope.(PairedSiblingLease) -> T?,
): T? {
    val choice = selected.value ?: return null
    return withPairedEndpoint(choice.primary.value, choice.agent.value) { endpoint, current, source, reaffirm ->
        choice.attach(
            selected,
            primaryCurrent = current,
            carrier = { scope -> pairedCarrier(endpoint, scope) },
            confirms = { destination -> confirms(choice.agent, source, destination) },
            use = { lease ->
                // Authentication and the candidate read can span a change of writer on the primary.
                if (lease.isCurrent() && reaffirm() && lease.isCurrent()) use(lease) else null
            },
        )
    }
}

/** The node composition owns carrier choice for a session borrowing the selected signing endpoint. */
internal fun pairedCarrier(endpoint: computer.iroh.Endpoint, scope: CoroutineScope): NodeCarrier = IrohNodeCarrier(endpoint, scope)

package ca.oculair.baken.data.node.core.enrollment

import ca.oculair.baken.data.controller.node.iroh.IrohPairingService
import ca.oculair.baken.data.controller.node.iroh.IrohPeerCapabilities
import ca.oculair.baken.data.controller.node.iroh.PairedPeer
import ca.oculair.baken.data.controller.node.iroh.PendingPairingInvite
import ca.oculair.baken.data.node.info.IrohEd25519Verifier
import ca.oculair.baken.data.node.info.NodeCoreBinding
import ca.oculair.baken.data.node.info.NodeCoreBindingVerifier
import ca.oculair.baken.data.node.info.NodeInfo
import ca.oculair.baken.data.node.membership.EnrollmentResult
import ca.oculair.baken.data.node.membership.EnrollmentSession
import ca.oculair.baken.data.node.membership.MemberRole
import ca.oculair.baken.data.node.membership.PairingEnrollment
import ca.oculair.baken.data.transport.identity.TransportPeerId
import ca.oculair.baken.data.transport.iroh.IrohDiagnostics
import computer.iroh.Connection
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException

/** The owner must approve both grants. Neither follows from merely scanning a pair link. */
internal data class DesktopOffer(
    val role: MemberRole = MemberRole.DESKTOP,
    val capabilities: Set<String> = DesktopAuthority.DESKTOP_CAPABILITIES,
    val transport: Set<String> = setOf(IrohPeerCapabilities.ADMIN_FULL),
)

/** Exclusive matched launcher only. No registration on the general pairing or browser paths. */
internal class DesktopEnrollment(
    internal val pairing: IrohPairingService,
    private val slot: DesktopSlot,
    private val authority: DesktopAuthority,
    private val participating: () -> Boolean,
    scope: CoroutineScope,
    private val onRetired: () -> Unit = {},
    withdraw: () -> Unit,
) : AutoCloseable {
    private val revoked: (String) -> Unit = ::retire
    private val verifier = NodeCoreBindingVerifier(IrohEd25519Verifier)
    private val route = DesktopRoute(scope, withdraw)
    @Volatile private var closed = false
    private val retirementNotified = AtomicBoolean()

    init {
        pairing.addRevocationListener(revoked)
    }

    suspend fun invite(confirm: (DesktopOffer) -> Boolean): IrohPairingService.PairingInvite? {
        val offer = DesktopOffer()
        if (!enabled()) return null
        if (!withContext(Dispatchers.IO) { authority.verify() }) return null
        if (!confirm(offer)) return null
        return withContext(Dispatchers.IO) {
            lateinit var invite: IrohPairingService.PairingInvite
            slot.create {
                check(enabled() && authority.available())
                invite = pairing.createInvite(IrohPairingService.InviteRequest(offer.role.label, capabilities = offer.transport))
                DesktopReceipt(invite.id.value, authority.genesis.opId, offer.role.name)
            }
            invite
        }
    }

    /** Only a winning redemption receives consent; AlreadyPaired must not acquire this invitation. */
    fun redeem(connection: Connection, secret: String): Boolean {
        val peer = connection.endpoint()
        val redeemed = slot.redeem consume@{ receipt, record ->
            if (!canRedeem(receipt, secret) || !connection.live()) return@consume false
            val hash = PendingPairingInvite.secretHash(secret)
            pairing.redeemRecordingWinner(hash, peer, record = record) is IrohPairingService.RedeemResult.Paired
        }
        return redeemed && authorized(slot.load())
    }

    private fun canRedeem(receipt: DesktopReceipt, secret: String) = enabled() && authority.available() &&
        receipt.endpoint == null && receipt.genesis == authority.genesis.opId &&
        receipt.inviteId == PendingPairingInvite.idFor(secret).value

    suspend fun resume(connection: Connection, proof: NodeCoreBinding): EnrollmentResult = withContext(Dispatchers.IO) {
        if (!enabled()) return@withContext EnrollmentResult.DISABLED
        val endpoint = connection.endpoint()
        val (receipt, peer) = reconcile(endpoint) ?: return@withContext EnrollmentResult.RESTRICTED
        val session = EnrollmentSession(
            endpoint, NodeInfo(coreBinding = proof), version = 1, native = true, participating = enabled(),
            unrestricted = authorized(receipt, peer) && connection.live(), agentScoped = peer?.agentIds != null,
        )
        val port = DesktopAdmission(slot, authority, { authorized(it) && connection.live() }) {
            route.activate(connection, it)
        }
        val result = PairingEnrollment(verifier, port).resume(session, receipt.consent())
        if (port.pinConflict) EnrollmentResult.CONFLICT else result
    }

    /** Recheck on handoff to the managed worker, and again before dialing its core address. */
    fun permits(core: String): Boolean {
        return withLivePair(core) { true } == true
    }

    /** An epoch is an in-memory route identity, not a reconnectable receipt. */
    fun <T : Any> withLivePair(core: String, use: (LiveDesktopPair) -> T): T? {
        var result: T? = null
        reconcile { receipt, _ ->
            // Pairing revocation edits the private inventory before notifying the slot.
            slot.withInventory {
                result = route.withCurrent(core, receipt, authorized(receipt)) { epoch ->
                    val bootstrap = bootstrapText(authority.genesis, checkNotNull(receipt.add))
                    use(LiveDesktopPair(epoch, authority.owner, core, slot.bootstrap, bootstrap))
                }
            }
        }
        return result
    }

    private fun enabled() = !closed && participating()

    private fun authorized(receipt: DesktopReceipt, peer: PairedPeer? = readInventory { receipt.endpoint?.let(pairing::peer) }): Boolean {
        if (!enabled() || receipt.retired) return false
        if (receipt.genesis != authority.genesis.opId || peer == null) return false
        return peer.pairedAtMs == receipt.pairedAt && peer.agentIds == null && IrohPeerCapabilities.ADMIN_FULL in peer.capabilities
    }

    /** Use activation's lock order (slot then route). Only the pinned endpoint can drive recovery. */
    private fun reconcile(
        caller: TransportPeerId? = null,
        inspect: (DesktopReceipt, PairedPeer) -> Unit = { _, _ -> },
    ): Pair<DesktopReceipt, PairedPeer>? {
        var snapshot: Pair<DesktopReceipt, PairedPeer>? = null
        val receipt = slot.update { stored ->
            val endpoint = stored.endpoint ?: return@update stored
            if (caller != null && endpoint != caller.value) return@update stored
            if (stored.retired) {
                route.clear(endpoint)
                return@update stored
            }
            val observation = readInventory {
                val peer = pairing.peer(endpoint)
                peer to (peer == null && slot.confirmsRemoval(endpoint))
            }
            val peer = observation?.first
            if (peer == null) {
                route.clear(endpoint)
                val removed = observation?.second == true && stored.genesis == authority.genesis.opId
                return@update if (removed) stored.copy(retired = true) else stored
            }
            snapshot = stored to peer
            inspect(stored, peer)
            stored
        }
        if (receipt.retired && (caller == null || caller.value == receipt.endpoint)) notifyRetirement(receipt)
        return snapshot
    }

    private fun retire(endpoint: String) {
        val receipt = try {
            slot.update { if (it.endpoint == endpoint) it.copy(retired = true) else it }
        } finally {
            route.clear(endpoint)
        }
        if (receipt.endpoint == endpoint) notifyRetirement(receipt)
    }

    private fun notifyRetirement(receipt: DesktopReceipt) {
        if (retirementNotified.compareAndSet(false, true)) onRetired()
        if (receipt.revoke == null) finishRetirement()
    }

    /** A retired add without a revoke is durable pending work, even after transport removal. */
    private fun finishRetirement() = slot.update { receipt ->
        if (!receipt.retired || receipt.genesis != authority.genesis.opId) return@update receipt
        if (receipt.add != null && receipt.revoke == null) {
            receipt.copy(revoke = authority.revoke(receipt))
        } else receipt
    }

    override fun close() {
        closed = true
        pairing.removeRevocationListener(revoked)
        route.close()
    }
}

private fun Connection.endpoint() = remoteId().use { TransportPeerId(IrohDiagnostics.endpointIdHex(it)) }

/** An unreadable inventory denies use, but cannot establish that a pairing was revoked. */
private inline fun <T> readInventory(read: () -> T): T? = try {
    read()
} catch (_: IOException) {
    null
} catch (_: SerializationException) {
    null
}

internal data class LiveDesktopPair(
    val epoch: DesktopSessionEpoch,
    val host: String,
    val desktop: String,
    val bootstrap: Path,
    val bytes: String,
)

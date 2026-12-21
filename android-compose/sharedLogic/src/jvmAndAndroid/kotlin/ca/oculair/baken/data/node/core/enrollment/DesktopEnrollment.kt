package ca.oculair.baken.data.node.core.enrollment

import ca.oculair.baken.data.controller.node.iroh.IrohPairingService
import ca.oculair.baken.data.controller.node.iroh.IrohPeerCapabilities
import ca.oculair.baken.data.controller.node.iroh.PendingPairingInvite
import ca.oculair.baken.data.node.info.IrohEd25519Verifier
import ca.oculair.baken.data.node.info.NodeCoreBinding
import ca.oculair.baken.data.node.info.NodeCoreBindingVerifier
import ca.oculair.baken.data.node.info.NodeInfo
import ca.oculair.baken.data.node.membership.EnrollmentRecord
import ca.oculair.baken.data.node.membership.EnrollmentResult
import ca.oculair.baken.data.node.membership.EnrollmentSession
import ca.oculair.baken.data.node.membership.MemberRole
import ca.oculair.baken.data.node.membership.PairingEnrollment
import ca.oculair.baken.data.transport.identity.TransportPeerId
import ca.oculair.baken.data.transport.iroh.IrohDiagnostics
import computer.iroh.Connection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The owner must approve both grants. Neither follows from merely scanning a pair link. */
internal data class DesktopOffer(
    val role: MemberRole = MemberRole.DESKTOP,
    val capabilities: Set<String> = DesktopAuthority.DESKTOP_CAPABILITIES,
    val transport: Set<String> = setOf(IrohPeerCapabilities.ADMIN_FULL),
)

/** Exclusive matched launcher only. No registration on the general pairing or browser paths. */
internal class DesktopEnrollment(
    private val pairing: IrohPairingService,
    private val slot: DesktopSlot,
    private val authority: DesktopAuthority,
    private val participating: () -> Boolean,
    private val withdraw: () -> Unit,
) : AutoCloseable {
    private val revoked: (String) -> Unit = ::retire
    private val verifier = NodeCoreBindingVerifier(IrohEd25519Verifier)
    @Volatile private var active: EnrollmentRecord? = null
    @Volatile private var closed = false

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
        var redeemed = false
        val result = slot.update { receipt ->
            if (!canRedeem(receipt, secret) || connection.closeReason() != null) return@update receipt
            val paired = pairing.redeem(secret, peer.value) as? IrohPairingService.RedeemResult.Paired ?: return@update receipt
            redeemed = true
            receipt.redeemed(paired.peer)
        }
        return redeemed && authorized(result) && result.endpoint == peer.value
    }

    private fun canRedeem(receipt: DesktopReceipt, secret: String) = enabled() && authority.available() &&
        receipt.endpoint == null && receipt.genesis == authority.genesis.opId &&
        receipt.inviteId == PendingPairingInvite.idFor(secret).value

    suspend fun resume(connection: Connection, proof: NodeCoreBinding): EnrollmentResult = withContext(Dispatchers.IO) {
        if (!enabled()) return@withContext EnrollmentResult.DISABLED
        val receipt = slot.load()
        val endpoint = connection.endpoint()
        val peer = pairing.peer(endpoint.value)
        val session = EnrollmentSession(
            endpoint, NodeInfo(coreBinding = proof), version = 1, native = true, participating = enabled(),
            unrestricted = authorized(receipt) && connection.closeReason() == null, agentScoped = peer?.agentIds != null,
        )
        val port = DesktopAdmission(slot, authority, { authorized(it) && connection.closeReason() == null }) { active = it }
        PairingEnrollment(verifier, port).resume(session, receipt.consent())
    }

    /** Recheck on handoff to the managed worker, and again before dialing its core address. */
    fun permits(core: String): Boolean {
        val record = active ?: return false
        val receipt = slot.load()
        return record.key.core.hex == core && record == receipt.record() && authorized(receipt)
    }

    private fun enabled() = !closed && participating()

    private fun authorized(receipt: DesktopReceipt): Boolean {
        if (!enabled() || receipt.retired) return false
        if (receipt.genesis != authority.genesis.opId) return false
        val peer = receipt.endpoint?.let(pairing::peer) ?: return false
        return peer.pairedAtMs == receipt.pairedAt && peer.agentIds == null && IrohPeerCapabilities.ADMIN_FULL in peer.capabilities
    }

    private fun retire(endpoint: String) {
        if (slot.load().endpoint != endpoint) return
        try {
            slot.update { it.copy(retired = true) }
        } finally {
            clearRoute()
        }
        slot.update { it.copy(revoke = it.revoke ?: authority.revoke(it)) }
    }

    @Synchronized
    private fun clearRoute() {
        if (active != null) {
            active = null
            withdraw()
        }
    }

    override fun close() {
        closed = true
        pairing.removeRevocationListener(revoked)
        clearRoute()
    }
}

private fun Connection.endpoint() = remoteId().use { TransportPeerId(IrohDiagnostics.endpointIdHex(it)) }

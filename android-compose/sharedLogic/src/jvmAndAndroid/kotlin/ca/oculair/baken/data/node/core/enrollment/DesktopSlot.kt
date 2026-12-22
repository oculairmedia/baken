package ca.oculair.baken.data.node.core.enrollment

import ca.oculair.baken.core.ffi.SignedMembershipOp
import ca.oculair.baken.data.controller.node.iroh.AtomicJsonFile
import ca.oculair.baken.data.controller.node.iroh.FilePairedPeerStore
import ca.oculair.baken.data.controller.node.iroh.PairedPeer
import ca.oculair.baken.data.node.core.CoreNodeId
import ca.oculair.baken.data.node.membership.AdmissionKey
import ca.oculair.baken.data.node.membership.EnrollmentConsent
import ca.oculair.baken.data.node.membership.EnrollmentRecord
import ca.oculair.baken.data.node.membership.MemberRole
import ca.oculair.baken.data.node.membership.MemberState
import ca.oculair.baken.data.transport.identity.TransportPeerId
import java.io.File
import java.nio.file.Files
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Private launcher state. No credential, route or cached authorization is serialized. */
@Serializable
internal data class DesktopReceipt(
    val inviteId: String,
    val genesis: String,
    val role: String,
    val endpoint: String? = null,
    val pairedAt: Long? = null,
    val core: String? = null,
    val add: DesktopEnvelope? = null,
    val committed: Boolean = false,
    val retired: Boolean = false,
    val revoke: DesktopEnvelope? = null,
) {
    fun redeemed(peer: PairedPeer) = copy(endpoint = peer.nodeId, pairedAt = peer.pairedAtMs)

    fun consent() = endpoint?.let { EnrollmentConsent(genesis, TransportPeerId(it), MemberRole.valueOf(role)) }

    fun record(): EnrollmentRecord? {
        if (!committed) return null
        val key = AdmissionKey(checkNotNull(consent()), CoreNodeId(checkNotNull(core)))
        return EnrollmentRecord(key, checkNotNull(add).id, if (retired) MemberState.REVOKED else MemberState.ACTIVE)
    }
}

@Serializable
internal data class DesktopEnvelope(val id: String, val hex: String) {
    constructor(op: SignedMembershipOp) : this(op.opId, op.envelope.toHexString())
}

/** One exclusive slot, including during signer calls. Never recreate missing state on resume. */
internal class DesktopSlot(directory: File) {
    private val path = directory.resolve("receipt.json").toPath()
    private val peers = directory.resolve("peers.json").toPath()
    val bootstrap = directory.resolve("membership").toPath()

    fun create(issue: () -> DesktopReceipt) = AtomicJsonFile.withProcessLock(path) {
        check(Files.notExists(path) && Files.notExists(bootstrap))
        write(issue())
    }

    fun load(): DesktopReceipt {
        require(Files.size(path) in 1..MAX_RECEIPT_BYTES)
        val receipt = Json.decodeFromString<DesktopReceipt>(checkNotNull(AtomicJsonFile.readOrNull(path)))
        require(receipt.role == MemberRole.DESKTOP.name)
        return receipt
    }

    /** The transport may publish its grant only after this exact winner is durable. */
    fun redeem(consume: (DesktopReceipt, (PairedPeer) -> Unit) -> Boolean): Boolean = AtomicJsonFile.withProcessLock(path) {
        val receipt = load()
        consume(receipt) { winner -> write(receipt.redeemed(winner)) }
    }

    fun update(change: (DesktopReceipt) -> DesktopReceipt): DesktopReceipt = AtomicJsonFile.withProcessLock(path) {
        val before = load()
        val after = change(before)
        if (before != after) write(after)
        after
    }

    fun <T> withInventory(use: () -> T): T = AtomicJsonFile.withProcessLock(peers, use)

    /** The exclusive launcher's file store returns null for missing or blank storage too. Only a
     * readable inventory with the selected endpoint absent confirms removal after a lost callback. */
    fun confirmsRemoval(endpoint: String): Boolean = AtomicJsonFile.withProcessLock(peers) {
        AtomicJsonFile.readOrNull(peers) != null && FilePairedPeerStore(peers).get(endpoint) == null
    }

    fun publish(genesis: SignedMembershipOp, add: DesktopEnvelope) {
        val text = bootstrapText(genesis, add)
        if (Files.notExists(bootstrap)) {
            AtomicJsonFile.write(bootstrap, text, requireAtomic = true)
        } else {
            require(Files.size(bootstrap) == text.length.toLong() && AtomicJsonFile.readOrNull(bootstrap) == text)
        }
    }

    private fun write(receipt: DesktopReceipt) = AtomicJsonFile.write(path, Json.encodeToString(receipt), requireAtomic = true)

    private companion object {
        const val MAX_RECEIPT_BYTES = 256L * 1024
    }
}

internal fun bootstrapText(genesis: SignedMembershipOp, add: DesktopEnvelope) =
    listOf(genesis.opId, genesis.envelope.toHexString(), add.hex).joinToString("\n")

package ca.oculair.baken.data.node.core.enrollment

import ca.oculair.baken.core.ffi.AddMemberRequest
import ca.oculair.baken.core.ffi.MemberPreset
import ca.oculair.baken.core.ffi.MemberStatus
import ca.oculair.baken.core.ffi.NodeClass
import ca.oculair.baken.core.ffi.NodeOptions
import ca.oculair.baken.core.ffi.RevokeRequest
import ca.oculair.baken.core.ffi.SignedMembershipOp
import ca.oculair.baken.core.ffi.nodeIdOfSecretKey
import ca.oculair.baken.core.ffi.signAddMemberOp
import ca.oculair.baken.core.ffi.signRevoke
import ca.oculair.baken.data.controller.node.iroh.FixedIrohSecretKeyStore
import ca.oculair.baken.data.node.core.CoreMembershipBootstrap
import ca.oculair.baken.data.node.info.NodeCoreBinding
import ca.oculair.baken.data.node.membership.MemberRole
import ca.oculair.baken.data.transport.identity.TransportPeerId
import computer.iroh.SecretKey

/** Joiner side only. Bind to this device's own shell key, never an endpoint supplied by the inviter. */
internal fun preStartBinding(shell: ByteArray, core: ByteArray): NodeCoreBinding {
    val endpoint = TransportPeerId(nodeIdOfSecretKey(shell))
    val binding = NodeCoreBinding(nodeIdOfSecretKey(core), "")
    require(binding.coreNodeId != endpoint.value)
    val message = requireNotNull(binding.message(endpoint))
    return SecretKey.fromBytes(core).use { key ->
        key.sign(message).use { binding.copy(signature = it.toBytes().toHexString()) }
    }
}

/** PE-4: one designated signer and a direct child of its genesis, not a general membership log. */
internal class DesktopAuthority(
    val genesis: SignedMembershipOp,
    private val owner: String,
    private val signingKey: () -> ByteArray?,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    fun available() = key() != null

    private fun key() = signingKey()?.takeIf { nodeIdOfSecretKey(it) == owner }

    fun add(core: String): DesktopEnvelope? = key()?.let { signer ->
        require(core != owner)
        val request = AddMemberRequest(
            genesis.opId, listOf(genesis.opId), core, MemberPreset.DesktopNode, MemberRole.DESKTOP.label, clock().toULong(),
        )
        DesktopEnvelope(signAddMemberOp(signer, request))
    }

    fun revoke(slot: DesktopReceipt): DesktopEnvelope? = key()?.let { signer ->
        val add = slot.add ?: return null
        val request = RevokeRequest(genesis.opId, listOf(add.id), checkNotNull(slot.core), null, clock().toULong())
        DesktopEnvelope(signRevoke(signer, request))
    }

    /** Rust checks every envelope in an isolated store. A stale or unrelated signed op is not our admission. */
    suspend fun verify(slot: DesktopReceipt? = null): Boolean {
        val signer = key() ?: return false
        val chain = listOfNotNull(slot?.add, slot?.revoke)
        require(genesis.envelope.size + chain.sumOf { it.hex.length / 2 } <= MAX_CHAIN_BYTES)
        val options = NodeOptions(
            backendDir = "", dataDir = "", `class` = NodeClass.ALWAYS_ON, appVersion = "enrollment",
            workerThreads = 1u, constellation = genesis.opId, tickMs = 1_000uL, watchDebounceMs = 250uL,
            membershipOps = listOf(genesis.envelope) + chain.map { it.hex.hexToByteArray() }, bindings = null,
        )
        val verifier = CoreMembershipBootstrap(options, FixedIrohSecretKeyStore(signer))
        val view = verifier.verifyBootstrap(owner).second
        val admin = view.members.single { it.nodeId == owner }
        require("admin.full" in admin.capabilities && view.heads.single() == (chain.lastOrNull()?.id ?: genesis.opId))
        if (slot == null) return view.members.size == 1
        val member = view.members.single { it.nodeId == slot.core }
        return when {
            slot.revoke != null -> member.status == MemberStatus.REVOKED
            else -> member.status == MemberStatus.ACTIVE && member.capabilities.toSet() == DESKTOP_CAPABILITIES
        }
    }

    companion object {
        private const val MAX_CHAIN_BYTES = 256 * 1024
        val DESKTOP_CAPABILITIES = setOf(
            "ui", "catalog", "catalog.write", "approve", "store", "node.replicate", "node.execute", "node.takeover",
        )
    }
}

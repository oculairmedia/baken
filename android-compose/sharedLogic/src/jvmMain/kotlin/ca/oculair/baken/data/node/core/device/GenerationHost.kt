package ca.oculair.baken.data.node.core.device

import ca.oculair.baken.core.ffi.RevokeRequest
import ca.oculair.baken.core.ffi.SignedMembershipOp
import ca.oculair.baken.core.ffi.nodeIdOfSecretKey
import ca.oculair.baken.core.ffi.signDeviceAdd
import ca.oculair.baken.core.ffi.signRevoke
import ca.oculair.baken.core.ffi.verifyDeviceChain
import ca.oculair.baken.data.node.info.IrohEd25519Verifier
import ca.oculair.baken.data.node.info.NodeCoreBinding
import ca.oculair.baken.data.transport.identity.TransportPeerId
import java.io.File
import java.security.MessageDigest
import kotlinx.serialization.json.Json

/** Open once under exclusive managed-root ownership. Publish must CAS the live native head. */
internal class GenerationHost(
    root: File,
    private val owner: DevicePins,
    genesis: SignedMembershipOp,
    private val signer: () -> ByteArray?,
    private val clock: () -> Long,
    private val liveHead: () -> String?,
    private val publish: (String, SignedMembershipOp) -> Unit,
) : DeviceJoinHost {
    internal val file = root.resolve("device-slot")
    private val id = genesis.opId
    internal val initial = DeviceJournal(owner, "$id\n${genesis.envelope.toHexString()}", id)
    private var invite: String? = null

    /** Only caller-verified PE-4 inventory supplies the old shell: membership signs its core, not shell. */
    @Synchronized
    fun importLegacy(peer: DevicePins, add: SignedMembershipOp): Long {
        peer.checkAgainst(owner)
        demand(snapshot() == initial && liveHead() == add.opId)
        val bytes = listOf(initial.chain.substringAfter('\n').hexToByteArray(), add.envelope)
        val verified = runCatching { verifyDeviceChain(id, owner.core, peer.core, false, true, bytes) }
            .getOrElse { throw JoinDenied("INVALID_CHAIN") }
        demand(verified == add.opId, "INVALID_CHAIN")
        val legacy = initial.copy(
            generation = 1, phase = "LEGACY", peer = peer, head = verified,
            chain = "${initial.chain}\n${add.envelope.toHexString()}",
        )
        change(initial, legacy)
        return legacy.generation
    }

    @Synchronized
    override fun offer(peer: DevicePins, approved: Boolean, rights: Set<String>): Long {
        demand(approved, "CONSENT_REQUIRED")
        demand(rights == deviceRights, "RESTRICTED")
        peer.checkAgainst(owner)
        val old = snapshot()
        demand(peer.shell !in old.retired && peer.core !in old.retired, "RETIRED")
        val abandoned = old.phase == "OFFERED" && (invite == null || clock() - old.issued >= 300_000L)
        demand(old.phase in setOf("EMPTY", "RETIRED") || abandoned, "SLOT_OCCUPIED")
        demand(liveHead() == old.head)
        // Reserve a revoke as well as the next add; never strand an active final member.
        demand(old.chain.count { it == '\n' } + 2 <= 64, "HISTORY_FULL")
        val next = old.copy(
            phase = "OFFERED", peer = peer, generation = Math.addExact(old.generation, 1L),
            issued = clock(), consumed = null, previous = null,
        )
        invite = null
        change(old, next)
        invite = randomKey().toHexString()
        return next.generation
    }

    @Synchronized
    override fun secret(generation: Long, authenticatedShell: String): String {
        val state = snapshot()
        state.checkPeer(generation, authenticatedShell)
        demand(state.phase == "OFFERED", "REPLAY")
        demand(clock() - state.issued in 0L until 300_000L, "EXPIRED")
        return invite ?: throw JoinDenied("EXPIRED")
    }

    @Synchronized
    override fun invalidateOffer(generation: Long, authenticatedShell: String) {
        val state = snapshot()
        if (state.generation == generation && state.phase == "OFFERED" && state.peer?.shell == authenticatedShell) {
            invite = null
        }
    }

    @Synchronized
    override fun redeem(generation: Long, authenticatedShell: String, secret: String) {
        val expected = secret(generation, authenticatedShell).encodeToByteArray()
        demand(MessageDigest.isEqual(expected, secret.encodeToByteArray()))
        val state = snapshot()
        val now = clock()
        demand(now - state.issued in 0L until 300_000L, "EXPIRED")
        change(state, state.copy(phase = "PAIRED", consumed = now))
        invite = null
    }

    @Synchronized
    override fun resumeGeneration(authenticatedShell: String): Long {
        val state = snapshot()
        state.checkPeer(state.generation, authenticatedShell)
        demand(state.consumed != null)
        return state.generation
    }

    @Synchronized
    override fun pin(generation: Long, authenticatedShell: String, binding: NodeCoreBinding, rights: Set<String>) {
        demand(rights == deviceRights, "RESTRICTED")
        val state = snapshot()
        state.checkPeer(generation, authenticatedShell)
        demand(state.consumed != null && binding.coreNodeId == state.peer?.core)
        val message = binding.message(TransportPeerId(authenticatedShell)) ?: throw JoinDenied("INVALID_PROOF")
        val signature = NodeCoreBinding.signatureBytes(binding.signature) ?: throw JoinDenied("INVALID_PROOF")
        demand(IrohEd25519Verifier.verify(binding.coreNodeId.hexToByteArray(), message, signature), "INVALID_PROOF")
        if (state.phase == "PAIRED") change(state, state.copy(phase = "PINNED"))
    }

    private fun DeviceJournal.append(op: SignedMembershipOp, revoke: Boolean) {
        demand(liveHead() == head)
        val next = copy(
            phase = if (revoke) "REVOKE" else "ADDED", previous = head,
            head = op.opId, chain = "$chain\n${op.envelope.toHexString()}",
        )
        next.verify(revoke)
        change(this, next)
    }

    @Synchronized
    override fun ensureAdd(generation: Long) {
        val state = snapshot()
        demand(state.generation == generation)
        if (state.phase in setOf("ADDED", "COMMITTED")) return
        demand(state.phase == "PINNED")
        val key = signer()?.takeIf { nodeIdOfSecretKey(it) == owner.core } ?: throw JoinDenied("PENDING")
        state.append(signDeviceAdd(key, id, state.head, checkNotNull(state.peer).core, clock().toULong()), false)
    }

    private fun DeviceJournal.publishOnce(revoke: Boolean): Boolean {
        verify(revoke)
        val parent = checkNotNull(previous)
        if (liveHead() == parent) publish(parent, SignedMembershipOp(head, chain.substringAfterLast('\n').hexToByteArray()))
        return liveHead() == head
    }

    @Synchronized
    override fun commit(generation: Long): String {
        val state = snapshot()
        demand(state.generation == generation && state.phase in setOf("ADDED", "COMMITTED"))
        demand(state.publishOnce(false), "PENDING")
        if (state.phase == "ADDED") change(state, state.copy(phase = "COMMITTED"))
        return state.chain
    }

    @Synchronized
    override fun received(generation: Long, authenticatedShell: String, rights: Set<String>) {
        val state = snapshot()
        state.checkPeer(generation, authenticatedShell)
        demand(rights == deviceRights, "RESTRICTED")
        demand(state.phase == "COMMITTED" && liveHead() == state.head, "ROUTE_DENIED")
        state.verify(false)
    }

    /** Caller holds placement exclusion through publication. Unknown and lost holders are never clear. */
    @Synchronized
    fun leave(generation: Long, confirmed: Boolean, clear: () -> Boolean): String {
        if (!confirmed) return "CONSENT_REQUIRED"
        val state = snapshot()
        demand(state.generation == generation)
        if (state.phase == "RETIRED" || state.phase == "DRAINING" && !clear()) {
            return if (state.phase == "RETIRED") "RETIRED" else "DRAIN_REQUIRED"
        }
        when (state.phase) {
            "OFFERED", "PAIRED", "PINNED" -> change(state, state.tombstone("RETIRED"))
            "ADDED" -> change(state, state.tombstone("CANCEL_ADD"))
            "LEGACY", "COMMITTED" -> change(state, state.copy(phase = "DRAINING"))
            "DRAINING" -> change(state, state.tombstone("RETIRING"))
            "CANCEL_ADD", "RETIRING", "REVOKE" -> if (!finishRevoke(state)) return "REVOKE_PENDING"
            else -> throw JoinDenied("CONFLICT")
        }
        return leave(generation, confirmed, clear)
    }

    private fun finishRevoke(state: DeviceJournal): Boolean {
        when (state.phase) {
            "CANCEL_ADD" -> {
                if (!state.publishOnce(false)) return false
                change(state, state.copy(phase = "DRAINING"))
            }
            "RETIRING" -> {
                val key = signer()?.takeIf { nodeIdOfSecretKey(it) == owner.core } ?: return false
                val request = RevokeRequest(id, listOf(state.head), checkNotNull(state.peer).core, null, clock().toULong())
                state.append(signRevoke(key, request), true)
            }
            "REVOKE" -> {
                if (!state.publishOnce(true)) return false
                change(state, state.copy(phase = "RETIRED"))
            }
        }
        return true
    }
}

internal fun GenerationHost.snapshot(): DeviceJournal {
    if (!file.exists()) return initial
    val saved = Json.decodeFromString<DeviceJournal>(file.readText())
    demand(saved.owner == initial.owner && (saved.chain == initial.chain || saved.chain.startsWith(initial.chain + "\n")))
    return saved
}

internal fun GenerationHost.recovery() = when (snapshot().phase) {
    "DRAINING" -> "continueDrain"
    "CANCEL_ADD", "RETIRING" -> "finishRevoke"
    "REVOKE", "RETIRED" -> "reuseRevoke"
    "ADDED", "COMMITTED" -> "reuseAdd"
    "PAIRED", "PINNED" -> "resumePins"
    else -> "cancelAndReconfirm"
}

private fun DeviceJournal.checkPeer(generation: Long, shell: String) {
    demand(shell !in retired, "RETIRED")
    demand(this.generation == generation && peer?.shell == shell)
    demand(phase !in setOf("DRAINING", "RETIRING", "REVOKE", "RETIRED"), "ROUTE_DENIED")
}

private fun GenerationHost.change(before: DeviceJournal, next: DeviceJournal) {
    demand(snapshot() == before)
    next.save(file)
}

private fun DeviceJournal.tombstone(next: String): DeviceJournal {
    val pins = checkNotNull(peer)
    return copy(phase = next, retired = retired + pins.shell + pins.core)
}

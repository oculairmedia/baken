package ca.oculair.baken.data.node.membership

import ca.oculair.baken.data.node.core.CoreNodeId
import ca.oculair.baken.data.node.core.CoreNodeHandle
import ca.oculair.baken.data.node.core.parsePeerAddress
import ca.oculair.baken.data.node.core.toShareText

import ca.oculair.baken.core.ffi.AddMemberRequest
import ca.oculair.baken.core.ffi.CatalogHolding
import ca.oculair.baken.core.ffi.CoreException
import ca.oculair.baken.core.ffi.MemberPreset
import ca.oculair.baken.core.ffi.MemberStatus
import ca.oculair.baken.core.ffi.MembershipView
import ca.oculair.baken.core.ffi.PeerPresence
import ca.oculair.baken.core.ffi.RevokeRequest
import ca.oculair.baken.core.ffi.SignedMembershipOp
import ca.oculair.baken.core.ffi.nodeIdOfSecretKey
import ca.oculair.baken.core.ffi.signAddMemberOp
import ca.oculair.baken.core.ffi.signRevoke
import ca.oculair.baken.data.controller.node.iroh.IrohSecretKeyStore
import java.io.IOException
import kotlin.time.Instant
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onStart

/**
 * [ConstellationMembership] over a running core [node]: the roster is the core's membership view
 * with each member's presence from the core's presence view (two streams, whatever the roster's
 * size; presence-v1 PR-8), the invite is the node's own address, and admit and revoke sign their op with the node's key from
 * [keys] (which must be the key the node runs with) over the node's current heads, then hand it to
 * the node. The core evaluates each op; one it does not apply (this node is no admin, the last
 * admin's revoke) changes nothing, and the call fails `CoreException.Refused`.
 */
internal class CoreConstellationMembership(
    private val node: CoreNodeHandle,
    private val keys: IrohSecretKeyStore,
    private val nowMs: () -> Long = System::currentTimeMillis,
) : ConstellationMembership {
    override val roster: Flow<ConstellationRoster> = node.rosterViews()

    override suspend fun invite(): Result<ConstellationInvite> = attempt {
        val address = node.address()
        ConstellationInvite(CoreNodeId(address.nodeId), address.toShareText(), node.membership().constellation)
    }

    override fun readJoiner(text: String): CoreNodeId? {
        val trimmed = text.trim()
        if (NODE_ID.matches(trimmed)) return CoreNodeId(trimmed.lowercase())
        if (!trimmed.startsWith(ADDRESS_PREFIX)) return null
        return try {
            CoreNodeId(parsePeerAddress(trimmed).nodeId)
        } catch (expected: CoreException) {
            null
        }
    }

    override suspend fun admit(joiner: CoreNodeId, name: String?, role: MemberRole): Result<Unit> = attempt {
        change(joiner, MemberStatus.ACTIVE) { key, at ->
            signAddMemberOp(key, AddMemberRequest(at.constellation, at.parents, joiner.hex, role.preset(), name, at.tsMs))
        }
    }

    override suspend fun revoke(member: CoreNodeId): Result<Unit> = attempt {
        change(member, MemberStatus.REVOKED) { key, at ->
            signRevoke(key, RevokeRequest(at.constellation, at.parents, member.hex, reason = null, tsMs = at.tsMs))
        }
    }

    /**
     * Signs one op with [sign] over the node's current heads, hands it to the node, and fails
     * `Refused` unless the node's view then gives [subject] the [status] the op sets.
     */
    private suspend fun change(subject: CoreNodeId, status: MemberStatus, sign: (ByteArray, OpPosition) -> SignedMembershipOp) {
        val before = node.membership()
        if (before.members.any { it.nodeId == subject.hex && it.status == status }) {
            throw CoreException.Refused("the member already has the requested status")
        }
        // Sign the same snapshot we checked. A separate heads read could include another admin's add.
        val at = OpPosition(before.constellation, before.heads, nowMs().toULong())
        val op = sign(signingKey(), at)
        val inserted = node.addMembershipOps(listOf(op.envelope))
        val after = node.membership()
        // Only a single new head over that snapshot attributes the transition to this operation.
        if (!inserted || after.heads.singleOrNull() != op.opId) {
            throw CoreException.Refused("membership changed concurrently, check the current roster")
        }
        after.requireStatus(subject, status)
    }

    /** The key from [keys], once it is checked to be the key [node] runs with: an op signed by another key is no admin's. */
    private suspend fun signingKey(): ByteArray {
        val key = try {
            keys.loadOrCreate()
        } catch (_: IllegalArgumentException) {
            throw CoreException.Refused("the signing key could not be validated")
        }
        if (nodeIdOfSecretKey(key) != node.address().nodeId) throw CoreException.Refused("the signing key is not this node's key")
        return key
    }

    /** Where an op goes: the constellation, the node's heads and the time. */
    private class OpPosition(val constellation: String, val parents: List<String>, val tsMs: ULong)

    private companion object {
        val NODE_ID = Regex("[0-9a-fA-F]{64}")
        const val ADDRESS_PREFIX = "baken-peer:"
    }
}

/**
 * The roster this node's core holds now with each member's presence and held agents, then one per
 * change of any of the three views (held-agents-v1 HA-11: three subscriptions, whatever the roster's
 * or the directory's size). The roster does not wait for the first held-agents read.
 */
internal fun CoreNodeHandle.rosterViews(): Flow<ConstellationRoster> = flow {
    val self = CoreNodeId(address().nodeId)
    val held = heldAgentViews().onStart { emit(emptyList()) }
    emitAll(
        combine(membershipViews(), presenceViews(), held) { view, peers, holdings ->
            view.toRoster(self, peers).withHeld(holdings.toHoldings())
        },
    )
}

/** The core's held-agents view as the shared mapping reads it; a holder that is not a node id is no holder. */
internal fun List<CatalogHolding>.toHoldings(): List<AgentHolding> = map { row ->
    val holder = row.holderNodeId?.takeIf { NODE_ID_HEX.matches(it) }?.let(::CoreNodeId)
    AgentHolding(HeldAgent(row.agentId, row.name), holder)
}

/** This roster with each member's held agents from [holdings] (HA-11). */
internal fun ConstellationRoster.withHeld(holdings: List<AgentHolding>): ConstellationRoster {
    val byNode = heldByNode(holdings)
    return copy(members = members.map { it.copy(held = byNode[it.id].orEmpty()) })
}

private val NODE_ID_HEX = Regex("[0-9a-f]{64}")

/** The core's view as the join flow's roster, with [self] as this node and each member's presence from [peers]. */
internal fun MembershipView.toRoster(self: CoreNodeId, peers: List<PeerPresence> = emptyList()): ConstellationRoster {
    val seen = peers.associateBy { it.nodeId }
    return ConstellationRoster(
        constellation = constellation,
        self = self,
        members = members.map { member ->
            val id = CoreNodeId(member.nodeId)
            val state = member.status.toState()
            // PR-9: only an active member has a presence; this node is always in contact with itself.
            val presence = when {
                state != MemberState.ACTIVE -> MemberPresence.Unknown
                id == self -> MemberPresence.Online
                else -> seen[member.nodeId].toPresence()
            }
            ConstellationMember(id, member.name, state, member.capabilities.toSet(), presence)
        },
    )
}

/** presence-v1 PR-8: online, offline since a time, or nothing known. */
private fun PeerPresence?.toPresence(): MemberPresence {
    val lastSeen = this?.lastSeenMs
    return when {
        this == null -> MemberPresence.Unknown
        online -> MemberPresence.Online
        lastSeen != null -> MemberPresence.LastSeen(Instant.fromEpochMilliseconds(lastSeen.toLong()))
        else -> MemberPresence.Unknown
    }
}

/** Fails `Refused` unless [node] has [status]: the core evaluated the op and did not apply it. */
private fun MembershipView.requireStatus(node: CoreNodeId, status: MemberStatus) {
    if (members.none { it.nodeId == node.hex && it.status == status }) {
        throw CoreException.Refused("the membership view did not take the op")
    }
}

private fun MemberStatus.toState(): MemberState = when (this) {
    MemberStatus.ACTIVE -> MemberState.ACTIVE
    MemberStatus.REVOKED -> MemberState.REVOKED
    MemberStatus.ROTATED -> MemberState.ROTATED
}

private fun MemberRole.preset(): MemberPreset = when (this) {
    MemberRole.DESKTOP -> MemberPreset.DesktopNode
    MemberRole.PHONE -> MemberPreset.Phone(execution = false)
    MemberRole.ALWAYS_ON -> MemberPreset.AlwaysOnLinux
    MemberRole.READ_ONLY -> MemberPreset.ReadOnly
}

/** [block]'s value, or the core's or the key store's failure; cancellation is never caught. */
private suspend fun <T> attempt(block: suspend () -> T): Result<T> = try {
    Result.success(block())
} catch (failure: CoreException) {
    Result.failure(failure)
} catch (failure: IOException) {
    Result.failure(failure)
}

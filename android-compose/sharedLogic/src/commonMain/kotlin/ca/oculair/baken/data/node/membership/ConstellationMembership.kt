package ca.oculair.baken.data.node.membership

import ca.oculair.baken.data.node.core.CoreNodeId
import kotlin.time.Instant
import kotlinx.coroutines.flow.Flow

/**
 * One node the membership view names, with the capabilities it holds while active, whether this
 * node is in contact with it now ([presence], presence-v1; [MemberPresence.Unknown] when the core
 * has nothing to say) and the agents it holds by the catalog's placement copies ([held],
 * held-agents-v1, ordered by name).
 */
data class ConstellationMember(
    val id: CoreNodeId,
    val name: String?,
    val state: MemberState,
    val capabilities: Set<String>,
    val presence: MemberPresence = MemberPresence.Unknown,
    val held: List<HeldAgent> = emptyList(),
) {
    /** Whether the member is active and may issue every membership op. */
    val isAdmin: Boolean get() = state == MemberState.ACTIVE && ADMIN_FULL in capabilities
}

private const val ADMIN_FULL = "admin.full"

/** Whether this node is in contact with a member now, as its core observes it (presence-v1 PR-8). */
sealed interface MemberPresence {
    /** A log session with it runs now, or it is this node. */
    data object Online : MemberPresence

    /** No session runs now; the last one ended [at]. */
    data class LastSeen(val at: Instant) : MemberPresence

    /** No session since this node started, or the member is not active: nothing to claim. */
    data object Unknown : MemberPresence
}

/** The constellation's members as this node's core sees them. */
data class ConstellationRoster(
    val constellation: String,
    val self: CoreNodeId,
    val members: List<ConstellationMember>,
) {
    /** Whether this node may invite, admit and revoke: it is an active admin. */
    val selfIsAdmin: Boolean get() = members.any { it.id == self && it.isAdmin }

    /**
     * Whether this node may revoke [member]: an admin revokes an active member other than itself,
     * and never the last admin (the core would refuse the op).
     */
    fun canRevoke(member: ConstellationMember): Boolean {
        val lastAdmin = member.isAdmin && members.count { it.isAdmin } <= 1
        return selfIsAdmin && member.state == MemberState.ACTIVE && member.id != self && !lastAdmin
    }
}

/** What an admin shows a joining device: this node's address as one line, and the ids it names. */
data class ConstellationInvite(
    val nodeId: CoreNodeId,
    val addressText: String,
    val constellation: String,
)

/**
 * The core's membership as the join flow uses it: the roster, this node's invite, and admitting and
 * revoking devices. Every change is a membership op signed with this node's key and handed to the
 * core, which evaluates it and pushes it to every peer it knows; nothing here decides who is a
 * member.
 */
interface ConstellationMembership {
    /** The roster now, then one per membership change. */
    val roster: Flow<ConstellationRoster>

    /** This node's invite, or a failure when the core cannot answer. */
    suspend fun invite(): Result<ConstellationInvite>

    /** The node id in what a joining device shows: its address line (`baken-peer:v1:...`) or its bare id; null when it is neither. */
    fun readJoiner(text: String): CoreNodeId?

    /** Admits [joiner] as [role]: signs its add over the current heads and hands it to the core. */
    suspend fun admit(joiner: CoreNodeId, name: String?, role: MemberRole): Result<Unit>

    /** Revokes [member]: signs its revoke over the current heads and hands it to the core. */
    suspend fun revoke(member: CoreNodeId): Result<Unit>
}

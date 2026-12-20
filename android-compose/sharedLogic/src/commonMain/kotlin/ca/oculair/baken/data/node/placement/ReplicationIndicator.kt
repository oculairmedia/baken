package ca.oculair.baken.data.node.placement

import ca.oculair.baken.data.model.AgentId
import kotlin.time.Instant
import kotlinx.coroutines.flow.Flow

/**
 * One agent's replication status on this node, as the core streams it (replication-v1 R-6).
 *
 * @property holder the node that holds the agent or is receiving it, hex; null when nobody does.
 * @property state `active`, `moving`, `placeless` or `superseded_unknown` (placement-v1 P-63).
 * @property behind how many entries this node lacks behind the highest head a member that may hold a copy announced.
 */
data class ReplicationStatus(val holder: String?, val state: String, val behind: Long)

/** What this node last saw of the holder (presence-v1): online now, or offline since [lastSeen]; null fields mean unknown. */
data class HolderPresence(val online: Boolean, val lastSeen: Instant?)

/** Where an agent runs and whether this node's copy is current, as the shell shows it (replication-v1 R-9). */
sealed interface ReplicationIndicator {
    /** Another node holds the agent and this node's copy is current. */
    data object CaughtUp : ReplicationIndicator

    /** Another node holds the agent and this node lacks [entries] of its log. */
    data class Behind(val entries: Long) : ReplicationIndicator

    /** The holder is not in contact now; it was last seen at [lastSeen]. */
    data class HolderOffline(val lastSeen: Instant) : ReplicationIndicator

    /** This node holds the agent. */
    data object HeldHere : ReplicationIndicator

    /** A paired host confirmed placement, not replica freshness on the viewing device. */
    data object RemoteHolder : ReplicationIndicator

    /** The agent is moving between nodes. */
    data object Moving : ReplicationIndicator

    /** Nobody holds the agent (placeless, or a newer claim this node cannot verify). */
    data object NoHolder : ReplicationIndicator

    companion object {
        /**
         * R-9: folds [status] (null: this node keeps no log, so nothing is shown) with what this node knows of the
         * holder's presence. [self] is this node, hex. An offline holder outranks behind: the gap cannot close while
         * the holder is away.
         */
        fun of(status: ReplicationStatus?, self: String, holder: HolderPresence?): ReplicationIndicator? {
            status ?: return null
            val holderId = status.holder
            return when {
                holderId == null || status.state in NO_HOLDER_STATES -> NoHolder
                status.state == MOVING -> Moving
                holderId == self -> HeldHere
                else -> heldElsewhere(status.behind, holder)
            }
        }

        private fun heldElsewhere(behind: Long, holder: HolderPresence?): ReplicationIndicator {
            val lastSeen = holder?.lastSeen?.takeUnless { holder.online }
            return when {
                lastSeen != null -> HolderOffline(lastSeen)
                behind > 0 -> Behind(behind)
                else -> CaughtUp
            }
        }

        private val NO_HOLDER_STATES = setOf("placeless", "superseded_unknown")
        private const val MOVING = "moving"
    }
}

/**
 * The indicator of one agent with where it runs, for the shell: [indicator] and the holder's [holderName] (its member
 * name, else its short id; null when nobody holds the agent).
 */
data class AgentReplication(val indicator: ReplicationIndicator, val holderName: String?)

/**
 * Where a host reads the replication indicator of the agent in view. One stream per agent: the host opens one core
 * subscription while [of] is collected and closes it when the collector goes away. A host without a core node (the
 * browser) binds no source.
 */
fun interface AgentReplicationSource {
    /** The indicator of [agent] now and after each change; null while there is nothing to show. */
    fun of(agent: AgentId): Flow<AgentReplication?>
}

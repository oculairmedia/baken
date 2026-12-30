package ca.oculair.baken.data.node.core

import ca.oculair.baken.core.ffi.CatalogDocument
import ca.oculair.baken.core.ffi.CatalogEvent
import ca.oculair.baken.core.ffi.CatalogHolding
import ca.oculair.baken.core.ffi.CoreBinding
import ca.oculair.baken.core.ffi.FailoverSetting
import ca.oculair.baken.core.ffi.LocalPlacement
import ca.oculair.baken.core.ffi.MembershipHeadInsert
import ca.oculair.baken.core.ffi.MembershipView
import ca.oculair.baken.core.ffi.MoveCheck
import ca.oculair.baken.core.ffi.NodeEvent
import ca.oculair.baken.core.ffi.NodeInfo
import ca.oculair.baken.core.ffi.PeerAddress
import ca.oculair.baken.core.ffi.PeerPresence
import ca.oculair.baken.core.ffi.PlacementStatus
import ca.oculair.baken.core.ffi.ReplicationStatus
import ca.oculair.baken.core.ffi.SignedMembershipOp
import ca.oculair.baken.core.ffi.TakeoverOutcome
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.core.shell.CoreCatalogShell
import ca.oculair.baken.data.transport.identity.TransportPeerId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/**
 * One Baken node run by the Rust core (the `baken_core` library), as the app sees it. Every call
 * that touches the node suspends; every stream is cold, subscribing when collected and cancelling
 * the core's task when the collector goes away. Failures are `CoreException`s from the core.
 *
 * Desktop can bind this handle for read-only identity diagnostics alongside its Kotlin node.
 */
interface CoreNodeHandle : CoreNodeMembershipControl, CoreNodeAgentControl, AutoCloseable {
    /** Starts the node (key, store, runtime, transport) and returns its node id, hex. */
    suspend fun start(): String

    /** Stops the node; every stream of it completes. Stopping a stopped node does nothing. */
    suspend fun stop()

    /** Whether the node is running. */
    val isRunning: Boolean

    /** Installed profile keys and optional catalog labels; null if the node kept an unknown persisted table. */
    val startupProfiles: Map<String, String?>? get() = null

    /** Where other nodes dial this one. */
    suspend fun address(): PeerAddress

    /** Keeps a session (agent logs and catalog) with [peer], redialling while the node runs. */
    suspend fun connect(peer: PeerAddress)

    /** node.info v1 for this node. */
    suspend fun info(): NodeInfo

    /** The core's signed binding of its id to the shell endpoint [endpoint] (node.info info-v1 "Core binding"). */
    suspend fun coreBinding(endpoint: TransportPeerId): CoreBinding

    /** The documents the node's catalog registry lists. */
    suspend fun catalogDocuments(): List<CatalogDocument>

    /** The typed view of one catalog document, as JSON. */
    suspend fun catalogViewJson(url: String): String

    /**
     * Records a client branch (catalog-v1 §6.4 `BranchRequest` JSON) in its agent's session tree; only
     * the agent's holder may. False when the tree already holds that exact branch.
     */
    suspend fun catalogRecordBranch(requestJson: String): Boolean

    /** [agent]'s session tree (catalog-v1 §3.4 agent view) as JSON, or null while it has not reached this node. */
    suspend fun catalogSessionTreeJson(agent: AgentId): String?

    /** The catalog shell (catalog-v1 §6.5) as the shell-state and pins v1 wire; only the genesis node writes it. */
    val catalogShell: CoreCatalogShell

    /** Catalog events (violations, closed links). */
    fun catalogEvents(): Flow<CatalogEvent>

    /** The node's own events (stopping, foreground changes, network changes). */
    fun nodeEvents(): Flow<NodeEvent>
}

/** The membership side of a [CoreNodeHandle]: the view, the op DAG, and a stream of changes. */
interface CoreNodeMembershipControl {
    /** The membership view the node holds now. */
    suspend fun membership(): MembershipView

    /**
     * Hands the running node membership op envelopes (for example an add op an admin signed over
     * [membershipHeads]). Returns whether any was new; a new op changes the view at once and is pushed
     * to every peer the node knows. The node writes each new op to its store, so it is still held
     * after a restart. A failed write fails `CoreException.Store` after the ops before it took effect;
     * handing the ops again retries.
     */
    suspend fun addMembershipOps(envelopes: List<ByteArray>): Boolean

    /**
     * Hands the node one op, only while [expectedHead] is its single head and the op's single parent.
     * Check and write are one step on this node, so of two ops over the same head only one applies.
     */
    suspend fun addMembershipOpAtHead(expectedHead: String, envelope: ByteArray): MembershipHeadInsert =
        error("Conditional membership insert is not supported by this node")

    /** Every membership op the node holds (id and envelope), to forward. */
    suspend fun membershipOps(): List<SignedMembershipOp>

    /** The heads of the node's membership op DAG, hex: the parents of the next op an admin signs. */
    suspend fun membershipHeads(): List<String>

    /** The membership view now, then one per change; conflated, so a slow collector sees the latest. */
    fun membershipViews(): Flow<MembershipView>

    /**
     * The peers this node runs a log session with or had one with since it started (presence-v1):
     * the view now, then the latest view after peers come or go. Conflated like [membershipViews], so
     * intermediate transitions may be skipped; every value is a whole view. Like [membershipViews] it
     * lives until its collector is cancelled (it does not complete when the node stops); the node's
     * owner cancels the collectors when it stops the node.
     */
    fun presenceViews(): Flow<List<PeerPresence>>

    /**
     * Every agent the catalog directory lists and the member that holds it, from this node's replica
     * (held-agents-v1): the core's first read, then the latest view after a listed catalog document,
     * the membership or the presence view changes. One subscription whatever the directory's size;
     * the core reads on change, never on a timer here. Conflated and with the same lifetime as
     * [presenceViews].
     */
    fun heldAgentViews(): Flow<List<CatalogHolding>>
}

/** The agent side of a [CoreNodeHandle]: where an agent lives, creating one, moving one. */
interface CoreNodeAgentControl {
    /** Where [agent] lives by this node's copy of its log, and this node's input gate; null if unknown. */
    suspend fun localPlacements(): List<LocalPlacement>

    fun localPlacementViews(): Flow<List<LocalPlacement>>

    suspend fun placement(agent: AgentId): PlacementStatus?

    /**
     * How current this node's copy of [agent]'s log is (replication-v1): the status now, then the latest after each
     * change of its log; null while this node keeps no log for it. Conflated; one core subscription per collector,
     * cancelled with it. Unlike the membership streams it completes when the node stops (R-7). A handle with no such
     * stream (a test double) reports no status, which the shell shows as nothing.
     */
    fun replication(agent: AgentId): Flow<ReplicationStatus?> = flowOf(null)

    /**
     * Creates [agent]'s log with this node as holder: exports the agent's files, starts its runtime
     * and writes the first checkpoint. Fails `CoreException.Refused` when the agent's log already
     * exists. When an earlier create here failed to start the runtime (`CoreException.RuntimeHost`),
     * calling it again finishes that create.
     */
    suspend fun createAgent(agent: AgentId)

    /**
     * Moves [agent], which this node holds, to the member [target]. Returns the number of the epoch
     * the target opened; fails `CoreException.MoveAborted` when the move aborts before the seal. After the
     * seal the move is committed and has no deadline: while the target stays unreachable this keeps
     * waiting. A caller may stop waiting and read [placement]; a stopped wait is not an aborted move.
     * Cancelling the caller stops the wait, never the move.
     */
    suspend fun moveAgent(agent: AgentId, target: CoreNodeId): ULong

    /**
     * Asks the member that holds [agent] to move it here; only [target] itself may ask, so [target] is this node.
     * Returns the number of the epoch this node opened. A running turn is not interrupted. Fails
     * `CoreException.HolderNotReachable` when nothing was sent, and `CoreException.MoveRequestTimedOut` when the
     * request may have arrived: the move can still happen, so read [placement] before asking again.
     */
    suspend fun requestMove(agent: AgentId, target: CoreNodeId): ULong =
        error("Move requests are not supported by this node")

    /**
     * The read-only move check of [agent] against each of [targets] (placement-v1 A2), in order: whether each would
     * accept a prepare now, and its P-31 refusal code when not. Only the holder asks, and only members it sees online;
     * the rest read unanswered. Returns within about 2 s and changes nothing. Fails `CoreException.Refused`
     * (`not_holder`) when this node does not hold the agent.
     */
    suspend fun moveCheck(agent: AgentId, targets: List<CoreNodeId>): List<MoveCheck>

    /**
     * Takes [agent] over on this node by hand (placement-v1 P-45): the user decided, so the failover mode and
     * window do not apply. The core claims the agent over its copy of the log, installs it and starts the runtime.
     * Returns the epoch opened and the tool calls the old holder left unfinished. Fails `CoreException.Refused` with
     * `unknown_agent`, `busy`, `already_holder`, `no_takeover`, `no_execute`, `not_active` or `quorum_unsupported`.
     */
    suspend fun takeOverAgent(agent: AgentId): TakeoverOutcome

    /**
     * What happens when the node holding [agent] goes away: [FailoverSetting.Automatic] after a window, or
     * [FailoverSetting.Manual] when only a user takes over. Null when this node has no copy of the agent's log.
     */
    suspend fun failoverSetting(agent: AgentId): FailoverSetting?
}

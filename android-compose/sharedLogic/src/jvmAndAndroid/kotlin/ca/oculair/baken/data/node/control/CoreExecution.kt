package ca.oculair.baken.data.node.control

import ca.oculair.baken.core.ffi.CoreException
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.core.CoreNodeActivation
import ca.oculair.baken.data.node.core.CoreNodeHandle
import ca.oculair.baken.data.node.core.CoreNodeId
import ca.oculair.baken.data.node.core.toAgentPlacement
import ca.oculair.baken.data.node.membership.ConstellationRoster
import ca.oculair.baken.data.node.membership.toRoster
import ca.oculair.baken.data.node.placement.AgentPlacement
import ca.oculair.baken.util.runCatchingCancellable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

private const val ACTIVE = "active"
private const val MOVING = "moving"

/**
 * The execution pickers of a host over the core node it publishes: each [CoreNodeHandle] (null while the host runs
 * none) becomes an [ExecutionPickerFactory]. [reachesPeers] says whether that node listens beyond loopback, so a move
 * it starts can reach another device (a loopback diagnostic node cannot, and offers no move). [moveScope] lives as long
 * as the core does: a move runs there, so closing a picker or switching agents cancels only that picker's wait.
 */
fun Flow<CoreNodeHandle?>.executionPickerSource(reachesPeers: Boolean, moveScope: CoroutineScope): ExecutionPickerSource =
    ExecutionPickerSource(map { handle -> handle?.let { CoreExecution(it, reachesPeers, moveScope) } })

/**
 * The pickers of a core node that is built only when something first reads them, off the caller's thread. A host that
 * injects its [CoreNodeActivation] lazily binds this, so showing the shell never constructs the node on the UI thread.
 */
fun lazyExecutionPickerSource(activation: () -> CoreNodeActivation, reachesPeers: Boolean): ExecutionPickerSource =
    ExecutionPickerSource(
        flow {
            val core = activation()
            emitAll(core.node.executionPickerSource(reachesPeers, core.processScope).factories)
        }.flowOn(Dispatchers.Default),
    )

/**
 * One core node's pickers. The roster is the node's own membership stream with its own presence. The placement is read
 * on observation, membership or presence changes, placement changes signalled by replication, after a move and on
 * retry. Nothing polls. A failed read means unknown placement, never "no holder": no move is offered until a read
 * succeeds. The holder computes the node.move.targets answer from these views ([MoveTargets.of]) and the online
 * members' checks. Move now is [CoreNodeHandle.moveAgent], and a refusal keeps its code.
 */
internal class CoreExecution(
    private val node: CoreNodeHandle,
    private val reachesPeers: Boolean,
    private val moveScope: CoroutineScope,
) : ExecutionPickerFactory, ExecutionPickerActions {
    private val moves = MutableStateFlow<Set<AgentId>>(emptySet())
    private val retries = MutableStateFlow(0)

    /** What the core said straight after a move ended, shown until the next read of placement replaces it. */
    private val afterMove = MutableStateFlow<Map<AgentId, Result<AgentPlacement?>>>(emptyMap())

    override fun create(agent: AgentId, scope: CoroutineScope): ExecutionPicker = ExecutionPicker(agent, input(agent), this, scope)

    override suspend fun runNextTurn(agent: AgentId, target: CoreNodeId): Result<Unit> =
        Result.failure(UnsupportedOperationException("No seam runs one turn on a node that does not hold the agent"))

    override fun refresh(agent: AgentId) = retries.update { it + 1 }

    /**
     * Starts the move and waits for it; the core keeps waiting for an unreachable target after the seal. The move is
     * the core's ([coreMoves], run in [moveScope]): a second request for the same target joins it, one for another target
     * is refused `busy` (NC-2, NC-5), and a caller that goes away cancels only its own wait.
     */
    override suspend fun moveNow(agent: AgentId, target: CoreNodeId): Result<Unit> {
        val tracked = begin(agent)
        try {
            val request = MoveRequest(agent.value, target.hex)
            return runCatchingCancellable { coreMoves.join(node, request, moveScope) { node.moveAgent(agent, target) } }
                .map { }.recoverRefusal()
        } finally {
            // The picker keeps reading "moving" until it holds what the core says now, so it never offers the old holder's
            // move again. A failed read is kept as such: the placement stays unknown until a read succeeds.
            if (tracked) {
                withContext(NonCancellable) {
                    val fresh = readPlacement(agent)
                    afterMove.update { it + (agent to fresh) }
                    moves.update { it - agent }
                }
            }
        }
    }

    private fun begin(agent: AgentId): Boolean {
        while (true) {
            val running = moves.value
            if (agent in running) return false
            if (moves.compareAndSet(running, running + agent)) return true
        }
    }

    private fun input(agent: AgentId): Flow<ExecutionPickerInput> =
        combine(rosterAndPlacement(agent), afterMove, moves) { read, settled, running ->
            val placementRead = settled[agent] ?: read.placement
            val placement = placementRead.getOrNull()
            val shown = placement?.takeIf { agent in running }?.copy(state = MOVING) ?: placement
            val unknown = placementRead.isFailure
            val canMove = !unknown && canMove(read.roster, placement)
            ExecutionPickerInput(
                agent, read.roster, shown, read.targets?.takeIf { canMove },
                canMove = canMove, placementUnknown = unknown,
            )
        }

    /** A move starts from the holder: this node runs, listens beyond loopback and holds the agent itself. */
    private fun canMove(roster: ConstellationRoster, placement: AgentPlacement?): Boolean =
        reachesPeers && node.isRunning && placement?.state == ACTIVE && placement.holderNodeId == roster.self.hex

    /**
     * One read per membership, presence or placement change and per retry: the roster, the placement and, when
     * this node holds the agent, its move targets with each online member's move-check answer (placement-v1 A2, MT-5).
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun rosterAndPlacement(agent: AgentId): Flow<HeldRead> =
        // A stopped node ends its stream and leaves the picker as it was; the host then publishes null and the shell drops it.
        combine(views().catch { }, retries, placementSignals(agent)) { view, _, _ -> view }.mapLatest { (roster, heads) ->
            val read = readPlacement(agent)
            afterMove.update { it - agent }
            val targets = MoveTargets.of(roster, heads, read.getOrNull())?.takeIf { reachesPeers }
            HeldRead(roster, read, targets?.withChecks(node.checkOnline(agent, targets)))
        }

    /** Replication wakes even for moves started elsewhere. Ignore ordinary log traffic: it must not trigger peer checks. */
    private fun placementSignals(agent: AgentId) = node.replication(agent)
        .onStart { emit(null) } // A failed native read is silent. Never make initial placement or retry wait for it.
        .distinctUntilChangedBy { status -> status?.let { Triple(it.holder, it.state, it.epoch) } }
        .catch { }

    /** The roster with this node's own presence, and the membership heads it was read under. */
    private fun views(): Flow<Pair<ConstellationRoster, List<String>>> = flow {
        val self = CoreNodeId(node.address().nodeId)
        emitAll(combine(node.membershipViews(), node.presenceViews()) { view, peers -> view.toRoster(self, peers) to view.heads })
    }

    /** The core's placement of [agent]: null when the core keeps none; a failure when it could not answer. */
    private suspend fun readPlacement(agent: AgentId): Result<AgentPlacement?> =
        runCatchingCancellable { node.placement(agent)?.toAgentPlacement() }
}

/**
 * The one owner of the moves this process's cores are running: a picker's Move now and a paired device's
 * node.agent.move both go through it, so a request for the move already running toward the same target joins it
 * (move-check-v1 NC-2) whoever started it. Cancelling a wait never cancels the core's move (CoreNodeHandle.moveAgent).
 */
internal val coreMoves = MoveRequests<CoreNodeHandle, ULong>()

/** A move the core refused keeps its stable code: the target's P-31 code, or the holder's request refusal. */
private fun Result<Unit>.recoverRefusal(): Result<Unit> = recoverCatching { cause ->
    throw when (cause) {
        is CoreException.MoveAborted -> cause.refusal?.let(::MoveRefusedException) ?: cause
        is CoreException.Refused -> MoveRefusedException(cause.reason)
        else -> cause
    }
}

/** One read of this node for a picker: its roster, the agent's placement, and its move targets when it holds it. */
private class HeldRead(val roster: ConstellationRoster, val placement: Result<AgentPlacement?>, val targets: MoveTargets?)

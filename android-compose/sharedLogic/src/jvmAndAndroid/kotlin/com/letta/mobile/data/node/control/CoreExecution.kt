package com.letta.mobile.data.node.control

import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.node.core.CoreNodeActivation
import com.letta.mobile.data.node.core.CoreNodeHandle
import com.letta.mobile.data.node.core.CoreNodeId
import com.letta.mobile.data.node.core.toAgentPlacement
import com.letta.mobile.data.node.membership.ConstellationRoster
import com.letta.mobile.data.node.membership.rosterViews
import com.letta.mobile.data.node.placement.AgentPlacement
import com.letta.mobile.util.runCatchingCancellable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

private const val ACTIVE = "active"
private const val MOVING = "moving"

/**
 * The execution pickers of a host over the core node it publishes: each [CoreNodeHandle] (null while the host runs
 * none) becomes an [ExecutionPickerFactory]. [reachesPeers] says whether that node listens beyond loopback, so a move
 * it starts can reach another device (a loopback diagnostic node cannot, and offers no move). [probes] are the
 * teleport probe answers the host holds per member; no host holds any yet, so by default a remote member reads as not
 * reachable and cannot take an agent over, which keeps Move now off for it.
 */
fun Flow<CoreNodeHandle?>.executionPickerSource(
    reachesPeers: Boolean,
    probes: Flow<Map<CoreNodeId, ExecutionProbe>> = flowOf(emptyMap()),
): ExecutionPickerSource = ExecutionPickerSource(map { handle -> handle?.let { CoreExecution(it, reachesPeers, probes) } })

/**
 * The pickers of a core node that is built only when something first reads them, off the caller's thread. A host that
 * injects its [CoreNodeActivation] lazily binds this, so showing the shell never constructs the node on the UI thread.
 */
fun lazyExecutionPickerSource(activation: () -> CoreNodeActivation, reachesPeers: Boolean): ExecutionPickerSource =
    ExecutionPickerSource(flow { emitAll(activation().node.executionPickerSource(reachesPeers).factories) }.flowOn(Dispatchers.Default))

/**
 * One core node's pickers. The roster is the node's own membership stream. The placement is read when a picker starts
 * to be observed, again after each membership change and once after each move ends (the core pushes no placement
 * stream, and nothing here polls). Move now is [CoreNodeHandle.moveAgent]. Nothing asks any member anything.
 */
internal class CoreExecution(
    private val node: CoreNodeHandle,
    private val reachesPeers: Boolean,
    private val probes: Flow<Map<CoreNodeId, ExecutionProbe>>,
) : ExecutionPickerFactory, ExecutionPickerActions {
    private val moves = MutableStateFlow<Set<AgentId>>(emptySet())

    /** What the core said straight after a move ended, shown until the next membership change reads placement again. */
    private val afterMove = MutableStateFlow<Map<AgentId, AgentPlacement?>>(emptyMap())

    override fun create(agent: AgentId, scope: CoroutineScope): ExecutionPicker = ExecutionPicker(agent, input(agent), this, scope)

    override suspend fun runNextTurn(agent: AgentId, target: CoreNodeId): Result<Unit> =
        Result.failure(UnsupportedOperationException("No seam runs one turn on a node that does not hold the agent"))

    /**
     * Starts the move and waits for it; the core keeps waiting for an unreachable target after the seal. A second
     * request for an agent already being moved is absorbed: the move running is the answer.
     */
    override suspend fun moveNow(agent: AgentId, target: CoreNodeId): Result<Unit> {
        if (!begin(agent)) return Result.success(Unit)
        try {
            return runCatchingCancellable { node.moveAgent(agent, target) }.map { }
        } finally {
            // The picker keeps reading "moving" until it holds what the core says now, so it never offers the old holder's move again.
            withContext(NonCancellable) {
                // A failed read leaves the stream's last answer; the next membership change reads again.
                readPlacement(agent).onSuccess { fresh -> afterMove.update { it + (agent to fresh) } }
                moves.update { it - agent }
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
        combine(rosterAndPlacement(agent), afterMove, probes, moves) { (roster, streamed), settled, known, running ->
            val placement = if (agent in settled) settled[agent] else streamed
            val shown = placement?.takeIf { agent in running }?.copy(state = MOVING) ?: placement
            ExecutionPickerInput(agent, roster, shown, known, canMove = canMove(roster, placement))
        }

    /** A move starts from the holder: this node runs, listens beyond loopback and holds the agent itself. */
    private fun canMove(roster: ConstellationRoster, placement: AgentPlacement?): Boolean =
        reachesPeers && node.isRunning && placement?.state == ACTIVE && placement.holderNodeId == roster.self.hex

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun rosterAndPlacement(agent: AgentId): Flow<Pair<ConstellationRoster, AgentPlacement?>> =
        // A stopped node ends its stream and leaves the picker as it was; the host then publishes null and the shell drops it.
        node.rosterViews().catch { }.mapLatest { roster ->
            val placement = readPlacement(agent).getOrNull()
            afterMove.update { it - agent }
            roster to placement
        }

    /** The core's placement of [agent]: null when the core keeps none; a failure when it could not answer. */
    private suspend fun readPlacement(agent: AgentId): Result<AgentPlacement?> =
        runCatchingCancellable { node.placement(agent)?.toAgentPlacement() }
}

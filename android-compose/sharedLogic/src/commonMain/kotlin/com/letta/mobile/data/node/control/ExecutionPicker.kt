package com.letta.mobile.data.node.control

import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.node.core.CoreNodeId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * What the host does when the person picks an action on a target. The host owns the answer: it
 * decides whether the turn runs or the move starts, and the picker keeps no lock, timer or retry of its own.
 * A host that cannot do one of them says so in [ExecutionPickerInput] and is never asked.
 */
interface ExecutionPickerActions {
    /** Runs [agent]'s next turn on [target], leaving its placement as it is. */
    suspend fun runNextTurn(agent: AgentId, target: CoreNodeId): Result<Unit>

    /** Starts the epoch-fenced move of [agent] to [target]; the target becomes its holder once the host confirms it. */
    suspend fun moveNow(agent: AgentId, target: CoreNodeId): Result<Unit>

    /** Reads where [agent] lives again, after a read that failed. A host that can always answer has nothing to do. */
    fun refresh(agent: AgentId) {}
}

/**
 * The execution picker for one agent: its [state] follows the host's [input] flow (the roster and placement the node
 * already holds, never a fresh read of every member), and [choose] hands one action to the host. The state is read
 * only while something observes it.
 */
class ExecutionPicker(
    private val agent: AgentId,
    input: Flow<ExecutionPickerInput>,
    private val actions: ExecutionPickerActions,
    private val scope: CoroutineScope,
) {
    private val failure = MutableStateFlow<ExecutionBlock?>(null)

    /** The picker as it is now. */
    val state: StateFlow<ExecutionPickerState> = combine(input, failure) { read, failed -> read.toState(failed) }
        .stateIn(scope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), loading())

    /** Asks the host for where the agent lives again; the way out of an unknown placement. */
    fun retryPlacement() = actions.refresh(agent)

    /**
     * Runs [action] on [node] when the current state offers it. A click on an action the state no longer offers does
     * nothing: the host would refuse it, and no request is sent.
     */
    fun choose(node: CoreNodeId, action: ExecutionAction) {
        val offered = state.value.target(node)?.action(action)?.enabled == true
        if (!offered) return
        failure.value = null
        scope.launch {
            val outcome = when (action) {
                ExecutionAction.RUN_NEXT_TURN -> actions.runNextTurn(agent, node)
                ExecutionAction.MOVE_NOW -> actions.moveNow(agent, node)
            }
            outcome.exceptionOrNull()?.let { cause ->
                if (cause is CancellationException) throw cause
                failure.value = if (action == ExecutionAction.MOVE_NOW) ExecutionBlock.MOVE_FAILED else ExecutionBlock.RUN_FAILED
            }
        }
    }

    private fun loading() = ExecutionPickerInput(agent, roster = null, placement = null).toState()
}

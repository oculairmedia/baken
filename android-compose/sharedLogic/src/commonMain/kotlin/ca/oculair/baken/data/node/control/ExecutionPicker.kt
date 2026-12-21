package ca.oculair.baken.data.node.control

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.control.profile.AgentProfileActions
import ca.oculair.baken.data.node.core.CoreNodeId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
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
    /** Single-agent adoption is optional and never inferred from missing placement. */
    val adoption: AgentAdoption? get() = actions as? AgentAdoption

    /** Profile updates are available only on the session backing this picker. */
    val profileActions: AgentProfileActions? get() = actions as? AgentProfileActions

    private val failure = MutableStateFlow<ExecutionBlock?>(null)
    private val refusals = MutableStateFlow(MoveRefusals())
    private val latest = MutableStateFlow<ExecutionPickerInput?>(null)

    /** The picker as it is now. */
    val state: StateFlow<ExecutionPickerState> = combine(input, failure, refusals) { read, failed, refused ->
        latest.value = read
        // MT-6: a refusal whose scope changed is cleared for good, not just hidden until the scope returns.
        val current = refused.pruned(read.moveTargets)
        if (current !== refused) refusals.compareAndSet(refused, current)
        read.toState(failed, current)
    }.stateIn(scope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), loading())

    /** Asks the host for where the agent lives again; the way out of an unknown placement. */
    fun retryPlacement() = actions.refresh(agent)

    /**
     * Clears any sticky refusal for [node] and starts a move to it (used after resolving a `missing_profiles` refusal
     * by assigning a profile to the agent).
     */
    fun retryMove(node: CoreNodeId) {
        clearMoveFailure(node)
        val scopeAtChoice = latest.value?.moveTargets?.scope(node)
        scope.launch {
            val outcome = actions.moveNow(agent, node)
            outcome.exceptionOrNull()?.let { cause ->
                if (cause is CancellationException) throw cause
                failed(node, ExecutionAction.MOVE_NOW, cause, scopeAtChoice)
            }
        }
    }

    /**
     * Runs [action] on [node] when the current state offers it. A click on an action the state no longer offers does
     * nothing: the host would refuse it, and no request is sent.
     */
    fun choose(node: CoreNodeId, action: ExecutionAction) {
        val offered = state.value.target(node)?.action(action)?.enabled == true
        if (!offered) return
        failure.value = null
        refusals.update { it.cleared() }
        val scopeAtChoice = latest.value?.moveTargets?.scope(node)
        scope.launch {
            val outcome = when (action) {
                ExecutionAction.RUN_NEXT_TURN -> actions.runNextTurn(agent, node)
                ExecutionAction.MOVE_NOW -> actions.moveNow(agent, node)
            }
            outcome.exceptionOrNull()?.let { cause ->
                if (cause is CancellationException) throw cause
                failed(node, action, cause, scopeAtChoice)
            }
        }
    }

    private fun clearMoveFailure(node: CoreNodeId) {
        failure.value = null
        refusals.update { it.without(node) }
    }

    /** Recheck and execute a queued move through the same authenticated host and refusal handling. */
    suspend fun executeMove(node: CoreNodeId): String? {
        clearMoveFailure(node)
        val scopeAtChoice = latest.value?.moveTargets?.scope(node)
        val cause = actions.moveNow(agent, node).exceptionOrNull() ?: return null
        if (cause is CancellationException) throw cause
        failed(node, ExecutionAction.MOVE_NOW, cause, scopeAtChoice)
        return (cause as? MoveRefusedException)?.let { refusalText(it.code) } ?: ExecutionBlock.MOVE_FAILED.text
    }

    /** A refused move keeps its code (and blocks its row while [scope] holds); any other failure is generic. */
    private fun failed(node: CoreNodeId, action: ExecutionAction, cause: Throwable, scope: MoveScope?) {
        val refused = (cause as? MoveRefusedException)?.takeIf { action == ExecutionAction.MOVE_NOW }
        if (refused != null) refusals.update { it.with(node, scope, refused.code) }
        failure.value = if (action == ExecutionAction.MOVE_NOW) ExecutionBlock.MOVE_FAILED else ExecutionBlock.RUN_FAILED
    }

    private fun loading() = ExecutionPickerInput(agent, roster = null, placement = null).toState()
}

/** The selected paired holder alone can offer adoption for one ungoverned agent. */
interface AgentAdoption {
    /** A confirmed ungoverned host, or null when unavailable or submitting. */
    val offered: StateFlow<CoreNodeId?>

    /** Ask the host the person confirmed to start replicating this picker’s agent. Never starts a move. */
    suspend fun confirm(host: CoreNodeId): Result<Unit>
}

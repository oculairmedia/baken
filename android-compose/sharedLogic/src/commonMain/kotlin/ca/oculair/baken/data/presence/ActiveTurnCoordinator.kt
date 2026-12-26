package ca.oculair.baken.data.presence

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.runtime.ToolApprovalId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.runtime.ToolCallId
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Correlation captured by an observer or action within one trusted session. */
data class ActiveTurnIdentity(val runId: String, val turnId: String) {
    init {
        require(runId.isNotBlank() && turnId.isNotBlank())
    }
}

/** Exact request and tool binding; submit validates the answer and returns acknowledged acceptance. */
internal class ActiveTurnApproval(
    val requestId: ToolApprovalId,
    val toolCallId: ToolCallId,
    val submit: suspend (Boolean) -> Boolean,
) {
    init {
        require(requestId.value.isNotBlank() && toolCallId.value.isNotBlank())
    }
}

/** Session-bound owner of one conversation with ownership verified before construction. */
class ActiveTurnCoordinator(
    conversationId: ConversationId,
    agentId: AgentId,
    internal val scope: CoroutineScope,
    private val now: () -> Long,
) {
    private val lock = SynchronizedObject()
    private val mutableState = MutableStateFlow(ActiveTurnState(conversationId, agentId))
    /** Atomic foreground snapshot, independent of chat focus. */
    val state: StateFlow<ActiveTurnState> = mutableState.asStateFlow()
    private val retired = mutableSetOf<ActiveTurnIdentity>()
    private val tools = linkedMapOf<String, String?>()
    private val requests = ActiveTurnRequests()
    private val operations = mutableSetOf<String>()
    private var deleted = false
    /** The identity whose presence closed on a detach: the only one host evidence may reopen. */
    private var detached: ActiveTurnIdentity? = null
    /** Counts detaches: a Stop or an approval begun before one never acts on the same identity once it reopens. */
    private var attachment = 0L
    private var stopAttempt = 0L
    private val mutableOutcome = MutableStateFlow<ActiveTurnTerminalKind?>(null)
    /** Last terminal reason; LocalClear does not assert server cancellation. */
    val outcome: StateFlow<ActiveTurnTerminalKind?> = mutableOutcome.asStateFlow()

    /**
     * Only explicit correlated starts may introduce a new identity. A start of the identity this owner
     * detached from reopens it: the host still runs that turn.
     */
    fun start(turn: ActiveTurnIdentity) {
        synchronized(lock) {
            if (deleted || turn in retired) return
            val current = state.value
            if (current.matches(turn)) {
                // Only the identity this owner detached from reopens, and only while it shows nothing.
                if (detached != turn || current.phase != ActiveTurnPhase.Idle) return
                detached = null
                mutableOutcome.value = null
                publish(current.copy(phase = ActiveTurnPhase.Thinking, activeTool = null, subagentCount = 0,
                    startedAtEpochMs = now()), ActiveTurnBoundary.Reopen)
                return
            }
            state.value.identity()?.let(retired::add)
            detached = null
            clearDetails()
            mutableOutcome.value = null
            publish(state.value.copy(runId = turn.runId, turnId = turn.turnId, phase = ActiveTurnPhase.Thinking,
                activeTool = null, subagentCount = 0, startedAtEpochMs = now()), ActiveTurnBoundary.Start)
        }
    }

    /** Replace supplied tools/counts; null retains existing detail. Approval and cancellation retain priority. */
    fun progress(turn: ActiveTurnIdentity, openTools: Map<String, String>? = null, subagentCount: Int? = null) {
        synchronized(lock) {
            require(subagentCount == null || subagentCount >= 0)
            if (!state.value.isActive(turn, deleted)) return
            if (openTools != null) {
                tools.keys.retainAll(openTools.keys)
                tools.putAll(openTools)
            }
            publish(state.value.copy(phase = requests.phase(tools.isNotEmpty()), activeTool = tools.values.firstOrNull(),
                subagentCount = subagentCount ?: state.value.subagentCount), ActiveTurnBoundary.Progress)
        }
    }

    /** Bind the exact request to transport validation, not an offline enqueue. */
    internal fun awaitApproval(turn: ActiveTurnIdentity, approval: ActiveTurnApproval) {
        synchronized(lock) {
            if (!state.value.isActive(turn, deleted) || !requests.register(approval)) return
            tools.getOrPut(approval.toolCallId.value) { null }
            publish(state.value.copy(phase = ActiveTurnPhase.AwaitingInput), ActiveTurnBoundary.Progress)
        }
    }

    /** Reserve one submission; rejected answers remain parked and may be retried. */
    suspend fun submitApproval(turn: ActiveTurnIdentity, requestId: ToolApprovalId, answer: Boolean): Boolean {
        val captured = synchronized(lock) {
            if (state.value.phase != ActiveTurnPhase.AwaitingInput || !state.value.matches(turn)) return false
            val request = requests.reserve(requestId) ?: return false
            Triple(turn, request, attachment)
        }
        try {
            val accepted = captured.second.submit(answer)
            return synchronized(lock) {
                if (!state.value.isActive(captured.first, deleted)) return@synchronized false
                if (!accepted) return@synchronized false
                // A detach cleared the request while it was out: the host has the answer, the reopened turn shows what it reports.
                if (attachment != captured.third) return@synchronized true
                resolveApproval(turn, requestId, answer)
                true
            }
        } finally {
            synchronized(lock) {
                if (attachment == captured.third && state.value.matches(captured.first)) requests.release(requestId)
            }
        }
    }

    internal fun resolveApproval(turn: ActiveTurnIdentity, requestId: ToolApprovalId, answer: Boolean) {
        synchronized(lock) {
            if (!state.value.isActive(turn, deleted)) return
            val tool = requests.resolve(requestId) ?: return
            tools.applyAnswer(tool, answer)
            publish(state.value.copy(phase = requests.phase(answer || tools.isNotEmpty()),
                activeTool = tools.values.firstOrNull()), ActiveTurnBoundary.ApprovalResolved)
        }
    }

    /** Compatibility overload for callers holding only the request ID. */
    suspend fun submitApproval(requestId: ToolApprovalId, answer: Boolean): Boolean {
        val turn = synchronized(lock) { state.value.identity() } ?: return false
        return submitApproval(turn, requestId, answer)
    }

    /** Distinct stop gestures have distinct IDs; redelivery reuses the same operation ID. */
    fun interrupt(turn: ActiveTurnIdentity, operationKey: String, abort: suspend () -> Boolean) {
        interrupt(turn, operationKey, onRefused = null, abort = abort)
    }

    internal fun interrupt(
        turn: ActiveTurnIdentity,
        operationKey: String,
        onRefused: (() -> Unit)?,
        abort: suspend () -> Boolean,
    ) {
        val requestedAt = now()
        val attempt = synchronized(lock) {
            require(operationKey.isNotBlank())
            if (!state.value.isActive(turn, deleted) || !operations.add(operationKey)) return
            if (state.value.phase == ActiveTurnPhase.Cancelling) {
                close(turn, ActiveTurnTerminalKind.LocalClear)
                return
            }
            publish(state.value, ActiveTurnBoundary.Interrupt)
            ++stopAttempt
        }
        val timeout = (CANCEL_TIMEOUT_MS - (now() - requestedAt)).coerceAtLeast(0L)
        val abortJob = scope.launch {
            val stillCurrent = synchronized(lock) { state.value.isCancelling(turn, deleted) && stopAttempt == attempt }
            if (!stillCurrent) return@launch
            val result = runCatching { abort() }
            if (!result.getOrDefault(false)) {
                if (onRefused == null) endCancelling(turn, attempt)
                else if (currentCoroutineContext().isActive && endCancelling(turn, attempt, operationKey)) onRefused()
            }
            result.exceptionOrNull()?.let(::rethrowAbortFailure)
        }
        scope.launch {
            delay(timeout)
            if (abortJob.isActive) abortJob.cancel()
            endCancelling(turn, attempt)
        }
    }

    /**
     * Close only a captured exact identity, retaining terminal-before-start and retired fences.
     * [ActiveTurnTerminalKind.Detached] is [detach]: it closes presence without retiring the identity.
     */
    fun terminate(turn: ActiveTurnIdentity, kind: ActiveTurnTerminalKind) {
        synchronized(lock) {
            when {
                deleted -> Unit
                kind == ActiveTurnTerminalKind.Detached -> detach(turn)
                else -> close(turn, kind)
            }
        }
    }

    /**
     * Close presence for a turn this client can no longer follow (its stream was lost, or the host
     * stopped watching it) without claiming the turn ended: the identity is not retired, so a later
     * host report of the same turn reopens it.
     */
    fun detach(turn: ActiveTurnIdentity) {
        synchronized(lock) {
            if (!state.value.isActive(turn, deleted)) return
            clearDetails()
            attachment += 1
            stopAttempt += 1
            detached = turn
            mutableOutcome.value = ActiveTurnTerminalKind.Detached
            publish(state.value.copy(phase = ActiveTurnPhase.Idle, activeTool = null, subagentCount = 0,
                startedAtEpochMs = null), ActiveTurnBoundary.Terminal)
        }
    }

    /** Verified deletion tombstones this lifecycle permanently. */
    fun delete() {
        synchronized(lock) {
            deleted = true
            mutableOutcome.value = ActiveTurnTerminalKind.Deleted
            state.value.identity()?.let(retired::add)
            clearDetails()
            publish(state.value, ActiveTurnBoundary.Delete)
        }
    }

    /**
     * Only the current Stop attempt may end its own cancellation. A [refused] operation
     * gives the displayed reply back, in the phase its approvals and tools imply now; true when it did.
     */
    private fun endCancelling(turn: ActiveTurnIdentity, attempt: Long, refused: String? = null): Boolean {
        return synchronized(lock) {
            if (stopAttempt != attempt || !state.value.isCancelling(turn, deleted)) return@synchronized false
            if (refused == null) {
                close(turn, ActiveTurnTerminalKind.LocalClear)
                return@synchronized false
            }
            if (!operations.remove(refused)) return@synchronized false
            stopAttempt += 1
            mutableState.value = state.value.copy(phase = requests.phase(tools.isNotEmpty()))
            true
        }
    }

    private fun close(turn: ActiveTurnIdentity, kind: ActiveTurnTerminalKind) {
        if (!retired.add(turn)) return
        if (detached == turn) detached = null
        val applies = state.value.matches(turn) || state.value.runId == null
        if (applies) {
            clearDetails()
            mutableOutcome.value = kind
        }
        publish(state.value.copy(runId = turn.runId, turnId = turn.turnId), ActiveTurnBoundary.Terminal)
        if (applies && kind == ActiveTurnTerminalKind.Deleted) delete()
    }

    private val clearDetails = {
        tools.clear()
        requests.clear()
        operations.clear()
    }

    private fun publish(candidate: ActiveTurnState, boundary: ActiveTurnBoundary) {
        mutableState.value = arbitrateActiveTurn(state.value, candidate, boundary)
    }

    private companion object {
        const val CANCEL_TIMEOUT_MS = 30_000L
    }
}

private class ActiveTurnRequests {
    private val pending = mutableMapOf<ToolApprovalId, ActiveTurnApproval>()
    private val submitting = mutableSetOf<ToolApprovalId>()
    private val resolved = mutableSetOf<ToolApprovalId>()

    fun register(approval: ActiveTurnApproval): Boolean {
        if (approval.requestId in resolved || approval.requestId in pending) return false
        pending[approval.requestId] = approval
        return true
    }

    fun reserve(requestId: ToolApprovalId): ActiveTurnApproval? {
        val request = pending[requestId] ?: return null
        if (!submitting.add(requestId)) return null
        return request
    }

    fun resolve(requestId: ToolApprovalId): ToolCallId? {
        val request = pending.remove(requestId) ?: return null
        resolved.add(requestId)
        return request.toolCallId
    }

    fun release(requestId: ToolApprovalId) {
        submitting.remove(requestId)
    }

    fun phase(hasTools: Boolean): ActiveTurnPhase = when {
        pending.isNotEmpty() -> ActiveTurnPhase.AwaitingInput
        hasTools -> ActiveTurnPhase.ToolExecuting
        else -> ActiveTurnPhase.Thinking
    }

    fun clear() {
        pending.clear()
        submitting.clear()
        resolved.clear()
    }
}

private fun ActiveTurnState.isActive(turn: ActiveTurnIdentity, deleted: Boolean): Boolean {
    return !deleted && matches(turn) && phase != ActiveTurnPhase.Idle
}

private fun ActiveTurnState.matches(turn: ActiveTurnIdentity): Boolean {
    return runId == turn.runId && turnId == turn.turnId
}

/** An approved tool runs on; a denied one never will. */
private fun MutableMap<String, String?>.applyAnswer(tool: ToolCallId, approved: Boolean) {
    if (approved) getOrPut(tool.value) { null } else remove(tool.value)
}

/** Exact captured identity, absent only before a turn has been established. */
fun ActiveTurnState.identity(): ActiveTurnIdentity? {
    val run = runId ?: return null
    val turn = turnId ?: return null
    return ActiveTurnIdentity(run, turn)
}

private fun rethrowAbortFailure(failure: Throwable) {
    when (failure) {
        is CancellationException -> throw failure
        is Exception -> Unit
        else -> throw failure
    }
}

private fun ActiveTurnState.isCancelling(turn: ActiveTurnIdentity, deleted: Boolean): Boolean {
    return isActive(turn, deleted) && phase == ActiveTurnPhase.Cancelling
}

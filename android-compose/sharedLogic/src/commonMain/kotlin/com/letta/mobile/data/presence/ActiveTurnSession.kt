package com.letta.mobile.data.presence

import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.model.Run
import com.letta.mobile.data.runtime.TurnFailureNotices
import com.letta.mobile.data.runtime.terminalReasonKind
import com.letta.mobile.runtime.RunId
import com.letta.mobile.runtime.RuntimeEventPayload
import com.letta.mobile.runtime.RuntimeRunStatus
import com.letta.mobile.runtime.ToolApprovalDecisionValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** Session lifetime binding: retains exact shared owners across presentation recreation. */
class ActiveTurnSession(
    private val scope: CoroutineScope,
    private val onLocalClear: (ConversationId) -> Unit = {},
    private val now: () -> Long = { kotlin.time.Clock.System.now().toEpochMilliseconds() },
    private val readRuns: (suspend (ConversationId, AgentId, RunId?) -> List<Run>)? = null,
) : AutoCloseable {
    /** Bound by the session graph before the first owner is created. Standalone clients retain recovery. */
    internal var legacyRunRecovery: Flow<Boolean> = flowOf(true)

    private var closed = false
    private val lock = kotlinx.atomicfu.locks.SynchronizedObject()
    private val collectorJobs = mutableListOf<Job>()
    private val approvalJobs = mutableListOf<Job>()
    private val registries = mutableSetOf<ConversationRunRegistry>()
    private val deleted = mutableSetOf<ConversationId>()
    private val owners = mutableMapOf<ConversationId, ActiveTurnCoordinator>()
    private val openTools = mutableMapOf<Pair<ConversationId, ActiveTurnIdentity>, LinkedHashMap<String, String>>()
    private val bindings = SessionRunBindings()
    /** Turns this owner shows only through the host's reports: their stream is gone, or this client never had it. */
    private val hostFollowed = mutableSetOf<Pair<ConversationId, ActiveTurnIdentity>>()
    private val acknowledgedAnswers = mutableMapOf<Triple<ConversationId, ActiveTurnIdentity, String>, Boolean>()
    private val snapshots = MutableStateFlow<Map<ConversationId, ActiveTurnState>>(emptyMap())
    /** Complete owner snapshots, keyed by verified conversation identity. */
    val states = snapshots.asStateFlow()
    /** Outcome metadata remains readable while a retired session's final observer drains. */
    val outcomes: Map<ConversationId, ActiveTurnTerminalKind?>
        get() = kotlinx.atomicfu.locks.synchronized(lock) { owners.mapValues { it.value.outcome.value } }

    /** Resolve the retained owner, rejecting ambiguous defaults and foreign agent rebinding. */
    fun owner(conversationId: ConversationId, agentId: AgentId): ActiveTurnCoordinator {
        return kotlinx.atomicfu.locks.synchronized(lock) {
            check(!closed) { "Active turn session retired" }
            require(conversationId.value != com.letta.mobile.data.model.IdFormats.DEFAULT_CONVERSATION_ID) {
                "Default conversation requires verified resolution"
            }
            val known = owners[conversationId]
            require(known == null || known.state.value.agentId == agentId) { "Conversation belongs to another agent" }
            owners.getOrPut(conversationId) { createOwner(conversationId, agentId) }
        }
    }

    private fun createOwner(conversation: ConversationId, agent: AgentId): ActiveTurnCoordinator {
        val owner = ActiveTurnCoordinator(conversation, agent, scope, now)
        owners[conversation] = owner
        if (conversation in deleted) owner.delete()
        collectorJobs += scope.launch(start = CoroutineStart.UNDISPATCHED) {
            owner.state.collect { turn ->
                snapshots.update { it + (conversation to turn) }
                if (owner.outcome.value == ActiveTurnTerminalKind.LocalClear && owner.state.value == turn) {
                    onLocalClear(conversation)
                }
            }
        }
        if (readRuns != null) collectorJobs += watchLegacyRun(owner)
        return owner
    }

    private fun watchLegacyRun(owner: ActiveTurnCoordinator): Job = scope.launch {
        combine(legacyRunRecovery, owner.state) { legacy, state ->
            state.identity()?.takeIf { legacy && state.phase != ActiveTurnPhase.Idle }
        }.distinctUntilChanged().collectLatest { turn ->
            if (turn != null) {
                while (true) {
                    kotlinx.coroutines.delay(RECONCILE_INTERVAL_MS)
                    reconcileIfActive(owner)
                }
            }
        }
    }

    /** One session projection covers background turns even when no presentation is attached. */
    fun bindRegistry(registry: ConversationRunRegistry): Unit = kotlinx.atomicfu.locks.synchronized(lock) {
        if (!registries.add(registry)) return
        collectorJobs += scope.launch(start = CoroutineStart.UNDISPATCHED) {
            states.collect { turns ->
                turns.values.forEach { turn -> registry.bindActiveTurn(owner(turn.conversationId, turn.agentId)) }
            }
        }
    }

    /** Introduce an explicitly correlated start within this session. */
    fun start(conversationId: ConversationId, agentId: AgentId, turn: ActiveTurnIdentity) {
        val owner = owner(conversationId, agentId)
        owner.start(turn)
        refresh(owner)
    }

    /**
     * Close only the captured identity and release its tool bookkeeping. [ActiveTurnTerminalKind.Detached] closes presence
     * without retiring the identity: the host may still run that turn.
     */
    fun terminate(conversationId: ConversationId, turn: ActiveTurnIdentity, kind: ActiveTurnTerminalKind) {
        owners[conversationId]?.let { owner ->
            owner.terminate(turn, kind)
            refresh(owner)
        }
        openTools.remove(conversationId to turn)
        if (kind != ActiveTurnTerminalKind.Detached) hostFollowed.remove(conversationId to turn)
    }

    /**
     * The host's record of one turn of [conversationId], keyed by its journal turn id, which is the sending client's logical
     * run: a client's own prompt resolves to the identity its stream started, and a recycled server run never names an
     * earlier turn. A running report starts the turn, or reopens the identity this owner detached from; while another turn
     * runs here, a report of a different turn changes nothing (it is stale, or not this client's to show). The
     * report's server run is bound when the report (re)starts the turn, when the turn has none yet, or when the turn is
     * followed only through these reports; a live stream names its own runs. An ending report closes only that turn.
     */
    fun onHostTurn(conversationId: ConversationId, agentId: AgentId, report: ActiveTurnHostReport) {
        kotlinx.atomicfu.locks.synchronized(lock) {
            val (key, run) = report.keys() ?: return
            if (!acceptsScope(conversationId, agentId)) return
            val owner = owner(conversationId, agentId)
            val known = bindings.known(conversationId, key)
            report.ended?.let { ended ->
                known?.let { turn -> terminate(conversationId, turn, ended) }
                return
            }
            val current = owner.state.value
            if (current.isRunning() && current.identity() != known) return
            val turn = bindings.logical(conversationId, key)
            val scoped = conversationId to turn
            val shown = matchesActiveTurn(current, turn)
            if (bindsHostRun(shown, scoped in hostFollowed, scoped in bindings.serverRuns.value)) {
                bindings.bindServer(conversationId, turn, run)
            }
            owner.start(turn)
            // A turn this record (re)starts has no live stream here; a retired identity stays retired either way.
            if (!shown) hostFollowed += scoped
            refresh(owner)
        }
    }

    /** Uncorrelated frames never select a current identity on callback arrival. */
    fun onEvent(event: ActiveTurnRuntimeEvent) {
        kotlinx.atomicfu.locks.synchronized(lock) {
            val (conversationId, agentId, payload) = event
            if (!acceptsScope(conversationId, agentId)) return
            val run = event.runId?.value?.takeIf(String::isNotBlank) ?: return
            val server = event.serverRunId?.value?.takeIf(String::isNotBlank)
            val turn = bindings.resolveTurn(conversationId, run, server) ?: return
            val owner = owner(conversationId, agentId)
            if (server != null) bindings.bindServer(conversationId, turn, server)
            if (!acceptsProgress(owner.state.value, turn, payload)) return
            applyEvent(event, turn, owner)
            refresh(owner)
        }
    }

    private fun acceptsScope(conversationId: ConversationId, agentId: AgentId): Boolean {
        return when {
            closed -> false
            conversationId in deleted -> false
            conversationId.value == com.letta.mobile.data.model.IdFormats.DEFAULT_CONVERSATION_ID -> false
            else -> owners[conversationId]?.state?.value?.agentId?.let { it == agentId } ?: true
        }
    }

    private fun applyEvent(event: ActiveTurnRuntimeEvent, turn: ActiveTurnIdentity, owner: ActiveTurnCoordinator) {
        val (conversationId, _, payload) = event
        val toolScope = conversationId to turn
        when (payload) {
            is RuntimeEventPayload.RunLifecycleChanged -> lifecycle(event, turn, payload)
            is RuntimeEventPayload.ToolCallObserved -> {
                openTools.getOrPut(toolScope, ::linkedMapOf)[payload.toolCallId.value] = payload.toolName.value
                owner.progress(turn, openTools.getValue(toolScope))
            }
            is RuntimeEventPayload.ToolReturnObserved -> {
                openTools[toolScope]?.remove(payload.toolCallId.value)
                owner.progress(turn, openTools[toolScope].orEmpty())
            }
            is RuntimeEventPayload.ApprovalRequested -> owner.awaitApproval(turn, ActiveTurnApproval(
                payload.request.approvalId, payload.request.callId,
            ) { answer -> kotlinx.atomicfu.locks.synchronized(lock) {
                acknowledgedAnswers.remove(Triple(conversationId, turn, payload.request.approvalId.value)) == answer
            } })
            is RuntimeEventPayload.ApprovalResolved -> {
                approvalJobs += scope.launch {
                    // Transport acceptance is the authority; rendering/submitting a card never resolves it optimistically.
                    val approved = payload.decision.decision == ToolApprovalDecisionValue.Approved
                    kotlinx.atomicfu.locks.synchronized(lock) {
                        acknowledgedAnswers[Triple(conversationId, turn, payload.decision.approvalId.value)] = approved
                    }
                    owner.submitApproval(turn, payload.decision.approvalId, approved)
                    refresh(owner)
                }
            }
            else -> Unit // Timeline, typing and transport loss are not activity boundaries.
        }
    }

    /** The coordinator owns the cancellation deadline; only this captured key can release the wait. */
    suspend fun serverRunId(conversationId: ConversationId, turn: ActiveTurnIdentity): String? {
        val owner = kotlinx.atomicfu.locks.synchronized(lock) { owners[conversationId] } ?: return null
        return bindings.serverRuns.combine(owner.state) { runs, current ->
            runs[conversationId to turn] to matchesActiveTurn(current, turn)
        }.first { it.first != null || !it.second }.takeIf { it.second }?.first
    }

    private fun refresh(owner: ActiveTurnCoordinator) {
        val state = owner.state.value
        snapshots.update { it + (state.conversationId to state) }
    }

    /** Reconcile an exact captured identity before a recreated presentation can read it. */
    suspend fun reconcile(conversation: ConversationId, agent: AgentId) {
        val read = readRuns ?: return
        if (kotlinx.atomicfu.locks.synchronized(lock) { conversation in deleted }) return
        val owner = owner(conversation, agent)
        val captured = owner.state.value
        val identity = captured.identity()
        val server = kotlinx.atomicfu.locks.synchronized(lock) {
            identity?.takeUnless { captured.phase == ActiveTurnPhase.Idle }?.let { bindings.serverRuns.value[conversation to it] }
        }?.let(::RunId)
        // An active turn is read only by its server run, and the run store behind run.get never holds an
        // App Server run: that turn's own events are its only authority.
        if (server?.isAppServerRunId() ?: (captured.phase != ActiveTurnPhase.Idle)) return
        // A read that fails (the host no longer has the run, or cannot be reached) is not evidence of
        // a terminal, and it must not reach the caller: a presentation reconciles as it is recreated.
        val runs = runCatching { read(conversation, agent, server) }.getOrElse { failure ->
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            return
        }
        kotlinx.atomicfu.locks.synchronized(lock) {
            // Progress of the same turn cannot invalidate authoritative closure; replacement identity does.
            val currentRun = identity?.let { bindings.serverRuns.value[conversation to it] }
            val stillBound = server == null || currentRun == server.value
            if (stillBound && owner.state.value.identity() == identity) applyReconciledRuns(captured, server, runs)
        }
    }

    /** Verified deletion fences every later event in this session. */
    fun delete(conversation: ConversationId) = kotlinx.atomicfu.locks.synchronized(lock) {
        deleted.add(conversation)
        owners[conversation]?.let { owner -> owner.delete(); refresh(owner) }
    }

    private companion object {
        const val RECONCILE_INTERVAL_MS = 5_000L
    }

    override fun close() = kotlinx.atomicfu.locks.synchronized(lock) {
        closed = true
        registries.forEach { registry -> owners.values.forEach(registry::unbindActiveTurn) }
        collectorJobs.forEach(Job::cancel)
        approvalJobs.forEach(Job::cancel)
    }
}

/**
 * Correlated runtime event within a trusted backend generation.
 * @property conversationId Verified conversation scope.
 * @property agentId Verified conversation owner.
 * @property payload Runtime boundary or detail.
 * @property runId Stable command identity, including the interval before server correlation.
 * @property serverRunId Exact server identity when established; never a current-focus fallback.
 */
data class ActiveTurnRuntimeEvent(
    val conversationId: ConversationId,
    val agentId: AgentId,
    val payload: RuntimeEventPayload,
    val runId: RunId? = null,
    val serverRunId: RunId? = null,
)

/**
 * The host's record of one turn, as the owner reads it.
 * @property logicalRunId The journal's turn id: the sending client's logical run for the turn, never a server run.
 * @property serverRunId The turn's newest server run: the run an abort names.
 * @property ended Null while the host runs the turn, else how it ended; [ActiveTurnTerminalKind.Detached] when the host
 *   stopped watching it.
 */
data class ActiveTurnHostReport(
    val logicalRunId: RunId,
    val serverRunId: RunId,
    val ended: ActiveTurnTerminalKind?,
)

private fun acceptsProgress(current: ActiveTurnState, turn: ActiveTurnIdentity, payload: RuntimeEventPayload): Boolean {
    return payload is RuntimeEventPayload.RunLifecycleChanged || matchesActiveTurn(current, turn)
}

private fun matchesActiveTurn(current: ActiveTurnState, turn: ActiveTurnIdentity): Boolean {
    return current.startedAtEpochMs != null && current.identity() == turn
}


private fun ActiveTurnSession.lifecycle(
    event: ActiveTurnRuntimeEvent,
    turn: ActiveTurnIdentity,
    change: RuntimeEventPayload.RunLifecycleChanged,
) {
    val (conversationId, agentId) = event
    when (change.status) {
        RuntimeRunStatus.Started -> start(conversationId, agentId, turn)
        RuntimeRunStatus.Running -> Unit
        RuntimeRunStatus.Completed -> terminate(conversationId, turn, ActiveTurnTerminalKind.Finished)
        // This client lost its stream; the host keeps running the turn, so presence detaches instead of ending it.
        RuntimeRunStatus.Failed -> terminate(
            conversationId, turn,
            if (change.lostConnection()) ActiveTurnTerminalKind.Detached else ActiveTurnTerminalKind.Failed,
        )
        RuntimeRunStatus.Cancelled -> terminate(conversationId, turn, ActiveTurnTerminalKind.Cancelled)
    }
}

/** The report's journal turn id and server run, when both are named. */
private fun ActiveTurnHostReport.keys(): Pair<String, String>? =
    logicalRunId.value.takeIf(String::isNotBlank)?.let { key -> serverRunId.value.takeIf(String::isNotBlank)?.let { key to it } }

private fun ActiveTurnState.isRunning(): Boolean = identity()?.let { matchesActiveTurn(this, it) } == true

/** A host report binds its run when it (re)starts the turn, the turn has no run yet, or only host reports follow it. */
private fun bindsHostRun(shown: Boolean, hostFollowed: Boolean, bound: Boolean): Boolean = !shown || hostFollowed || !bound

private fun RuntimeEventPayload.RunLifecycleChanged.lostConnection(): Boolean =
    terminalReasonKind(reason) == TurnFailureNotices.CONNECTION_LOST_KIND

/** One session's logical identities and exact server bindings. The session lock serializes writes. */
private class SessionRunBindings {
    // A server-only frame is usable only while that id has named exactly one logical turn.
    private val serverAliases = mutableMapOf<Pair<ConversationId, String>, ActiveTurnIdentity?>()
    private val logicalTurns = mutableMapOf<Pair<ConversationId, String>, ActiveTurnIdentity>()
    val serverRuns = MutableStateFlow<Map<Pair<ConversationId, ActiveTurnIdentity>, String>>(emptyMap())

    fun known(conversation: ConversationId, run: String) = logicalTurns[conversation to run]

    fun logical(conversation: ConversationId, run: String) =
        logicalTurns.getOrPut(conversation to run) { ActiveTurnIdentity(run, "runtime:$run") }

    fun resolveTurn(conversation: ConversationId, run: String, server: String?): ActiveTurnIdentity? {
        val key = conversation to run
        logicalTurns[key]?.let { return it }
        // A reconnect can emit only the server id. It must still be bound, and cannot be
        // ambiguous after a restart. A new logical command never resolves via its server id.
        if ((server == null || server == run) && key in serverAliases) {
            return serverAliases[key]?.takeIf { serverRuns.value[conversation to it] == run }
        }
        return logical(conversation, run)
    }

    fun bindServer(conversation: ConversationId, turn: ActiveTurnIdentity, server: String) {
        val key = conversation to server
        serverAliases[key] = if (key in serverAliases && serverAliases[key] != turn) null else turn
        serverRuns.update { it + ((conversation to turn) to server) }
    }
}

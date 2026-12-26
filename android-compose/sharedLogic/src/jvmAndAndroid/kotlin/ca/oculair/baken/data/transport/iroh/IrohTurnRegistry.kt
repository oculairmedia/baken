package ca.oculair.baken.data.transport.iroh

import ca.oculair.baken.data.runtime.AppServerTurnEngine
import ca.oculair.baken.data.transport.api.RedialWhileTurnActive
import ca.oculair.baken.data.transport.api.TurnStopOutcome
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.selects.select
import java.util.concurrent.ConcurrentHashMap

/** Per-turn state shared between streaming send jobs, observer ingest, and cancellation. */
class IrohActiveTurn(request: IrohTurnRequest) {
    val token = request.token
    /** Outbound command identity retained when the server promotes the synthetic run. */
    val logicalRunId = request.localMessageId?.value ?: request.token.turnId.value
    private val runIdRef = atomic(request.runId.value)
    private val terminalClaimed = atomic<IrohTerminalSource?>(null)

    /** Completes when a single terminal is emitted or the turn is retired. */
    val terminalReached = CompletableDeferred<IrohTerminalStatus>()

    @Volatile
    var job: Job? = null

    private val agent = request.agentId
    val conversationId: String get() = token.conversationId.value
    val turnId: String get() = token.turnId.value
    val agentId: String get() = agent.value
    val runId: String get() = runIdRef.value
    val hasTerminal: Boolean get() = terminalClaimed.value != null

    /**
     * Whether a redial must announce this turn for recovery: it has no terminal and no running
     * send job. a running send job is the engine's turn, which survives the
     * redial on its own (it waits out the reconnect grace), so it is not announced as well.
     */
    val needsRedialRecovery: Boolean get() = !hasTerminal && job?.isActive != true
    val terminalSource: IrohTerminalSource? get() = terminalClaimed.value

    fun promoteRunId(promotion: IrohRunPromotion): Boolean {
        if (promotion.token != token) return false
        val candidate = promotion.runId.value
        if (candidate.isBlank()) return false
        if (candidate.isIrohSyntheticRunId()) return false
        while (true) {
            val current = runIdRef.value
            if (!current.isIrohSyntheticRunId() || current == candidate) return false
            if (runIdRef.compareAndSet(current, candidate)) {
                serverRunBound.complete(IrohRunId(candidate))
                return true
            }
        }
    }

    /** Completes with this turn's own server run id once one has been bound to it. */
    private val serverRunBound = CompletableDeferred<IrohRunId>().also { bound ->
        request.runId.takeUnless { it.value.isIrohSyntheticRunId() }?.let(bound::complete)
    }

    /**
     * This turn's own server run id once the server binds one, or null when the turn ends first.
     * Never another turn's run: the id is only ever promoted through this turn's token.
     */
    internal suspend fun awaitServerRunIdOrEnd(): IrohRunId? = select {
        serverRunBound.onAwait { it }
        terminalReached.onAwait { null }
    }

    // Stop follows the engine that actually starts this turn, even if its route is later replaced.
    internal val dispatchEngine = CompletableDeferred<AppServerTurnEngine>()

    internal suspend fun awaitEngineOrEnd(): AppServerTurnEngine? = select {
        terminalReached.onAwait { null }
        dispatchEngine.onAwait { it }
    }

    private val outputHidden = atomic(false)
    private val stopClaimed = atomic(false)

    /** A Stop was pressed for this turn: its output is no longer shown, only its lifecycle. */
    internal val stopRequested: Boolean get() = outputHidden.value

    /** How this turn's Stop ended; completed once by the coroutine of the Stop that claimed it. */
    internal val stopOutcome = CompletableDeferred<TurnStopOutcome>()

    /** Stops showing this turn's output; any Stop path may call it, any number of times. */
    internal fun hideOutput() {
        outputHidden.value = true
    }

    /** Hides the output and claims this turn's Stop; true for the first claim only. */
    internal fun claimStop(): Boolean {
        hideOutput()
        return stopClaimed.compareAndSet(expect = false, update = true)
    }

    fun tryClaimTerminal(source: IrohTerminalSource): Boolean =
        terminalClaimed.compareAndSet(expect = null, update = source)

    private val sessionLost = atomic(false)

    /**
     * The session this turn ran on is gone. Its run may still be going on
     * the server, so once retired the run stays open to the observer instead of being fenced.
     */
    val cutOffBySessionLoss: Boolean get() = sessionLost.value

    fun markCutOffBySessionLoss() {
        sessionLost.value = true
    }
}

internal sealed interface IrohTryStartResult {
    data class Started(val turn: IrohActiveTurn) : IrohTryStartResult
    data class Busy(val activeTurn: IrohActiveTurn, val rejectedToken: IrohTurnToken) : IrohTryStartResult
}

/**
 * Atomic ownership registry for active Iroh turns and their auxiliary lifecycle state.
 * All operations identify a turn by its immutable value objects, preventing unrelated
 * conversations from affecting each other's send jobs, terminals, or frame ownership.
 */
internal class IrohTurnRegistry() {
    private var clock: () -> Long = kotlin.time.TimeSource.Monotonic.markNow().let { origin ->
        { origin.elapsedNow().inWholeMilliseconds }
    }

    internal constructor(clock: () -> Long) : this() {
        this.clock = clock
    }
    private val activeTurns = ConcurrentHashMap<String, IrohActiveTurn>()
    private val activeSendJobs = ConcurrentHashMap<String, Job>()
    private val frameOwnership = ConcurrentHashMap<String, IrohFrameOwner>()
    private val recentlyRetiredRuns = ConcurrentHashMap<String, Long>()
    private val recentlyRetiredTurns = ConcurrentHashMap<String, Long>()
    /** Per conversation, the last retired local turn's logical id and when it retired. */
    private val retiredLocalTurns = ConcurrentHashMap<String, Pair<String, Long>>()
    private val interruptedTurns = ConcurrentHashMap<String, RedialWhileTurnActive>()

    fun tryStart(request: IrohTurnRequest): IrohTryStartResult {
        val newTurn = IrohActiveTurn(request)
        var busy: IrohActiveTurn? = null
        activeTurns.compute(request.token.conversationId.value) { _, existing ->
            if (existing != null && !existing.terminalReached.isCompleted) {
                busy = existing
                existing
            } else {
                newTurn
            }
        }
        if (busy == null) retiredLocalTurns.remove(request.token.conversationId.value)
        return busy?.let { IrohTryStartResult.Busy(it, request.token) }
            ?: IrohTryStartResult.Started(newTurn)
    }

    fun registerSendJob(registration: IrohSendJobRegistration) {
        activeSendJobs[registration.conversationId.value] = registration.job
    }

    fun unregisterSendJob(registration: IrohSendJobRegistration): Boolean =
        activeSendJobs.remove(registration.conversationId.value, registration.job)

    fun removeSendJob(conversationId: IrohConversationId): Job? = activeSendJobs.remove(conversationId.value)
    fun getSendJob(conversationId: IrohConversationId): Job? = activeSendJobs[conversationId.value]
    fun getActiveTurn(conversationId: IrohConversationId): IrohActiveTurn? = activeTurns[conversationId.value]

    fun hasActiveTurn(conversationId: IrohConversationId): Boolean =
        activeTurns[conversationId.value]?.terminalReached?.isCompleted == false

    val hasAnyActiveTurn: Boolean
        get() = activeTurns.values.any { !it.terminalReached.isCompleted }

    fun concurrentTurns(excludingConversationId: IrohConversationId): List<IrohActiveTurn> =
        activeTurns.values.filter { it.token.conversationId != excludingConversationId && !it.hasTerminal }

    fun promoteRunId(promotion: IrohRunPromotion): Boolean =
        getActiveTurn(promotion.token.conversationId)?.promoteRunId(promotion) == true

    /**
     * Reserves the exactly-once terminal slot without making the turn inactive.
     * The owner must emit its frame before calling [retireClaimed], so observers
     * cannot see a drained registry before the winning terminal is observable.
     */
    fun claimTerminal(publication: IrohTerminalPublication): Boolean =
        publication.turn.tryClaimTerminal(publication.source)

    fun finish(token: IrohTurnToken): Boolean {
        val turn = getActiveTurn(token.conversationId) ?: return false
        if (turn.token != token) return false
        val removed = activeTurns.remove(token.conversationId.value, turn)
        if (removed) frameOwnership.remove(token.conversationId.value)
        return removed
    }

    fun isRetiredRun(runId: IrohRunId): Boolean {
        val retiredAt = recentlyRetiredRuns[runId.value] ?: return false
        val valid = clock() - retiredAt <= RETIRED_RUN_TTL_MS
        if (!valid) recentlyRetiredRuns.remove(runId.value, retiredAt)
        return valid
    }

    /**
     * Whether an observer-stream frame for [conversationId] is the tail of the
     * local turn the engine already retired there. The observer stream carries its own copy of a local
     * turn's frames, and that copy can arrive after the engine published the terminal.
     *
     * A frame stamped with a turn id is the tail when the id is the retired turn's own. An unstamped
     * terminal (stop_reason with no run id) is the tail at most once per retirement: it consumes the
     * marker, so a later turn the App Server starts by itself still ends.
     */
    internal fun claimRetiredLocalTurnTail(conversationId: IrohConversationId, wireTurnId: IrohTurnId?): Boolean {
        val retired = retiredLocalTurns[conversationId.value] ?: return false
        val (logicalTurnId, retiredAt) = retired
        if (clock() - retiredAt > RETIRED_RUN_TTL_MS) {
            retiredLocalTurns.remove(conversationId.value, retired)
            return false
        }
        if (wireTurnId != null) return wireTurnId.value == logicalTurnId
        return retiredLocalTurns.remove(conversationId.value, retired)
    }

    /** Other traffic reached [conversationId]: no later unstamped terminal belongs to the retired local turn. */
    internal fun forgetRetiredLocalTurn(conversationId: IrohConversationId) {
        retiredLocalTurns.remove(conversationId.value)
    }

    internal fun isRetiredTurn(turnId: IrohTurnId): Boolean {
        val retiredAt = recentlyRetiredTurns[turnId.value] ?: return false
        val valid = clock() - retiredAt <= RETIRED_RUN_TTL_MS
        if (!valid) recentlyRetiredTurns.remove(turnId.value, retiredAt)
        return valid
    }

    fun recordFrameOwnership(conversationId: IrohConversationId, turn: IrohActiveTurn?): FrameOwnershipResult {
        val owner = if (turn == null) IrohFrameOwner.Observer else IrohFrameOwner.Engine
        val previous = frameOwnership.put(conversationId.value, owner)
        return if (previous != null && previous != owner) FrameOwnershipResult.Switched(previous, owner)
        else FrameOwnershipResult.Unchanged(owner)
    }

    fun clearFrameOwnership(conversationId: IrohConversationId) {
        frameOwnership.remove(conversationId.value)
    }

    fun rememberInterruptedTurns() {
        activeTurns.values.filter(IrohActiveTurn::needsRedialRecovery).forEach { turn ->
            interruptedTurns[turn.token.conversationId.value] = RedialWhileTurnActive(
                agentId = turn.agentId,
                conversationId = turn.token.conversationId.value,
                turnId = turn.token.turnId.value,
                runId = turn.runId,
            )
        }
    }

    fun clearInterruptedTurns() = interruptedTurns.clear()
    fun getInterruptedTurn(conversationId: IrohConversationId): RedialWhileTurnActive? = interruptedTurns[conversationId.value]
    fun removeInterruptedTurn(conversationId: IrohConversationId): RedialWhileTurnActive? = interruptedTurns.remove(conversationId.value)
    fun removeInterruptedTurn(conversationId: IrohConversationId, recovery: RedialWhileTurnActive): Boolean =
        interruptedTurns.remove(conversationId.value, recovery)
    fun interruptedTurnsSnapshot(): List<RedialWhileTurnActive> = interruptedTurns.values.toList()
    fun activeTurnsSnapshot(): List<IrohActiveTurn> = activeTurns.values.toList()

    /**
     * Claims every currently active turn for disconnect before its job is cancelled.
     * This prevents a cancelled job's completion handler from removing the turn before
     * disconnect has emitted its deterministic terminal.
     */
    fun claimDisconnectTerminals(): List<IrohActiveTurn> =
        activeTurns.values.filter { it.tryClaimTerminal(IrohTerminalSource.Disconnect) }

    fun cancelSendJobs() {
        activeSendJobs.values.forEach(Job::cancel)
        activeSendJobs.clear()
    }

    /** Retires a terminal that was claimed by [claimDisconnectTerminals]. */
    fun retireClaimed(publication: IrohTerminalPublication): Boolean {
        if (publication.turn.terminalSource != publication.source) return false
        retire(publication)
        return true
    }

    fun clear() {
        interruptedTurns.clear()
        recentlyRetiredRuns.clear()
        recentlyRetiredTurns.clear()
        retiredLocalTurns.clear()
        frameOwnership.clear()
        cancelSendJobs()
        activeTurns.values.forEach { it.terminalReached.complete(IrohTerminalStatus("disconnected")) }
        activeTurns.clear()
    }

    fun allSendJobEntries(): List<IrohSendJobRegistration> = activeSendJobs.entries.map {
        IrohSendJobRegistration(IrohConversationId(it.key), it.value)
    }

    fun activeTurnsCount(): Int = activeTurns.size
    fun activeSendJobsCount(): Int = activeSendJobs.size

    fun snapshotForTest(conversationId: IrohConversationId): IrohTurnSnapshot? =
        getActiveTurn(conversationId)?.let(IrohTurnSnapshot::from)

    private fun retire(publication: IrohTerminalPublication) {
        val turn = publication.turn
        val conversationId = turn.token.conversationId
        if (interruptedTurns[conversationId.value]?.turnId == turn.token.turnId.value) {
            interruptedTurns.remove(conversationId.value)
        }
        frameOwnership.remove(conversationId.value)
        // letta-mobile-qygvv.16: a run cut off by session loss may still be running on the
        // server; after the redial the observer re-attaches to it instead of dropping its frames.
        if (!turn.cutOffBySessionLoss) {
            rememberRetiredRun(IrohRunId(turn.runId))
            rememberRetiredTurn(turn.token.turnId)
            retiredLocalTurns[conversationId.value] = turn.logicalRunId to clock()
        }
        activeTurns.remove(conversationId.value, turn)
        turn.terminalReached.complete(publication.status)
    }

    private fun rememberRetiredRun(runId: IrohRunId) {
        if (runId.value.isBlank()) return
        val now = clock()
        recentlyRetiredRuns.entries.removeIf { now - it.value > RETIRED_RUN_TTL_MS }
        recentlyRetiredRuns[runId.value] = now
    }

    private fun rememberRetiredTurn(turnId: IrohTurnId) {
        if (turnId.value.isBlank()) return
        val now = clock()
        recentlyRetiredTurns.entries.removeIf { now - it.value > RETIRED_RUN_TTL_MS }
        recentlyRetiredTurns[turnId.value] = now
    }

    sealed interface FrameOwnershipResult {
        data class Unchanged(val current: IrohFrameOwner) : FrameOwnershipResult
        data class Switched(val from: IrohFrameOwner, val to: IrohFrameOwner) : FrameOwnershipResult
    }

    data class IrohTurnSnapshot(
        val token: IrohTurnToken,
        val turnId: IrohTurnId,
        val runId: IrohRunId,
        val hasTerminal: Boolean,
        val isTerminalCompleted: Boolean,
    ) {
        companion object {
            fun from(turn: IrohActiveTurn) = IrohTurnSnapshot(
                token = turn.token,
                turnId = turn.token.turnId,
                runId = IrohRunId(turn.runId),
                hasTerminal = turn.hasTerminal,
                isTerminalCompleted = turn.terminalReached.isCompleted,
            )
        }
    }

    companion object {
        const val RETIRED_RUN_TTL_MS = 5 * 60_000L
    }
}

package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.turn.TurnLeasePhase

import ca.oculair.baken.util.attr
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.util.Telemetry
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.atomicfu.update
import ca.oculair.baken.data.turn.TurnMachine
import ca.oculair.baken.data.turn.TurnMachine.Event
import ca.oculair.baken.data.turn.TurnScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The App Server's runtime key — `{agent_id, conversation_id}`.
 *
 * letta-code's App Server (0.29.9 / 0.29.12, `src/websocket/listener/runtime.ts`)
 * keeps a `conversationRuntimes` map with a per-conversation TurnLifecycle, queue
 * and pump, and `message-router.ts` routes `create_message` without any global
 * gate. The documented contract is therefore: AT MOST ONE active turn per
 * `{agent, conversation}` runtime, PARALLEL across runtimes. This key is the
 * client-side expression of that contract.
 */
data class TurnRuntimeKey(val agentId: String, val conversationId: String) {
    override fun toString(): String = "$agentId/$conversationId"
}

/**
 * ALL per-turn engine state for ONE runtime key.
 *
 * Previously every field here was a single process-wide slot on
 * [AppServerTurnEngine], so a turn on conversation B was rejected
 * ("iroh_turn_engine_busy") purely because conversation A held the one lease —
 * the transport and coordinator already kept separate state per conversation.
 *
 * Atomic fields are private and reached through accessors: kotlinx-atomicfu's
 * JVM transformer rejects an atomic field touched from another class.
 */
internal class TurnLeaseSlot(val key: TurnRuntimeKey) {
    private val stateRef = atomic(TurnMachine.State())
    private val jobs = atomic<Map<Long, Job>>(emptyMap())
    val state get() = stateRef.value

    fun apply(event: Event): TurnMachine.Step {
        while (true) {
            val before = state
            val step = TurnMachine.reduce(before, event)
            if (stateRef.compareAndSet(before, step.state)) {
                if (event is Event.Release) jobs.update { it - event.token }
                return step
            }
        }
    }

    val runIdGate = TurnRunIdGate(this)

    /** Authoritative turn boundaries for THIS key. */
    val boundaryGate = TurnBoundaryGate()

    /** Orders only the final placement retry enqueue and the abort marker for this runtime. */
    val retryEnqueue = Mutex()

    suspend fun beginAbort(token: Long): Boolean = retryEnqueue.withLock {
        lease?.token == token && boundaryGate.beginAbort(token)
    }

    /** Lease -> server run binding for THIS key. */
    val runBinding = TurnRunBinding()

    /**
     * A new turn lease starts collecting on this key: its run-id gate, boundary gate and run binding
     * all reset to it. run ids from before a mid-turn reassignment are superseded.
     */
    fun beginLease(token: Long, clientMessageId: String?) {
        boundaryGate.beginLease(token)
        runBinding.beginLease(token, clientMessageId)
    }

    var runtimeScope: AppServerRuntimeScope?
        get() = state.cachedScope?.let { AppServerRuntimeScope(it.agentId, it.conversationId, it.actingUserId) }
        set(value) {
            apply(Event.ScopeChanged(state.token, value?.let { TurnScope(it.agentId, it.conversationId, it.actingUserId) }))
        }

    private fun TurnMachine.State.leaseView(): TurnLease? = owner?.let { o ->
        TurnLease(token, o.runtimeId, o.agentId, o.conversationId, o.acquiredAtMs, phase, jobs.value[token], runId,
            generation, o.processRole, o.lastTerminal, o.lastTerminalSource, o.lastTerminalAtMs, o.lastTerminalSeq,
            o.lastTerminalScopeMatched, o.settleDeadlineMs, o.watchdogDeadlineMs, releaseReason)
    }

    var lease: TurnLease?
        get() = state.leaseView()
        set(value) { updateLease { value } }

    fun casLease(expect: TurnLease?, update: TurnLease?): Boolean {
        val before = state
        if (before.leaseView() != expect) return false
        val event = when {
            update == null -> Event.Release(before.token)
            expect == null -> Event.AcquireLease(update.token, update.connectionGeneration, update.metadata())
            else -> Event.PhaseChanged(update.token, update.phase)
        }
        val step = TurnMachine.reduce(before, event)
        if (step.state === before) return false
        if (expect == null && update?.ownerJob != null) jobs.update { it + (update.token to update.ownerJob) }
        val changed = stateRef.compareAndSet(before, step.state)
        if (!changed && expect == null && update != null) jobs.update { it - update.token }
        return changed
    }

    fun updateLease(block: (TurnLease?) -> TurnLease?) {
        while (true) {
            val before = state
            val previous = before.leaseView()
            val next = block(previous)
            if (next == previous) return
            if (next == null) { apply(Event.Release(before.token)); return }
            if (previous == null || previous.token != next.token) {
                if (previous != null) apply(Event.Release(previous.token))
                if (!casLease(null, next)) return
            }
            if (next.phase != state.phase) apply(Event.PhaseChanged(next.token, next.phase))
            if (next.connectionGeneration != state.generation) apply(Event.Carried(next.token, next.connectionGeneration))
            if (next.runId != null && next.runId != state.runId) apply(Event.Promoted(next.token, next.runId))
            if (next.metadata() != state.owner) apply(Event.Observed(next.token, next.metadata()))
            return
        }
    }

    var owner: AppServerTurnEngine.ActiveTurnOwner?
        get() = lease?.let { it.toInitialOwner().copy(runId = it.runId, lastTerminal = it.lastTerminal,
            lastTerminalSource = it.lastTerminalSource, lastTerminalAtMs = it.lastTerminalAtMs,
            lastTerminalSeq = it.lastTerminalSeq, lastTerminalScopeMatched = it.lastTerminalScopeMatched) }
        set(value) {
            val current = lease ?: return
            if (value != null) apply(Event.Observed(current.token, current.metadata().copy(
                lastTerminal = value.lastTerminal, lastTerminalSource = value.lastTerminalSource,
                lastTerminalAtMs = value.lastTerminalAtMs, lastTerminalSeq = value.lastTerminalSeq,
                lastTerminalScopeMatched = value.lastTerminalScopeMatched)))
        }

    fun casOwner(expect: AppServerTurnEngine.ActiveTurnOwner?, update: AppServerTurnEngine.ActiveTurnOwner?): Boolean {
        if (owner != expect) return false
        owner = update
        return true
    }

    fun updateOwner(block: (AppServerTurnEngine.ActiveTurnOwner?) -> AppServerTurnEngine.ActiveTurnOwner?) { owner = block(owner) }

    /** The cached runtime scope, or the key's own scope when none was cached yet. */
    fun runtimeScopeOrDefault(): AppServerRuntimeScope =
        runtimeScope ?: AppServerRuntimeScope(agentId = key.agentId, conversationId = key.conversationId)

    /** A lease is held (Preparing … Streaming/Retiring) but has not gone Terminal. */
    val isBusy: Boolean
        get() = lease?.let { it.phase != TurnLeasePhase.Terminal } ?: false

    /** True while this key owns any lease at all — never evict such an entry. */
    val isTracking: Boolean get() = lease != null
}

/**
 * Bounded, recency-ordered registry of [TurnLeaseSlot]s.
 *
 * Mirrors the ChatSendCoordinator reference implementation:
 * cap [MAX_TRACKED_RUNTIME_KEYS], evict SETTLED entries oldest-first, NEVER drop
 * a tracking entry (the map exceeds the cap instead, telemetered), and re-insert
 * on access so ordering is recency rather than first-seen.
 */
internal class TurnLeaseRegistry(private val cap: Int = MAX_TRACKED_RUNTIME_KEYS) {
    private val lock = SynchronizedObject()
    private val slots = linkedMapOf<TurnRuntimeKey, TurnLeaseSlot>()

    fun slotFor(key: TurnRuntimeKey): TurnLeaseSlot = synchronized(lock) {
        val slot = slots.remove(key) ?: TurnLeaseSlot(key)
        slots[key] = slot
        evictOverflowLocked(keep = key)
        slot
    }

    fun peek(key: TurnRuntimeKey): TurnLeaseSlot? = synchronized(lock) { slots[key] }

    fun snapshot(): List<TurnLeaseSlot> = synchronized(lock) { slots.values.toList() }

    fun trackedCount(): Int = synchronized(lock) { slots.size }

    /** Every key whose lease is currently held. */
    fun busySlots(): List<TurnLeaseSlot> = snapshot().filter { it.isBusy }

    private fun evictOverflowLocked(keep: TurnRuntimeKey) {
        if (slots.size <= cap) return
        var overflow = slots.size - cap
        val settledOldestFirst = slots.entries
            .filter { it.key != keep && !it.value.isTracking }
            .map { it.key }
        for (victim in settledOldestFirst) {
            if (overflow <= 0) break
            slots.remove(victim)
            overflow -= 1
            Telemetry.event(
                "AppServerTurnEngine", "leaseSlot.evicted",
                "key" attr victim.toString(),
                "tracked" attr slots.size,
                "cap" attr cap,
            )
        }
        if (slots.size > cap) {
            // SENSING: every remaining entry holds a live lease, so the cap
            // yields rather than costing a running turn its state.
            Telemetry.event(
                "AppServerTurnEngine", "leaseSlot.capExceededByLiveTurns",
                "tracked" attr slots.size,
                "cap" attr cap,
                level = Telemetry.Level.WARN,
            )
        }
    }

    companion object {
        /** Same cap as ChatSendCoordinator's turn-state map. */
        const val MAX_TRACKED_RUNTIME_KEYS: Int = 32
    }
}

internal fun TurnLease.metadata() = TurnMachine.Owner(
    runtimeId, agentId, conversationId, acquiredAtMs, processRole, settleDeadlineMs, watchdogDeadlineMs,
    lastTerminal, lastTerminalSource, lastTerminalAtMs, lastTerminalSeq, lastTerminalScopeMatched,
)

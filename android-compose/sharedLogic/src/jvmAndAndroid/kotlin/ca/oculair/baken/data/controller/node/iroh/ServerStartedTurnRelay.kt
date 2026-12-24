package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.RunId
import ca.oculair.baken.data.runtime.LoopPhase
import ca.oculair.baken.data.runtime.TurnBoundaryDecision
import ca.oculair.baken.data.runtime.TurnBoundaryGate
import ca.oculair.baken.data.runtime.TurnBoundaryInput
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerLoopStatus
import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.data.transport.appserver.turn.AppServerTurnId
import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.attr
import ca.oculair.baken.util.time.SleepGapLedger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.util.UUID

/**
 * Relays the turns the App Server starts by itself (a background task finishing after the client's turn closed, a
 * wake, a cron run, an inbox arrival) the way a client turn is relayed: each is opened, journaled and closed in its
 * conversation's feed through a [ConversationTurnFanout] with no initiator, and fanned out to the viewers [delivery]
 * names.
 *
 * Every frame is keyed on its own runtime scope. A turn opens on a stream delta no client turn answers for
 * ([NodeTurnHost.clientOwns]) and closes on the server's `turn_finished`. A later frame on a run the turn already relayed
 * keeps it open however long it was quiet, so one run is never split across two turns. A turn whose `turn_finished`
 * was lost closes (`terminal_observed` false) on the App Server's own evidence that it is over: any frame stamped with
 * a newer connection generation than the one the turn began on, `update_loop_status` binding the active run to a
 * running client turn's prompt, or the runtime's idle loop status, which the server sends when a turn ends and
 * replays on every sync. Whether an idle status counts is decided by the same [TurnBoundaryGate] a client turn uses
 * (waiting on input, no active run, the turn produced evidence, and its latest round did not stop for an approval
 * continuation). Only that idle decision is borrowed: `turn_finished` closes the turn directly here, and the gate is
 * always told no approval is outstanding. The idle status comes before the server's `turn_finished`, and
 * when a turn is aborted it comes while the turn is still settling, so it does not close the turn at once: it ends
 * the tool/approval exemption and restarts the silence clock, and a delta of another run (the server's next turn)
 * then closes it at once. Otherwise a turn closes once it has shown no sign of life for [SERVER_TURN_SILENCE_MS], but
 * never while the server last said it is running a client-side tool or awaiting an approval: those waits
 * legitimately last hours. The silence check also runs on a timer in the relay's own collector, so it needs no
 * further frame.
 *
 * Each raw frame is relayed by exactly one turn: this relay and a client turn's fanout both claim it through
 * [NodeTurnHost.claimFrame] and the loser skips it. All of this relay's state belongs to its one collector.
 */
internal class ServerStartedTurnRelay(
    private val host: NodeTurnHost,
    private val delivery: TurnFanoutDelivery,
    private val nowMs: () -> Long,
) {
    /**
     * Open turns per runtime, with when each last showed it was alive, the App Server generation it began on, its runs,
     * and whether the server last said it is waiting on a tool or an approval. Collector-only.
     */
    private val journalLeases = mutableMapOf<AppServerRuntimeScope, AppServerTurnId>()
    private val checking = mutableSetOf<AppServerRuntimeScope>()
    private val open = HashMap<AppServerRuntimeScope, NodeTurn>()
    private val seenAtMs = HashMap<AppServerRuntimeScope, Long>()
    private val generations = HashMap<AppServerRuntimeScope, Long>()
    private val runs = HashMap<AppServerRuntimeScope, MutableSet<RunId>>()
    private val busy = HashSet<AppServerRuntimeScope>()

    /** Each open turn's boundary facts, read the way a client turn reads them. Collector-only. */
    private val gates = HashMap<AppServerRuntimeScope, TurnBoundaryGate>()

    /** Open turns whose runtime the server last said is idle (their turn is over). Collector-only. */
    private val idle = HashSet<AppServerRuntimeScope>()

    /** Loop statuses already logged as unknown, so each is logged once. Collector-only. */
    private val unknownStatuses = HashSet<String>()

    /** The newest App Server connection generation any frame carried. Collector-only. */
    private var newestGeneration: Long? = null

    /** Sleeps this collector was frozen through since the last silence tick, for a tick or a frame. Collector-only. */
    private val sleepGaps = SleepGapLedger(nowMs, SILENCE_CHECK_MS)

    /**
     * Relays [frames] (every runtime-scoped App Server frame) until they end or the collector is cancelled. [ticks]
     * runs the silence check without a frame: each tick closes the turns that are silent, on this same collector.
     */
    suspend fun relay(frames: Flow<AppServerReceivedFrame>, ticks: Flow<Unit> = silenceTicks()) {
        try {
            // Only this collector touches journal state, including on release from another
            // dispatcher. Direct deltas wait for consumption to backpressure the raw input.
            channelFlow<suspend () -> Unit> {
                merge<AppServerReceivedFrame?>(frames, ticks.map { null }).collect { received ->
                    if (received == null) send { closeSilent() } else {
                        val key = received.frame.runtime?.copy(actingUserId = null) ?: return@collect
                        val consumed = CompletableDeferred<Unit>()
                        val direct = host.lifecycle.apply(key, received, delivery) { lease ->
                            val result = trySend {
                                try {
                                    onFrame(key, received, lease)
                                } finally {
                                    consumed.complete(Unit)
                                }
                            }
                            if (result.isFailure) consumed.relayClosed(key)
                        }
                        if (direct) consumed.await()
                    }
                }
            }.buffer(Channel.UNLIMITED).collect { work ->
                runCatching {
                    sleepGaps.noteWake()
                    work()
                }.onFailure(::noteFailure)
            }
        } finally {
            open.keys.toList().forEach { close(it, terminalObserved = false, why = "relay_stopped") }
        }
    }

    /** The silence tick counts each sleep as one ordinary interval. Frames received after a wake keep their real timestamps. */
    private suspend fun closeSilent() {
        sleepGaps.shiftPastSleeps(seenAtMs)
        for (key in open.keys.filter(::isSilent)) {
            if (checking.add(key) && host.lifecycle.refresh(key)) continue
            close(key, terminalObserved = false, why = "silent")
        }
    }

    /** A frame from a newer App Server connection: every turn begun on an older one lost its `turn_finished`. */
    private fun closeOlderGenerations(generation: Long?) {
        if (generation == null || newestGeneration?.let { generation <= it } == true) return
        newestGeneration = generation
        open.keys.filter { key -> generations[key]?.let { it < generation } == true }
            .forEach { close(it, terminalObserved = false, why = "generation_changed") }
    }

    private suspend fun onFrame(key: AppServerRuntimeScope, received: AppServerReceivedFrame, lease: AppServerTurnId?) {
        closeOlderGenerations(received.connectionGeneration)
        when (val frame = received.frame) {
            is AppServerInboundFrame.TurnFinished -> if (journalLeases[key] == frame.turnId) {
                close(key, true, frame.stopReason)
            }
            is AppServerInboundFrame.UpdateLoopStatus -> onLoopStatus(key, received, frame.loopStatus, lease)
            else -> {
                if (key !in checking) closeIfLost(key, received)
                if (frame is AppServerInboundFrame.StreamDelta) onDelta(key, frame, received, lease)
            }
        }
    }

    private suspend fun onDelta(
        key: AppServerRuntimeScope,
        frame: AppServerInboundFrame.StreamDelta,
        received: AppServerReceivedFrame,
        lease: AppServerTurnId?,
    ) {
        if (frame.subagentId != null) return
        val delta = frame.delta as? JsonObject ?: return
        val run = delta.runOrNull()
        val current = open[key] ?: run {
            if (host.clientOwns(ConversationId(key.conversationId), run)) return
            openTurn(key, received.connectionGeneration, lease)
        }
        if (key !in journalLeases && (delta["message_type"] as? JsonPrimitive)?.contentOrNull != "user_message") {
            host.lifecycle.refresh(key)
        }
        seenAtMs[key] = nowMs()
        gates[key]?.decide(received.boundaryInput())
        run?.let { runs.getOrPut(key) { HashSet() } += it }
        if (!host.claimFrame(frame.idempotencyKey, run, server = true)) return
        current.fanout.relayServerStartedDelta(received.raw)
    }

    /** The active run is a running client turn's: it is that turn's, whatever this relay assumed so far. */
    private fun onLoopStatus(
        key: AppServerRuntimeScope,
        received: AppServerReceivedFrame,
        status: AppServerLoopStatus,
        active: AppServerTurnId?,
    ) {
        if (key in open) {
            val previous = journalLeases[key]
            val answered = checking.remove(key)
            when {
                previous.isReplacedBy(active) -> close(key, false, "replaced")
                status.isIdleSnapshot(active) -> close(key, false, "idle_snapshot")
                else -> {
                    if (active != null) journalLeases[key] = active
                    if (answered) seenAtMs[key] = nowMs()
                    noteLoopStatus(key, received, status)
                }
            }
        }
        val clientRuns = status.activeRunIds.filter { run ->
            host.clientSent(ConversationId(key.conversationId), status.clientMessageIdsByRunId[run].orEmpty())
        }
        if (clientRuns.isEmpty()) return
        host.releaseServerRuns(clientRuns.filter { it.isNotBlank() }.map(::RunId))
        if (key in open) close(key, terminalObserved = false, why = "client_run_bound")
    }

    /**
     * The server is running a tool or waiting on an approval for this turn (a long quiet stretch is expected then), or
     * its runtime went idle (the turn is over). A status this relay does not know is neither. The relay keeps no
     * approval registry, so the gate is told none is outstanding: while one is, the server itself reports
     * WAITING_ON_APPROVAL or names the run, and the `requires_approval` stop it relayed holds the gate.
     */
    private fun noteLoopStatus(key: AppServerRuntimeScope, received: AppServerReceivedFrame, status: AppServerLoopStatus) {
        val phase = status.phase
        if (phase == LoopPhase.Unknown) noteUnknown(status.status)
        if (phase.waitsLong()) busy += key else busy -= key
        val runtimeIdle = gates[key]?.decide(received.boundaryInput()) is TurnBoundaryDecision.LoopIdle
        // Idle restarts the silence clock: an aborted turn may still be settling, and its finish arrives within the bound.
        // A delta of another run after it then closes the turn at once (closeIfLost).
        if (runtimeIdle && idle.add(key)) seenAtMs[key] = nowMs()
        if (!runtimeIdle) idle -= key
        if (status.activeRunIds.any { it.isNotBlank() && RunId(it) in runs[key].orEmpty() }) seenAtMs[key] = nowMs()
    }

    private fun noteUnknown(status: String) {
        if (unknownStatuses.size >= MAX_LOGGED_UNKNOWN_STATUSES || !unknownStatuses.add(status)) return
        Telemetry.event("IrohNode", "turn.server_started_unknown_loop_status", "status" attr status, level = Telemetry.Level.WARN)
    }

    /**
     * A frame on a run this turn already relayed proves the turn is alive, however long it was quiet. Otherwise a delta
     * of another run after the server said the runtime went idle (normally its next turn; a late frame of an earlier
     * run also counts, and then reopens as its own turn), or silence past the bound while the
     * server was not running a tool or waiting on an approval, means its `turn_finished` was lost. A generation change
     * is handled for every turn at once by [closeOlderGenerations].
     */
    private fun closeIfLost(key: AppServerRuntimeScope, received: AppServerReceivedFrame) {
        if (key !in open) return
        if (received.ownRunOf(key)) {
            // The server still emits for this turn's run (e.g. a cancelled tool settling): it is not over yet.
            seenAtMs[key] = nowMs()
            return
        }
        when {
            key in idle && received.namesARun() ->
                close(key, terminalObserved = false, why = "server_idle")
            isSilent(key) -> close(key, terminalObserved = false, why = "silent")
        }
    }

    private fun isSilent(key: AppServerRuntimeScope): Boolean =
        key !in busy && nowMs() - (seenAtMs[key] ?: 0L) >= SERVER_TURN_SILENCE_MS

    /** A loop status naming this turn's run as active speaks for it too, whether it reached the relay before a tick or after. */
    private fun AppServerReceivedFrame.ownRunOf(key: AppServerRuntimeScope): Boolean {
        val mine = runs[key].orEmpty()
        val named = when (val f = frame) {
            is AppServerInboundFrame.StreamDelta -> listOfNotNull(f.parentRunOrNull())
            is AppServerInboundFrame.TurnFinished -> listOfNotNull(f.runId?.takeIf { it.isNotBlank() }?.let(::RunId))
            is AppServerInboundFrame.UpdateLoopStatus -> f.loopStatus.activeRunIds.filter { it.isNotBlank() }.map(::RunId)
            else -> emptyList()
        }
        return named.any { it in mine }
    }

    private fun openTurn(runtime: AppServerRuntimeScope, generation: Long?, lease: AppServerTurnId?): NodeTurn {
        val turnId = "turn-${UUID.randomUUID()}"
        val writer = host.journal.openTurn(AgentId(runtime.agentId), ConversationId(runtime.conversationId), turnId)
        val fanout = ConversationTurnFanout(
            conversationId = runtime.conversationId,
            runtime = runtime,
            delivery = delivery,
            initiatorViewer = null,
            trackInitiatorFrame = writer::append,
            turnId = turnId,
        )
        val opened = NodeTurn(runtime.conversationId, clientMessageId = null, fanout, writer) {}
        open[runtime] = opened
        host.lifecycle.journals.add(runtime)
        lease?.let { journalLeases[runtime] = it }
        gates[runtime] = TurnBoundaryGate()
        seenAtMs[runtime] = nowMs()
        generation?.let { generations[runtime] = it }
        Telemetry.event("IrohNode", "turn.server_started_opened", "conversationId" attr runtime.conversationId, "turnId" attr turnId)
        return opened
    }

    private fun close(key: AppServerRuntimeScope, terminalObserved: Boolean, why: String) {
        val closed = open.remove(key) ?: return
        host.lifecycle.journals.remove(key)
        journalLeases.remove(key)
        checking.remove(key)
        seenAtMs.remove(key)
        generations.remove(key)
        runs.remove(key)
        busy.remove(key)
        idle.remove(key)
        gates.remove(key)
        closed.journal.close(terminalObserved = terminalObserved)
        Telemetry.event(
            "IrohNode", "turn.server_started_closed",
            "conversationId" attr key.conversationId,
            "terminalObserved" attr terminalObserved,
            "reason" attr why,
        )
    }

    /** One bad frame must not stop the relay for every conversation. */
}

private fun noteFailure(error: Throwable) {
    if (error is kotlinx.coroutines.CancellationException) throw error
    Telemetry.event(
        "IrohNode", "turn.server_started_frame_failed",
        "class" attr error::class.simpleName,
        level = Telemetry.Level.WARN,
    )
}

private fun JsonObject.runOrNull(): RunId? =
    (this["run_id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }?.let(::RunId)

/** The run a delta of the parent agent names; a child agent's delta (its own runs) names none, so it never speaks for the turn. */
private fun AppServerInboundFrame.StreamDelta.parentRunOrNull(): RunId? =
    if (subagentId != null) null else (delta as? JsonObject)?.runOrNull()

/** A parent delta naming a run; checked after the turn's own runs, so it names another run than the turn's own. */
private fun AppServerReceivedFrame.namesARun(): Boolean =
    (frame as? AppServerInboundFrame.StreamDelta)?.parentRunOrNull() != null

/** A server-started turn has no lease run to compare against and, here, no approval registry. */
private fun AppServerReceivedFrame.boundaryInput(): TurnBoundaryInput =
    TurnBoundaryInput(received = this, leaseRunId = null, approvalOutstanding = false)

/** A silence check every [SILENCE_CHECK_MS], so a silent turn closes without waiting for another frame. */
private fun silenceTicks(): Flow<Unit> = flow {
    while (true) {
        delay(SILENCE_CHECK_MS)
        emit(Unit)
    }
}

/**
 * Whether the server is legitimately quiet in this phase for as long as it lasts: a client-side tool runs or an
 * approval is awaited. An unknown phase is not: a future long-wait status would lose the exemption (and close on
 * silence) rather than keep a turn open forever; it is logged so the mapping can be extended.
 */
private fun LoopPhase.waitsLong(): Boolean = when (this) {
    LoopPhase.ExecutingClientTool, LoopPhase.WaitingOnApproval -> true
    LoopPhase.SendingRequest, LoopPhase.WaitingForResponse, LoopPhase.Retrying, LoopPhase.ProcessingResponse,
    LoopPhase.ExecutingCommand, LoopPhase.WaitingOnInput, LoopPhase.Unknown, LoopPhase.Indeterminate,
    -> false
}

/** At most this many distinct unknown loop statuses are logged, so a misbehaving server cannot grow the set. */
private const val MAX_LOGGED_UNKNOWN_STATUSES = 32

/** How often a silent turn is looked for. */
internal const val SILENCE_CHECK_MS = 30_000L

/** A server-started turn with no frame for this long lost its `turn_finished`: the engine's turn idle bound. */
internal const val SERVER_TURN_SILENCE_MS = 300_000L

private fun AppServerTurnId?.isReplacedBy(active: AppServerTurnId?): Boolean = this != null && active != null && this != active

private fun AppServerLoopStatus.isIdleSnapshot(active: AppServerTurnId?): Boolean = active == null && phase == LoopPhase.WaitingOnInput

private fun CompletableDeferred<Unit>.relayClosed(key: AppServerRuntimeScope) {
    complete(Unit)
    Telemetry.event(
        "IrohNode", "turn.journal_relay_closed",
        "agentId" attr key.agentId, "conversationId" attr key.conversationId,
        level = Telemetry.Level.WARN,
    )
}

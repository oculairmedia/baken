package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.data.controller.node.iroh.holder.HolderLifecycleTurn
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.data.controller.node.iroh.ingress.InputAdmission
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.RunId
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import ca.oculair.baken.data.transport.appserver.turn.AppServerTurnId
import kotlinx.coroutines.flow.Flow
import ca.oculair.baken.util.attr
import ca.oculair.baken.util.Telemetry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * The node-owned home of every live Iroh turn.
 *
 * A turn used to run as a child of its initiator's connection scope, so the phone's Iroh link
 * dropping mid-turn cancelled the `runTurn` collector. The engine then released its lease with
 * no terminal while the App Server kept running the turn unobserved: its approvals sat
 * unanswered, its external tools got synthesized errors, and the conversation queue wedged.
 *
 * The collector now runs here, under a [SupervisorJob] owned by the node (the endpoint), not by
 * any connection. The connection only awaits it. When the connection goes away the turn is
 * DETACHED instead of cancelled: delivery to the dead initiator stops, and everything else keeps
 * going until the engine reaches a terminal (or its 300s idle watchdog fires): auto-approve and
 * external-tool answering, fanout to the remaining viewers, and recording in the [journal] for
 * the initiator's redial replay.
 */
class NodeTurnHost internal constructor(
    internal val scope: CoroutineScope,
    /** The durable record of every turn this host runs. */
    val journal: TurnJournal = NoTurnJournal,
    /**
     * The placement gate an input for an agent passes before it starts a turn here (node-protocol-v1 N-4.6a): the
     * fields of the `input_accepted` refusal to answer, or null to admit the input. The default admits every input.
     */
    val placementRefusal: suspend (AgentId) -> JsonObject? = { null },
    openHolders: (AppServerRuntimeScope) -> List<HolderLifecycleTurn> = { emptyList() },
) {
    /** Serialized writes to observer viewers; node-owned so a detached turn still reaches them. */
    internal val observerWrites = ObserverWriteQueue(scope)

    internal val clientMessageDedupe = ProcessScopedClientMessageDedupe()
    private val live = AtomicInteger(0)
    private val admissionLock = Any()
    private val admittedInputs = mutableMapOf<Triple<String, String, String>, InputAdmission>()

    /** Turns currently running on this host, attached or detached (telemetry/tests). */
    val liveTurnCount: Int get() = live.get()

    /**
     * The shutdown drain in progress. Set once by [beginDrain] and never cleared: a draining host
     * is going away. While it drains the host refuses new turn inputs ([isDraining]) and
     * [awaitDrained] waits for the live ones, so closing the App Server connection afterwards
     * cancels no in-flight turn with cause "transport" (the App Server's reaction to its listener
     * connection dropping mid-turn).
     */
    private val draining = AtomicBoolean(false)

    /** Completed by the drain's cut (what [beginDrain] returned): [awaitDrained] then stops waiting at once. */
    private val drainCut = CompletableDeferred<Unit>()

    /** Guards [awaitDrained] against a second caller: the drain's wait runs once. */
    private val drainAwaited = AtomicBoolean(false)

    /** The drain's bound, start and initial turn count, recorded by [beginDrain] for its telemetry. */
    @Volatile
    private var drainBoundMs: Long = 0

    @Volatile
    private var drainStartedAtMs: Long = 0

    @Volatile
    private var drainWaitedTurns: Int = 0

    /**
     * Begins this host's shutdown drain: [isDraining] turns true, so new turn inputs are refused
     * while the already-active turns keep running and relaying, and the drain's [bound] is
     * recorded for [awaitDrained]. Returns the drain's cut — invoking it once makes
     * [awaitDrained] stop waiting at once (a second shutdown signal) — or null when a drain
     * already began.
     */
    internal fun beginDrain(bound: Duration, nowMs: () -> Long = System::currentTimeMillis): (() -> Unit)? {
        synchronized(admissionLock) {
            if (!draining.compareAndSet(false, true)) return null
            drainBoundMs = bound.inWholeMilliseconds
            drainStartedAtMs = nowMs()
            drainWaitedTurns = live.get()
        }
        Telemetry.event(
            "IrohNode", "shutdown.drain.start",
            "active_turns" attr drainWaitedTurns,
            "bound_ms" attr drainBoundMs,
        )
        return { drainCut.complete(Unit) }
    }

    /** Whether this host is draining for shutdown: no new turn inputs are accepted. */
    internal val isDraining: Boolean get() = draining.get()

    /**
     * Waits for the drain begun by [beginDrain] until every live turn ended, the drain's bound
     * elapsed or the drain's cut was invoked, then emits `shutdown.drain.done` with
     * `waited_turns` (the turns the drain began with), `cut_turns` (the turns still live when it
     * ended) and `elapsed_ms`. Runs at most once per host.
     */
    internal suspend fun awaitDrained(nowMs: () -> Long = System::currentTimeMillis) {
        if (!drainAwaited.compareAndSet(false, true)) return
        val drained = withTimeoutOrNull(drainBoundMs.milliseconds) {
            while (live.get() > 0) {
                // Either the cut arrives or a short poll tick passes, so a finishing turn is
                // noticed within DRAIN_POLL_MS and a cut ends the wait at once.
                if (withTimeoutOrNull(DRAIN_POLL_MS.milliseconds) { drainCut.await() } != null) {
                    return@withTimeoutOrNull false
                }
            }
            true
        }
        Telemetry.event(
            "IrohNode", "shutdown.drain.done",
            "waited_turns" attr drainWaitedTurns,
            "cut_turns" attr live.get(),
            "elapsed_ms" attr (nowMs() - drainStartedAtMs),
            "reason" attr when (drained) {
                true -> "drained"
                false -> "cut"
                null -> "bound"
            },
        )
    }

    /**
     * Atomically recognize a resend or reserve a new turn before shutdown can begin. A resend of a turn already running
     * here is served even while draining or [placementRefused] (the core's gate is closed, as while the agent moves);
     * a new input then gets 0 (draining) or 3 (refused by placement).
     */
    internal var holderEnd: ((AppServerRuntimeScope, String) -> Boolean?)? = null
    internal var remoteInput: RemoteInputDispatcher? = null

    internal fun admitInput(
        admission: InputAdmission,
        placementRefused: Boolean = false,
        recordAdmission: () -> Unit = {},
        isDuplicate: (Boolean) -> Boolean,
    ): Int =
        synchronized(admissionLock) {
            val key = admission.key
            when {
                key != null && key in admittedInputs -> 2
                isDuplicate(draining.get()) -> 2
                draining.get() -> 0
                placementRefused -> 3
                else -> 1.also {
                    recordAdmission()
                    if (key != null) admittedInputs[key] = admission
                    live.incrementAndGet()
                }
            }
        }

    /** Release the reservation independently of the job's live count. */
    internal fun releaseAdmission(
        admission: InputAdmission,
        releaseLive: Boolean = false,
        forgetInput: () -> Unit = {},
    ) {
        val key = admission.key
        if (key != null) synchronized(admissionLock) {
            if (admittedInputs.remove(key, admission)) forgetInput()
        }
        if (releaseLive) live.decrementAndGet()
    }

    /** Frames already claimed (by `idempotency_key`), the most recent ones; guarded by itself, with [serverRuns]. */
    private val claimedFrames = LinkedHashSet<String>()

    /** Runs turns the App Server started by itself relay, the most recent ones; guarded by [claimedFrames]. */
    private val serverRuns = LinkedHashSet<RunId>()

    /**
     * Claims one raw App Server frame for the one turn that relays it. The relay of turns the App Server starts by
     * itself reads every frame and a client turn's engine reads its runtime's, so both can see a frame. Under one lock:
     * a [server] claim records [run] as a server-started run; a client claim of a frame on such a run is refused, so that
     * turn keeps all of its run's frames; otherwise the first claim wins. A frame is therefore relayed exactly once, and
     * the relay never refuses a frame of a server-started run, so no frame is refused by both.
     */
    internal fun claimFrame(frameKey: String, run: RunId?, server: Boolean): Boolean = synchronized(claimedFrames) {
        if (server && run != null) serverRuns.rememberRecent(run, REMEMBERED_SERVER_RUNS)
        when {
            !server && run != null && run in serverRuns -> false
            frameKey in claimedFrames -> false
            else -> true.also { claimedFrames.rememberRecent(frameKey, REMEMBERED_FRAMES) }
        }
    }

    /**
     * [runs] were bound to a client turn's prompt (`update_loop_status`): they were never a server-started turn's, so
     * their later frames go to the client turn. Frames already relayed stay where they went (once).
     */
    internal fun releaseServerRuns(runs: Collection<RunId>) {
        synchronized(claimedFrames) { serverRuns.removeAll(runs.toSet()) }
    }

    /** Client turns running per conversation; an entry exists only while one runs. */
    private val ownedTurns = ConcurrentHashMap<ConversationId, List<NodeTurn>>()
    internal val clientTurns: Map<ConversationId, List<NodeTurn>> get() = ownedTurns

    /** The runs finished client turns relayed, for the most recently used conversations. */
    private val clientRuns = object : LinkedHashMap<ConversationId, LinkedHashSet<RunId>>(INITIAL_CAPACITY, LOAD_FACTOR, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ConversationId, LinkedHashSet<RunId>>?): Boolean =
            size > REMEMBERED_CLIENT_CONVERSATIONS
    }

    /**
     * Whether a client turn answers for [run] on [conversation]: one is running there, or a finished one
     * relayed that run. Frames no client turn answers for belong to a turn the App Server started itself.
     */
    internal fun clientOwns(conversation: ConversationId, run: RunId?): Boolean =
        clientTurns.containsKey(conversation) ||
            (run != null && synchronized(clientRuns) { clientRuns[conversation]?.contains(run) == true })

    /** Whether a running client turn of [conversation] sent one of [clientMessageIds]. */
    internal fun clientSent(conversation: ConversationId, clientMessageIds: Collection<String>): Boolean =
        clientTurns[conversation]?.any { it.clientMessageId in clientMessageIds } == true

    internal val lifecycle = HostLifecycle(scope, observerWrites, openHolders = openHolders, heldAway = {
        placementRefusal(AgentId(it.agentId))?.namesAnotherHolder() == true
    }) { runtime ->
        clientTurns[ConversationId(runtime.conversationId)].orEmpty()
            .filter { it.agentId.value == runtime.agentId }
    }

    internal suspend fun replayLoopStatus(conversation: ConversationId, viewer: ViewerHandle) =
        lifecycle.register(conversation, viewer) { true } == true

    /**
     * Runs [turn] on the node scope and waits for it. If the caller (the initiator's connection)
     * is cancelled first, the turn keeps running detached and this rethrows the cancellation.
     */
    internal suspend fun run(turn: NodeTurn, admitted: Boolean = false) {
        if (!admitted) synchronized(admissionLock) { live.incrementAndGet() }
        // Lists are immutable and replaced inside compute, so a reader never sees one being changed.
        ownedTurns.compute(ConversationId(turn.conversationId)) { _, running -> running.orEmpty() + turn }
        val job = scope.launch {
            try {
                turn.body()
            } finally {
                noteClientTurnEnded(turn, clientRuns, ownedTurns)
                turn.journal.close(terminalObserved = turn.fanout.serverTerminalObserved)
            }
        }
        job.invokeOnCompletion { live.decrementAndGet() }
        try {
            job.join()
        } catch (cancelled: CancellationException) {
            detachTurn(turn, job, live.get())
            throw cancelled
        }
    }

    /**
     * Relays the turns the App Server starts by itself through [ServerStartedTurnRelay], on this host's scope, to the
     * viewers [delivery] names and into this host's [journal]. [frames] is every runtime-scoped App Server frame.
     */
    internal fun relayServerStartedTurns(
        frames: Flow<AppServerReceivedFrame>,
        delivery: TurnFanoutDelivery,
        nowMs: () -> Long = System::currentTimeMillis,
    ): Job {
        lifecycle.delivery = delivery
        return scope.launch { ServerStartedTurnRelay(this@NodeTurnHost, delivery, nowMs).relay(frames) }
    }

    /** Stops every live turn (node shutdown only). */
    fun shutdown() {
        scope.cancel(CancellationException("Iroh node turn host shut down"))
    }

    companion object {
        /** Conversations whose finished client runs are remembered; the least recently used is forgotten first. */
        private const val REMEMBERED_CLIENT_CONVERSATIONS = 256
        private const val INITIAL_CAPACITY = 16
        private const val LOAD_FACTOR = 0.75f

        /** How often [awaitDrained] re-reads the live turn count between cut signals. */
        private const val DRAIN_POLL_MS = 100L

        private val handler = CoroutineExceptionHandler { _, throwable ->
            Telemetry.event(
                "IrohNode", "turn.host_crash",
                "error" attr (throwable.message ?: throwable.toString()),
                "class" attr throwable::class.simpleName,
                level = Telemetry.Level.WARN,
            )
        }

        /**
         * A host whose turns are children of [parent] (the endpoint's scope) but of no connection, recording in
         * [journal] and refusing input as [placementRefusal] says.
         */
        fun childOf(
            parent: CoroutineScope,
            journal: TurnJournal = NoTurnJournal,
            placementRefusal: suspend (AgentId) -> JsonObject? = { null },
        ): NodeTurnHost = childOf(parent, journal, placementRefusal) { emptyList() }

        @Suppress("NoDetachedCoroutineLifecycle") // Node-owned scope tied to parent endpoint lifecycle.
        internal fun childOf(
            parent: CoroutineScope,
            journal: TurnJournal,
            placementRefusal: suspend (AgentId) -> JsonObject?,
            openHolders: (AppServerRuntimeScope) -> List<HolderLifecycleTurn>,
        ): NodeTurnHost = NodeTurnHost(
            CoroutineScope(
                parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]) + handler,
            ),
            journal,
            placementRefusal,
            openHolders,
        )

        /** Process-scoped fallback for constructions without an endpoint (legacy/tests). */
        @Suppress("NoDetachedCoroutineLifecycle") // Fallback shared scope for endpointless tests.
        internal val SHARED: NodeTurnHost by lazy {
            NodeTurnHost(CoroutineScope(SupervisorJob() + Dispatchers.Default + handler))
        }
    }
}

/** Adds [value] as the most recent entry, forgetting the oldest beyond [cap]. */
private fun <T> LinkedHashSet<T>.rememberRecent(value: T, cap: Int) {
    remove(value)
    add(value)
    while (size > cap) remove(first())
}

/** Remembers the turn's runs BEFORE it stops counting as running, so its late frames never look unowned. */
private fun noteClientTurnEnded(
    turn: NodeTurn,
    clientRuns: MutableMap<ConversationId, LinkedHashSet<RunId>>,
    clientTurns: ConcurrentHashMap<ConversationId, List<NodeTurn>>,
) {
    val conversation = ConversationId(turn.conversationId)
    val relayed = turn.fanout.relayedRunIds.filter { it.isNotBlank() }.map(::RunId)
    if (relayed.isNotEmpty()) {
        synchronized(clientRuns) {
            val runs = clientRuns.getOrPut(conversation) { LinkedHashSet() }
            relayed.forEach { runs.rememberRecent(it, REMEMBERED_CLIENT_RUNS_CAP) }
        }
    }
    clientTurns.computeIfPresent(conversation) { _, running -> (running - turn).takeIf { it.isNotEmpty() } }
}

private const val REMEMBERED_CLIENT_RUNS_CAP = 64

private fun detachTurn(turn: NodeTurn, job: Job, liveTurns: Int) {
    if (job.isCompleted) return
    turn.fanout.detachInitiator()
    // The initiator never saw this turn's tail: record that now, so a wrapper restart before the turn ends still owes it.
    turn.journal.noteInitiatorMissedTail()
    Telemetry.event(
        "IrohNode", "turn.detached",
        "conversationId" attr turn.conversationId,
        "clientMessageId" attr (turn.clientMessageId ?: "<none>"),
        "liveTurns" attr liveTurns,
    )
    job.invokeOnCompletion { cause ->
        Telemetry.event(
            "IrohNode", "turn.detached_journaled",
            "conversationId" attr turn.conversationId,
            "clientMessageId" attr (turn.clientMessageId ?: "<none>"),
            "serverTerminal" attr turn.fanout.serverTerminalObserved,
            "cause" attr (cause?.let { it::class.simpleName } ?: ""),
        )
    }
}

/** Frames remembered for [NodeTurnHost.claimFrame]; both sides see a frame within milliseconds of each other. */
private const val REMEMBERED_FRAMES = 4_096

/** Server-started runs remembered, so a late frame of one never moves to a client turn. */
private const val REMEMBERED_SERVER_RUNS = 1_024

/** One turn handed to [NodeTurnHost]: its fanout, its journal writer, and its collector. */
internal class NodeTurn(
    val conversationId: String,
    val clientMessageId: String?,
    val fanout: ConversationTurnFanout,
    val journal: TurnJournalWriter,
    val agentId: AgentId = AgentId(""),
    val initiatorEndpointId: String = "",
    val body: suspend () -> Unit,
) {
    // Guarded by HostLifecycle's mutex. Only an attributed frame establishes consumption.
    var consumedBy: AppServerTurnId? = null
}

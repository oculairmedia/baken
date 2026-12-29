package ca.oculair.baken.data.node.joinwriter

import ca.oculair.baken.data.node.joinwriter.turn.JoinedTurnExecutor
import ca.oculair.baken.data.node.joinwriter.turn.COMMIT_IDLE_MS
import ca.oculair.baken.data.node.joinwriter.turn.DiskHolderRecords
import ca.oculair.baken.data.node.joinwriter.turn.JoinedTurnAdmission
import ca.oculair.baken.data.node.joinwriter.turn.refuse
import ca.oculair.baken.core.ffi.LocalPlacement
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.carrier.HolderTurnFrame
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import ca.oculair.baken.data.node.core.TurnLedgerRegistry
import ca.oculair.baken.data.node.core.runtime.CoreRuntimeInfo
import ca.oculair.baken.data.node.info.RuntimePatchStatusFileSource
import java.io.File
import kotlinx.coroutines.CancellationException

internal fun joinedRuntime(packageDir: File, summary: String? = null): String {
    val version = checkNotNull(CoreRuntimeInfo.packageVersion(packageDir.resolve("package.json")))
    val patches = RuntimePatchStatusFileSource { summary ?: packageDir.resolve("lcp-patches.status").readText() }.current()
    check(patches.skipped == 0 && (patches.applied ?: 0) > 0)
    val digest = checkNotNull(patches.digest)
    check(Regex("[a-f0-9]{64}").matches(digest))
    return "letta-code@$version+lcp:$digest"
}

/** Transport liveness authorizes new work, not revocation of an existing placement. */
internal class JoinedSession(
    private val writer: JoinedWriter,
    private val records: DiskHolderRecords? = null,
    ownerScope: kotlinx.coroutines.CoroutineScope? = null,
    private val commitIdleMs: Long = COMMIT_IDLE_MS,
    clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) : AutoCloseable {
    private var live = false
    private var closed = false
    private val placement = JoinedPlacementState()
    private var draining = false
    private val retry = JoinedRetry(clockMs)

    internal val reservations = TurnReservations()
    private var turnWatch: AutoCloseable? = null
    private val turnJob = ownerScope?.let { kotlinx.coroutines.SupervisorJob(it.coroutineContext[kotlinx.coroutines.Job]) }
    internal val turnExecutor = JoinedTurnExecutor(reservations::reserveTurn, reservations::releaseTurn, ownerScope, turnJob)

    internal inner class TurnReservations {
        fun holderActive() = synchronized(this@JoinedSession) { live && !closed && writer.snapshot().receiptCurrent }

        private val turns = ConcurrentHashMap<AgentId, CountDownLatch>()
        private val acceptedChats = mutableSetOf<AgentId>()
        private val activeRequests = mutableMapOf<AgentId, ca.oculair.baken.data.model.RequestId>()

        fun turnBusy(agent: AgentId): Boolean = turns.containsKey(agent)

        fun reserveTurn(request: HolderTurnFrame.Request): JoinedTurnAdmission = synchronized(this@JoinedSession) {
            if (activeRequests[request.agent] == request.id) {
                return@synchronized duplicate(request)
            }
            if (!eligible || !placement.authorizes(request)) return@synchronized request.refuse("placement unavailable")
            val child = writer.turnChild() ?: return@synchronized request.refuse("child unavailable")
            reserveChildTurn(child, request)
        }

        private fun duplicate(request: HolderTurnFrame.Request): JoinedTurnAdmission {
            if (request.clientMessageId == null || request.agent !in acceptedChats) return request.refuse("busy")
            return JoinedTurnAdmission.Rejected(HolderTurnFrame.Accepted(request.id))
        }

        private fun reserveChildTurn(child: JoinedChild, request: HolderTurnFrame.Request): JoinedTurnAdmission {
            val journal = child.holderTurns ?: return request.refuse("child unavailable")
            return try {
                val prior = journal.replay(request.id, request.createdAtMillis)
                if (prior == null && turnBusy(request.agent)) return request.refuse("busy")
                val replay = prior ?: journal.reserve(request.id, request.createdAtMillis)
                if (replay != null) return JoinedTurnAdmission.Replay(journal.response(replay))
                activeRequests[request.agent] = request.id
                turns[request.agent] = CountDownLatch(1)
                JoinedTurnAdmission.Reserved(child::runTurn, journal) {
                    if (request.clientMessageId != null) synchronized(this@JoinedSession) { acceptedChats.add(request.agent) }
                }
            } catch (_: Exception) {
                request.refuse("request store unavailable")
            }
        }

        fun releaseTurn(agent: AgentId) = synchronized(this@JoinedSession) {
            acceptedChats.remove(agent)
            activeRequests.remove(agent)
            turns.remove(agent)?.countDown()
            Unit
        }
        fun pending() = turns.values.toList()
    }

    internal val heldAgents: Set<AgentId> get() = placement.held

    fun bindPlacements(
        registry: TurnLedgerRegistry,
        identity: String,
        autonomousBusy: (AgentId) -> Boolean = { false },
    ) {
        placement.self = identity
        bind(registry, { heldAgents }, autonomousBusy)
    }

    suspend fun refreshPlacements(read: suspend () -> List<LocalPlacement>?) {
        val proof = synchronized(this) { move?.takeUnless { draining } }
        applyRows(read(), proof)
    }

    internal fun applyRows(rows: List<LocalPlacement>?, proof: Move? = null) {
        val stop = synchronized(this) {
            val pending = move
            if (pending != null && (proof !== pending || draining)) return
            placement.update(rows)
            if (pending != null && placement.resolved(pending.agent)) move = null
            if (!placement.shouldStop) return
            writer.cancelStart()
            writer.publishedStop()
        }
        if (retry.ready) retry.background { stop?.invoke() }
    }

    fun tick() {
        if (synchronized(this) { draining } || !retry.ready) return
        retry.background { writer.reapExited(retry::failed) }
        val start = synchronized(this) {
            if (!mayStart || !retry.ready) return
            if (writer.snapshot().childRunning) {
                retry.running()
                return
            }
            writer.reserve()
        } ?: return
        launch(start, { placement.canStart }, retryFailure = true)
    }

    private val mayStart get() = eligible && placement.canStart

    private val eligible get() = live && !closed && !paused

    private fun launch(start: JoinedWriter.Start, hasPlacement: () -> Boolean, retryFailure: Boolean) {
        writer.launch(start, { process ->
            synchronized(this) {
                (eligible && hasPlacement() && writer.publish(start, process)).also { published ->
                    if (published) retry.started()
                }
            }
        }, { error ->
            if (error is CancellationException || !retryFailure) throw error
            synchronized(this) {
                if (!start.cancelled && eligible && hasPlacement()) retry.failed()
            }
        }, retry::closeFailed)
    }

    internal class Move(val agent: AgentId)

    @Volatile private var move: Move? = null
    private lateinit var idle: (AgentId) -> Boolean

    fun bind(
        registry: TurnLedgerRegistry,
        held: () -> Set<AgentId> = { emptySet() },
        autonomousBusy: (AgentId) -> Boolean = { false },
    ) {
        turnWatch?.close()
        turnWatch = registry.watchChild(reservations::turnBusy)
        idle = { agent ->
            held().none { it != agent && (registry.inFlight(it).isNotEmpty() || registry.serverBusy(it) || autonomousBusy(it)) }
        }
        registry.fenceBeforeCheckpoint({ paused }, { !reservations.turnBusy(it) && idle(it) }, ::stop)
    }

    internal val moving get() = move != null
    private val paused get() = moving

    private fun stop(agent: AgentId) {
        val (pending, active) = synchronized(this) {
            check(!draining && (move == null || move?.agent == agent)) { "another move is draining the writer" }
            val prior = move
            move = Move(agent)
            if (!idle(agent)) {
                move = prior
                error("another held agent still has a running turn")
            }
            draining = true
            writer.cancelStart() to reservations.pending()
        }
        var drained = false
        try {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(CHECKPOINT_TIMEOUT_MS)
            active.forEach {
                check(it.await(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) { "joined turn did not finish before checkpoint" }
            }
            val remainingMs = { TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()).coerceAtLeast(0) }
            val source = records
            if (source != null && !kotlinx.coroutines.runBlocking { source.awaitCommitted(agent, remainingMs(), commitIdleMs) }) {
                error("joined holder records not committed before checkpoint")
            }
            writer.drain(pending, remainingMs())
            drained = true
        } finally {
            synchronized(this) {
                if (!drained) move = null
                draining = false
            }
        }
    }

    /** Called only after authoritative commit or rollback, never from a request timeout. */
    fun resolved(agent: AgentId, anyHeld: () -> Boolean) {
        synchronized(this) {
            check(!draining && move?.agent == agent)
            move = null
        }
        if (placement.self == null && anyHeld()) start(anyHeld) else tick()
    }

    fun onActive(startImmediately: Boolean = true) {
        synchronized(this) {
            check(!closed && !paused && writer.snapshot().receiptCurrent)
            live = true
        }
        if (startImmediately) tick()
    }

    @Synchronized
    fun onClose() {
        live = false
        writer.cancelStart()
    }

    @Synchronized
    fun snapshot(): JoinedWriter.Facts {
        val facts = writer.snapshot()
        return facts.copy(
            receiptCurrent = live && !paused && facts.receiptCurrent,
            placementKnown = placement.known,
            launchFailures = retry.failures,
        )
    }

    // Explicit placement proof for sessions bound directly to a ledger, without placement rows.
    fun start(held: () -> Boolean) {
        val proof = { if (placement.self == null) held() else placement.canStart && held() }
        val start = synchronized(this) {
            check(eligible && proof())
            checkNotNull(writer.reserve())
        }
        launch(start, proof, retryFailure = false)
    }

    fun membershipChanged() {
        if (!writer.snapshot().receiptCurrent) close()
    }

    override fun close() {
        synchronized(this) {
            live = false
            closed = true
            writer.cancelStart()
        }
        try {
            turnJob?.cancel()
            writer.close()
        } finally {
            turnWatch?.close()
        }
    }

    private companion object {
        // The native placement pipeline does not pass its deadline through the host callback.
        const val CHECKPOINT_TIMEOUT_MS = 60_000L
    }
}

internal fun JoinedSession.observe(rows: List<LocalPlacement>?) {
    applyRows(rows)
    if (rows != null) tick()
}

private class JoinedRetry(private val clock: () -> Long) {
    @Volatile var failures = 0
        private set
    private var at = Long.MIN_VALUE
    private var delay = 250L
    private var startedAt: Long? = null
    val ready get() = synchronized(this) { clock() >= at }

    @Synchronized fun started() { startedAt = clock() }

    @Synchronized fun running() {
        if (startedAt?.let { clock() - it >= 30_000 } == true) delay = 250L
    }

    @Synchronized fun failed() {
        if (failures < Int.MAX_VALUE) failures++
        at = clock() + delay
        delay = (delay * 2).coerceAtMost(8_000L)
        startedAt = null
    }

    fun closeFailed(error: Throwable) {
        if (error !is Exception || error is CancellationException) throw error
        failed()
    }

    fun background(action: () -> Unit) {
        runCatching(action).onFailure(::closeFailed)
    }
}

internal fun JoinedSession.turnBusy(agent: AgentId): Boolean = reservations.turnBusy(agent)

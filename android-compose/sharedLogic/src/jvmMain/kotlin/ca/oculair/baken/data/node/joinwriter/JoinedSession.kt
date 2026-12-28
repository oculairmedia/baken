package ca.oculair.baken.data.node.joinwriter

import ca.oculair.baken.core.ffi.LocalPlacement
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.core.TurnLedgerRegistry
import ca.oculair.baken.data.node.core.runtime.CoreRuntimeInfo
import ca.oculair.baken.data.node.info.RuntimePatchStatusFileSource
import java.io.File
import kotlinx.coroutines.CancellationException

internal fun joinedRuntime(packageDir: File): String {
    val version = checkNotNull(CoreRuntimeInfo.packageVersion(packageDir.resolve("package.json")))
    val patches = RuntimePatchStatusFileSource { packageDir.resolve("lcp-patches.status").readText() }.current()
    check(patches.skipped == 0 && (patches.applied ?: 0) > 0)
    val digest = checkNotNull(patches.digest)
    check(Regex("[a-f0-9]{64}").matches(digest))
    return "letta-code@$version+lcp:$digest"
}

/** Transport liveness authorizes new work, not revocation of an existing placement. */
internal class JoinedSession(
    private val writer: JoinedWriter,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) : AutoCloseable {
    private var live = false
    private var self: String? = null
    @Volatile private var held = emptySet<AgentId>()
    private var known = false
    private var draining = false
    private val retry = JoinedRetry()

    internal val heldAgents: Set<AgentId> get() = held

    fun bindPlacements(registry: TurnLedgerRegistry, identity: String) {
        self = identity
        bind(registry, { held })
    }

    @Synchronized
    fun observe(rows: List<LocalPlacement>?) {
        known = rows != null && rows.none { it.agentId == null || it.state == "unknown" }
        if (!known) return
        val records = checkNotNull(rows)
        held = records.filter { it.state == "active" && it.holderNodeId == self && it.gate == "active" && !it.recovering }
            .mapTo(mutableSetOf()) { AgentId(checkNotNull(it.agentId)) }
        val pending = moving
        if (pending != null) {
            if (draining) return
            val pendingRows = records.filter { it.agentId == pending.value }
            if (pendingRows.any { it.recovering || it.moveInProgress || it.gate == "moving" }) return
            moving = null
        }
        if (held.isEmpty() && records.none { it.holderNodeId == self && it.moveInProgress }) writer.beforeRelease {}
        reconcile()
    }

    @Synchronized
    fun tick() = reconcile()

    private fun reconcile() {
        if (!live || !known || paused()) return
        val now = clockMs()
        if (writer.reapExited()) retry.failed(now)
        if (writer.snapshot().childRunning) {
            if (retry.startedAt?.let { now - it >= 30_000 } == true) retry.delay = 250L
            return
        }
        if (held.isEmpty() || now < retry.at) return
        try {
            writer.start { held.isNotEmpty() }
            retry.startedAt = now
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            retry.failed(now)
        }
    }

    @Volatile private var moving: AgentId? = null
    private lateinit var idle: (AgentId) -> Boolean

    fun bind(
        registry: TurnLedgerRegistry,
        held: () -> Set<AgentId> = { emptySet() },
        autonomousBusy: (AgentId) -> Boolean = { false },
    ) {
        idle = { agent ->
            held().none { it != agent && (registry.inFlight(it).isNotEmpty() || registry.serverBusy(it) || autonomousBusy(it)) }
        }
        registry.fenceBeforeCheckpoint(::paused, idle, ::stop)
    }

    private fun paused() = moving != null

    private fun stop(agent: AgentId) {
        synchronized(this) {
            check(!draining && (moving == null || moving == agent)) { "another move is draining the writer" }
            moving = agent
            if (!idle(agent)) {
                moving = null
                error("another held agent still has a running turn")
            }
            draining = true
        }
        try {
            writer.beforeRelease {}
        } finally {
            synchronized(this) { draining = false }
        }
    }

    /** Called only after authoritative commit or rollback, never from a request timeout. */
    @Synchronized
    fun resolved(agent: AgentId, anyHeld: () -> Boolean) {
        check(moving == agent)
        if (anyHeld() && !writer.snapshot().childRunning) writer.start(anyHeld)
        moving = null
    }

    @Synchronized
    fun onActive() {
        check(!paused() && writer.snapshot().receiptCurrent)
        live = true
        reconcile()
    }

    @Synchronized
    fun onClose() {
        live = false
    }

    @Synchronized
    fun snapshot(): JoinedWriter.Facts {
        val facts = writer.snapshot()
        return facts.copy(
            receiptCurrent = live && !paused() && facts.receiptCurrent,
            placementKnown = known,
            launchFailures = retry.failures,
        )
    }

    @Synchronized
    fun start(held: () -> Boolean) {
        check(live && !paused())
        writer.start(held)
    }

    fun membershipChanged() {
        if (!writer.snapshot().receiptCurrent) close()
    }

    override fun close() {
        synchronized(this) { live = false }
        writer.close()
    }
}

private class JoinedRetry {
    var failures = 0
        private set
    var at = Long.MIN_VALUE
        private set
    var delay = 250L
    var startedAt: Long? = null

    fun failed(now: Long) {
        if (failures < Int.MAX_VALUE) failures++
        at = now + delay
        delay = (delay * 2).coerceAtMost(8_000L)
    }
}

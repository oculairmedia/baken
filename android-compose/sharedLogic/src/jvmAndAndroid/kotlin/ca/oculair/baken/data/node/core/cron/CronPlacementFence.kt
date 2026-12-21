package ca.oculair.baken.data.node.core.cron

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.placement.AgentPlacementGate
import ca.oculair.baken.data.node.placement.InputAdmission
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.withTimeoutOrNull

/** Why the cron fence skips an occurrence (runtime-host-v1 RH-3b.2), with its wire value. */
enum class CronSkipReason(val wire: String) {
    NOT_HOLDER("not_holder"),
    MOVING("moving"),
    UNAVAILABLE(AgentPlacementGate.UNAVAILABLE),
    ;

    internal companion object {
        /** RH-3b.3: the reason for a gate [admission] that did not admit (null: none). */
        fun of(admission: InputAdmission?): CronSkipReason = when {
            admission !is InputAdmission.Refused -> UNAVAILABLE
            admission.placement.state == MOVING.wire -> MOVING
            else -> NOT_HOLDER
        }
    }
}

/** What the cron fence tells letta-code's scheduler (runtime-host-v1 RH-3b.2). */
sealed interface CronFenceAnswer {
    /** The occurrence may be queued, or its turn may start. */
    data object Admit : CronFenceAnswer

    /** The occurrence is skipped and recorded with [reason]; it is never caught up (RH-3b.5). */
    data class Skip(val reason: CronSkipReason) : CronFenceAnswer
}

/** The App Server process that asks the fence; a new one settles every occurrence of the old (RH-3b.2). */
@JvmInline
value class CronSession(val value: String)

/** One cron occurrence, `<task>@<instant>` or `<task>@manual:<uuid>`, as letta-code names it. */
@JvmInline
value class CronOccurrenceId(val value: String)

/**
 * The host side of the cron fence (runtime-host-v1 RH-3b): letta-code's scheduler asks it before it queues a cron
 * occurrence and before the occurrence starts a turn, and settles the occurrence when it is over.
 *
 * An admitted occurrence is in flight from its admission until its settle, or until [ttl] passes without one
 * (RH-3b.4), so a lost settle cannot hold a move's quiesce for good. [close] (a move's quiesce) makes every later
 * answer `moving` until a gate read that began after the close admits again (the move aborted and the core reopened
 * its gate) or [reopen]. An occurrence registers as in flight before the gate is read, so a close during that read
 * refuses it and [inFlight] never misses one.
 *
 * [gate] is read per question, never cached (RH-4). A fence without a gate admits nothing it cannot vouch for: it
 * answers `placement_unavailable` until one is bound.
 */
class CronPlacementFence(
    private val ttl: Duration = DEFAULT_TTL,
    private val clock: TimeSource = TimeSource.Monotonic,
) {
    @Volatile
    internal var gate: AgentPlacementGate? = null

    private val lock = Any()
    private val running = HashMap<CronOccurrenceId, Occurrence>()
    private val closedAt = HashMap<AgentId, Long>()
    private var closes = 0L
    private var session: CronSession? = null

    private class Occurrence(val agent: AgentId, val session: CronSession, val since: TimeMark)

    /** The isolated launch owns a single child generation. A request cannot select or replace it. */
    private var pinned: CronSession? = null

    internal fun pin(child: CronSession) = synchronized(lock) {
        check(pinned == null && session == null)
        pinned = child
    }

    private fun accepts(child: CronSession): Boolean = pinned == null || pinned == child

    /** Answers `admit` or `start` for [ids] of [agent], from the App Server process [session]. */
    suspend fun ask(session: CronSession, agent: AgentId, ids: List<CronOccurrenceId>): CronFenceAnswer {
        val closedBefore = synchronized(lock) {
            if (!accepts(session)) return CronFenceAnswer.Skip(CronSkipReason.UNAVAILABLE)
            register(session, agent, ids)
        }
        val admission = read(agent)
        return synchronized(lock) {
            if (this.session != session) return@synchronized CronFenceAnswer.Skip(CronSkipReason.UNAVAILABLE)
            val answer = decide(agent, closedBefore, admission)
            if (answer != CronFenceAnswer.Admit) ids.forEach(running::remove)
            answer
        }
    }

    /** The occurrences [ids] are over in the App Server process [session]. */
    fun settle(session: CronSession, ids: List<CronOccurrenceId>) {
        trySettle(session, ids)
    }

    internal fun trySettle(session: CronSession, ids: List<CronOccurrenceId>): Boolean = synchronized(lock) {
        if (!accepts(session)) return@synchronized false
        adopt(session)
        ids.forEach(running::remove)
        true
    }

    /** Closes the fence for [agent]: every later question is answered `moving` (RH-3b.4). */
    fun close(agent: AgentId) = synchronized(lock) {
        closes += 1
        closedAt[agent] = closes
    }

    /** Opens the fence for [agent] again. */
    fun reopen(agent: AgentId) = synchronized(lock) { closedAt.remove(agent) }

    /** The occurrences of [agent] queued or started, not yet settled and younger than the TTL. */
    fun inFlight(agent: AgentId): Set<CronOccurrenceId> = synchronized(lock) {
        running.values.removeAll { it.since.elapsedNow() >= ttl }
        running.filterValues { it.agent == agent }.keys.toSet()
    }

    /** RH-3b.3. Caller holds [lock]. A read that began after the close and admits reopens the fence. */
    private fun decide(agent: AgentId, closedBefore: Long?, admission: InputAdmission?): CronFenceAnswer {
        val closedNow = closedAt[agent]
        val admits = admission == InputAdmission.Admit
        val reopens = admits && closedNow != null && closedNow == closedBefore
        if (reopens) closedAt.remove(agent)
        val closed = closedNow != null && !reopens
        return when {
            closed -> CronFenceAnswer.Skip(CronSkipReason.MOVING)
            admits -> CronFenceAnswer.Admit
            else -> CronFenceAnswer.Skip(CronSkipReason.of(admission))
        }
    }

    /** Registers [ids] as in flight and returns the close the agent was under when the read began. */
    private fun register(session: CronSession, agent: AgentId, ids: List<CronOccurrenceId>): Long? {
        adopt(session)
        val now = clock.markNow()
        // `start` re-registers a queued occurrence; it keeps the time it was admitted (RH-3b.4).
        ids.forEach { id -> running[id] = Occurrence(agent, session, running[id]?.since ?: now) }
        return closedAt[agent]
    }

    /** A new App Server process settles every occurrence of the processes before it (RH-3b.2). */
    private fun adopt(next: CronSession) {
        if (session == next) return
        session = next
        running.values.removeAll { it.session != next }
    }

    /** The gate read, bounded so a slow core never stalls the scheduler past its own 2 s wait; late reads as none. */
    private suspend fun read(agent: AgentId): InputAdmission? = try {
        withTimeoutOrNull(GATE_READ_TIMEOUT) { gate?.admission(agent) }
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught", "SwallowedException") e: Exception) {
        // A gate that fails is a gate that could not answer.
        null
    }

    private companion object {
        /** RH-3b.4: an occurrence never settled stops counting after this long. */
        val DEFAULT_TTL = 30.minutes

        /** Shorter than the scheduler's 2 s wait for an answer, so it gets a real one. */
        val GATE_READ_TIMEOUT = 1500.milliseconds
    }
}

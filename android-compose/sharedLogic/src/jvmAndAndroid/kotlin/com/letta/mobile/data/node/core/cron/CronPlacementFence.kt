package com.letta.mobile.data.node.core.cron

import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.node.placement.AgentPlacementGate
import com.letta.mobile.data.node.placement.InputAdmission
import kotlin.coroutines.cancellation.CancellationException

/** What the cron fence tells letta-code's scheduler (runtime-host-v1 RH-3b.2). */
sealed interface CronFenceAnswer {
    /** The occurrence may be queued, or its turn may start. */
    data object Admit : CronFenceAnswer

    /** The occurrence is skipped and recorded with [reason]; it is never caught up (RH-3b.5). */
    data class Skip(val reason: String) : CronFenceAnswer

    companion object {
        const val NOT_HOLDER = "not_holder"
        const val MOVING = "moving"
        const val UNAVAILABLE = AgentPlacementGate.UNAVAILABLE
    }
}

/**
 * The host side of the cron fence (runtime-host-v1 RH-3b): letta-code's scheduler asks it before it queues a cron
 * occurrence and before the occurrence starts a turn, and settles the occurrence when it is over.
 *
 * An admitted occurrence is in flight from its admission until its settle. [close] (a move's quiesce) makes every
 * later answer `moving` until a gate read that began after the close admits again (the move aborted and the core
 * reopened its gate) or [reopen]. An occurrence registers as in flight before the gate is read, so a close during
 * that read refuses it and [inFlight] never misses one.
 *
 * [gate] is read per question, never cached (RH-4). A fence without a gate admits nothing it cannot vouch for: it
 * answers `placement_unavailable` until one is bound.
 */
class CronPlacementFence {
    @Volatile
    internal var gate: AgentPlacementGate? = null

    private val lock = Any()
    private val running = HashMap<String, Occurrence>()
    private val closedAt = HashMap<AgentId, Long>()
    private var closes = 0L
    private var session: String? = null

    private class Occurrence(val agent: AgentId, val session: String)

    /** Answers `admit` or `start` for [ids] of [agent], from the App Server process [session]. */
    suspend fun ask(session: String, agent: AgentId, ids: List<String>): CronFenceAnswer {
        val closedBefore = register(session, agent, ids)
        val admission = read(agent)
        val answer = synchronized(lock) {
            val closedNow = closedAt[agent]
            val reopens = closedNow != null && closedNow == closedBefore && admission == InputAdmission.Admit
            if (reopens) closedAt.remove(agent)
            cronFenceAnswer(closed = closedNow != null && !reopens, admission = admission)
        }
        if (answer != CronFenceAnswer.Admit) settle(session, ids)
        return answer
    }

    /** The occurrences [ids] are over in the App Server process [session]. */
    fun settle(session: String, ids: List<String>) = synchronized(lock) {
        adopt(session)
        ids.forEach(running::remove)
    }

    /** Closes the fence for [agent]: every later question is answered `moving` (RH-3b.4). */
    fun close(agent: AgentId) = synchronized(lock) {
        closes += 1
        closedAt[agent] = closes
    }

    /** Opens the fence for [agent] again. */
    fun reopen(agent: AgentId) = synchronized(lock) { closedAt.remove(agent) }

    /** The occurrences of [agent] queued or started and not yet settled. */
    fun inFlight(agent: AgentId): Set<String> = synchronized(lock) {
        running.filterValues { it.agent == agent }.keys.toSet()
    }

    /** Registers [ids] as in flight and returns the close the agent was under when the read began. */
    private fun register(session: String, agent: AgentId, ids: List<String>): Long? = synchronized(lock) {
        adopt(session)
        ids.forEach { running[it] = Occurrence(agent, session) }
        closedAt[agent]
    }

    /** A new App Server process settles every occurrence of the processes before it (RH-3b.2). */
    private fun adopt(next: String) {
        if (session == next) return
        session = next
        running.values.removeAll { it.session != next }
    }

    private suspend fun read(agent: AgentId): InputAdmission? = try {
        gate?.admission(agent)
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught", "SwallowedException") e: Exception) {
        // A gate that fails is a gate that could not answer.
        null
    }
}

/** RH-3b.3: the answer for a gate [admission] (null: none) while the fence is [closed] or open. */
internal fun cronFenceAnswer(closed: Boolean, admission: InputAdmission?): CronFenceAnswer = when {
    closed -> CronFenceAnswer.Skip(CronFenceAnswer.MOVING)
    admission == InputAdmission.Admit -> CronFenceAnswer.Admit
    admission is InputAdmission.Refused -> CronFenceAnswer.Skip(
        if (admission.placement.state == MOVING_STATE) CronFenceAnswer.MOVING else CronFenceAnswer.NOT_HOLDER,
    )
    else -> CronFenceAnswer.Skip(CronFenceAnswer.UNAVAILABLE)
}

private const val MOVING_STATE = "moving"

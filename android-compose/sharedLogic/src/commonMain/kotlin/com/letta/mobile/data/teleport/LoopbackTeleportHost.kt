package com.letta.mobile.data.teleport

/** An owned process and its pinned runtime connection. Two sockets on one process are one slot. */
internal class LoopbackSlot(val processId: Long, val runtime: TeleportRuntime)

/** The host owns the agent-wide input fence. Closing a client connection never owns this lease. */
internal interface LoopbackReservation {
    val source: LoopbackSlot
    val target: LoopbackSlot

    /** Nothing has been sent to either process. Drop the reservation without recording an outcome. */
    suspend fun releaseUnstarted()

    /** Commit H-1 with the admitted payload before making the target the active process. */
    suspend fun promote(ready: TeleportReady, payload: String)

    /** Persist H-2 before opening the input gate on the source again. */
    suspend fun abort(ready: TeleportReady)

    /** Leave admission closed until recovery determines the outcome of an uncertain exchange. */
    fun fence()
}

/** The node owns process identity, durable replay and writer authority across redials. */
internal interface LoopbackTeleportHost {
    val identity: TeleportSource

    /** Include accepted work until a terminal is confirmed. The responder checks siblings at preflight. */
    fun activeConversations(scope: TeleportRuntimeScope): Set<TeleportRuntimeScope>

    /** Check writer and independent runtime availability separately from sibling activity. */
    suspend fun available(scope: TeleportRuntimeScope): Boolean

    /** Only a genuinely unseen key returns null. Pending, damaged and unavailable history must fail closed. */
    suspend fun replay(key: TeleportKey): TeleportReady?

    /**
     * Atomically verify the writer, key, destination and slots and close agent admission.
     * A sibling admitted after preflight drains under the bounded quiesce before returning the
     * reservation. The selected conversation then drains through its source runtime. The host
     * owns timeout and cancellation recovery until it returns the reservation. Null means no
     * handoff started and must never stand for a busy sibling.
     */
    suspend fun reserve(request: TeleportRequest): LoopbackReservation?
}

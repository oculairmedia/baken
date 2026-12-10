package com.letta.mobile.data.voice.host.client

import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.update

/**
 * One session's standing with the host's single active voice device, as one value that is only ever swapped whole, so no reader
 * sees a half-made change.
 *
 * It follows the claim through to its outcome: a session starts with an [intent] (claim a free device, or take it over from
 * another); an unspent takeover is spent by the turn or call that sends the selection ([spend], once, whoever wins the swap);
 * the host's acceptance of that selection ([accepted]) is what makes the session the device's holder ([holds]); and a loss is
 * the session ending, which the controller does on the host's word. Until the host accepts, the session does not hold the
 * device, so a push the host sent about an earlier holder cannot be taken for this session's loss.
 */
class DeviceOwnership private constructor(intent: DeviceIntent, held: Boolean) {
    private data class Standing(val intent: DeviceIntent, val held: Boolean)

    private val standing = atomic(Standing(intent, held))

    /** What the next selection may do: an unspent takeover, a claim, or nothing. */
    val intent: DeviceIntent get() = standing.value.intent

    /** Whether a takeover is waiting to be spent: an explicit start or a retry that no turn has sent yet. */
    val armed: Boolean get() = standing.value.intent == DeviceIntent.TAKE_OVER

    /** Whether the host has accepted this session as the device's holder, and no new takeover is waiting to be spent. */
    val holds: Boolean get() = standing.value.held

    /** Starts over with [intent]: a takeover holds nothing until the host accepts it, a claim or no intent holds as it stands. */
    fun begin(intent: DeviceIntent) {
        standing.value = Standing(intent, held = intent != DeviceIntent.TAKE_OVER)
    }

    /**
     * The intent for the selection being sent now. A takeover is one act: of concurrent callers only the one that wins the swap
     * gets it, and the session claims from then on (and holds nothing until the host accepts).
     */
    fun spend(): DeviceIntent {
        while (true) {
            val current = standing.value
            if (current.intent != DeviceIntent.TAKE_OVER) return current.intent
            if (standing.compareAndSet(current, Standing(DeviceIntent.CLAIM, held = false))) return DeviceIntent.TAKE_OVER
        }
    }

    /** The host accepted a selection: the session holds the device. An acceptance that arrives while a takeover is unspent is stale. */
    fun accepted() {
        standing.update { if (it.intent == DeviceIntent.TAKE_OVER) it else it.copy(held = true) }
    }

    /** Where ownership starts. */
    companion object {
        /** A loop: a takeover holds nothing until accepted; a claim or no intent holds as it stands. */
        fun forLoop(intent: DeviceIntent): DeviceOwnership = DeviceOwnership(intent, held = intent != DeviceIntent.TAKE_OVER)

        /** A call: it holds nothing until the host accepts it (its selection, or its `live.start`), whatever the intent. */
        fun forCall(intent: DeviceIntent): DeviceOwnership = DeviceOwnership(intent, held = false)
    }
}

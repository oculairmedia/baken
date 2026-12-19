package ca.oculair.baken.ui.screens.pairing

import ca.oculair.baken.data.pairing.PairLink
import ca.oculair.baken.data.pairing.join.machine.JoinApproval
import java.util.concurrent.atomic.AtomicReference

/**
 * A pairing link opened from outside the app (camera scan / deep link), handed
 * to the scan screen exactly once (letta-mobile-dpv7m). Kept only in process
 * memory: it carries a one-time secret, so it never goes into navigation
 * arguments (which are persisted in saved state) or logs.
 */
object PendingPairLink {
    private val pending = AtomicReference<String?>(null)
    /** Bumped on every accepted link, so a screen already showing can take one that arrives later. */
    val arrivals = kotlinx.coroutines.flow.MutableStateFlow(0)
    /** Accepts [raw] only when it is a pairing link or a browser's sign-in code; returns whether it was taken. */
    fun offer(raw: String?): Boolean {
        val value = raw?.trim()?.takeIf { PairLink.isPairLink(it) || JoinApproval.isJoinCode(it) } ?: return false
        pending.set(value)
        arrivals.value += 1
        return true
    }

    /** The waiting link, left in place. */
    fun peek(): String? = pending.get()
    fun take(): String? = pending.getAndSet(null)
}

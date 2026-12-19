package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.data.runtime.TurnStreamIdentity
import ca.oculair.baken.data.runtime.stampPayload
import ca.oculair.baken.runtime.RunId
import ca.oculair.baken.runtime.RuntimeEventPayload
import java.util.Collections
import java.util.WeakHashMap

private val identityByFanout = Collections.synchronizedMap(WeakHashMap<ConversationTurnFanout, TurnStreamIdentity>())

/**
 * Feeds [payload] to this fanout the way production does: stamped by the turn's [TurnStreamIdentity]
 * (one per fanout here, as one fanout serves one turn) before the fanout sees it.
 */
internal suspend fun ConversationTurnFanout.onStampedDraft(payload: RuntimeEventPayload, runId: RunId? = null): Boolean {
    val identity = identityByFanout.getOrPut(this) {
        var minted = 0
        TurnStreamIdentity("turn-1") { "lm-${++minted}" }
    }
    val stamped = identity.stampPayload(payload) ?: return false
    return onDraft(stamped, runId)
}

package ca.oculair.baken.data.turn

import ca.oculair.baken.data.turn.effect.Effect

internal fun abortEffects(named: Boolean, success: Boolean, aborted: Boolean): List<Effect> = buildList {
    if (!success) return@buildList
    if (!named || aborted) add(Effect.SettleAbort)
    if (aborted) add(Effect.ClearApprovals)
}

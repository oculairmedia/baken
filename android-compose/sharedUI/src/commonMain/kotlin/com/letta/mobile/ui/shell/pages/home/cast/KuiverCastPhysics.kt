package com.letta.mobile.ui.shell.pages.home.cast

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect

/**
 * The cast settled by Kuiver's force-directed layout ([KuiverCluster]): Kuiver relaxes the crew into
 * an organic cluster around an anchor. This adapter then pins the anchor to the
 * field's bottom-left corner, folds the cluster into the field, hands the spots nearest the corner to
 * the most active mascots, and moves each one the least it must to stay inside the field and clear
 * of the guards, the held mascots and the ones already placed ([CastSpotSearch]).
 */
internal class KuiverCastPhysics(private val tuning: CastTuning) : CastPhysics {
    private val cluster = KuiverCluster()
    private val search = CastSpotSearch(tuning.step)

    override fun settle(bodies: List<CastBody>, field: CastField, held: Map<String, Offset>): Map<String, Offset> {
        if (bodies.isEmpty() || field.isEmpty) return emptyMap()
        // Busiest first; a tie keeps the order the bodies came in (sortedByDescending is stable).
        val ranked = bodies.sortedByDescending { it.activity }
        val gap = if (field.huddled) tuning.huddleGap else tuning.gap
        val spots = cluster.spots(ranked, ranked.map { it.tile * it.bodyShare }.average().toFloat() + gap)
        val placing = Placing(field, gap, field.guards.map { it.inflate(tuning.guardMargin) })
        ranked.filter { it.id in held }.forEach { body -> placing.put(body, CastRules.keepInside(body, held.getValue(body.id), field)) }
        ranked.filterNot { it.id in held }.forEachIndexed { rank, body ->
            val wanted = Offset(0f, field.height) + spots[rank] - Offset(body.tile / 2f, body.tile / 2f)
            search.nearest(body, wanted, field, placing.blocked)?.let { placing.put(body, it) }
        }
        return placing.placed
    }

    /** The cast placed so far, and what a body still to place must keep clear of. */
    private class Placing(val field: CastField, val gap: Float, guards: List<Rect>) {
        val placed = LinkedHashMap<String, Offset>()
        val blocked = guards.toMutableList()

        fun put(body: CastBody, at: Offset) {
            placed[body.id] = at
            blocked += CastRules.bodyRect(body, at).inflate(gap)
        }
    }
}

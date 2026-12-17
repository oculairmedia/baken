package com.letta.mobile.ui.shell.pages.home.cast

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect

/**
 * The cast settled around an attractor in the field's bottom-left corner: [SpiralCluster] gives the
 * crew an organic cluster shape, and this adapter pins it to the corner, hands the spots nearest the corner to
 * the most active mascots, and moves each one the least it must to stay inside the field and clear
 * of the guards, the held mascots and the ones already placed ([CastSpotSearch]).
 */
internal class ClusterCastPhysics(private val tuning: CastTuning) : CastPhysics {
    private val cluster = SpiralCluster()
    private val search = CastSpotSearch(tuning.step)

    override fun settle(
        bodies: List<CastBody>,
        field: CastField,
        held: Map<String, Offset>,
        anchors: Map<String, PlazaAnchor>,
    ): Map<String, Offset> {
        if (bodies.isEmpty() || field.isEmpty) return emptyMap()
        // Busiest first; a tie keeps the order the bodies came in (sortedByDescending is stable).
        val ranked = bodies.sortedByDescending { it.activity }
        val gap = if (field.huddled) tuning.huddleGap else tuning.gap
        val spots = cluster.spots(ranked.size, ranked.map { it.tile * it.bodyShare }.average().toFloat() + gap)
        val placing = Placing(field, gap, field.guards.map { it.inflate(tuning.guardMargin) })
        ranked.filter { it.id in held && it.tile <= field.width && it.tile <= field.height }
            .forEach { body -> placing.put(body, CastRules.keepInside(body, held.getValue(body.id), field)) }
        // A released drag owns a preferred home, but searching it keeps that home clear of guards and crew.
        ranked.filter { it.id !in held && it.id in anchors }.forEach { body ->
            search.nearest(body, anchors.getValue(body.id).resolve(body, field), field, placing.blocked)?.let { placing.put(body, it) }
        }
        var minimumDistance = 0f
        val corner = Offset(0f, field.height)
        ranked.filter { it.id !in held && it.id !in anchors }.forEachIndexed { rank, body ->
            val wanted = corner + spots[rank] - Offset(body.tile / 2f, body.tile / 2f)
            search.nearest(body, wanted, field, placing.blocked, minimumDistance)?.let {
                placing.put(body, it)
                minimumDistance = (CastRules.bodyRect(body, it).center - corner).getDistance()
            }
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

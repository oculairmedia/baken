package com.letta.mobile.ui.shell.pages.home.cast

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.dp
import com.dk.kuiver.model.Kuiver
import com.dk.kuiver.model.KuiverEdge
import com.dk.kuiver.model.KuiverNode
import com.dk.kuiver.model.NodeDimensions
import com.dk.kuiver.model.layout.LayoutConfig
import kotlin.math.abs
import kotlin.math.hypot
import com.dk.kuiver.model.layout.layout as kuiverLayout

/**
 * The cast settled by Kuiver's force-directed layout. Kuiver relaxes a small graph: an anchor node
 * (the attractor) tied to every mascot, and the mascots chained in order of activity, so they repel
 * each other into an organic cluster around the anchor. This adapter then pins the anchor to the
 * field's bottom-left corner, folds the cluster into the field, hands the spots nearest the corner to
 * the most active mascots, and moves each one the least it must to stay inside the field and clear
 * of the guards, the held mascots and the ones already placed.
 *
 * Kuiver's relaxation depends only on the cast (not on the field or the hands), so it is computed
 * once per cast and reused while a mascot is dragged or the window is resized.
 */
internal class KuiverCastPhysics(private val tuning: CastTuning) : CastPhysics {
    private var shapeKey: List<CastBody>? = null
    private var shape: List<Offset> = emptyList()

    override fun settle(bodies: List<CastBody>, field: CastField, held: Map<String, Offset>): Map<String, Offset> {
        if (bodies.isEmpty() || field.isEmpty) return emptyMap()
        // Busiest first; a tie keeps the order the bodies came in (sortedByDescending is stable).
        val ranked = bodies.sortedByDescending { it.activity }
        val spots = clusterSpots(ranked, field.huddled)
        val gap = if (field.huddled) tuning.huddleGap else tuning.gap
        val blocked = field.guards.map { it.inflate(tuning.guardMargin) }.toMutableList()
        val placed = LinkedHashMap<String, Offset>()
        ranked.filter { it.id in held }.forEach { body ->
            val at = CastRules.keepInside(body, held.getValue(body.id), field)
            placed[body.id] = at
            blocked += CastRules.bodyRect(body, at).inflate(gap)
        }
        ranked.filterNot { it.id in held }.forEachIndexed { rank, body ->
            val corner = Offset(0f, field.height)
            val wanted = corner + spots[rank] - Offset(body.tile / 2f, body.tile / 2f)
            val at = nearestFree(body, wanted, field, blocked) ?: return@forEachIndexed
            placed[body.id] = at
            blocked += CastRules.bodyRect(body, at).inflate(gap)
        }
        return placed
    }

    /**
     * Where each rank wants its centre, from the corner: Kuiver's cluster folded up and to the right,
     * scaled so neighbours stand about a body apart, nearest spot first. The nearest spot is the
     * corner itself, so the busiest mascot is the one the attractor holds.
     */
    private fun clusterSpots(ranked: List<CastBody>, huddled: Boolean): List<Offset> {
        if (shapeKey != ranked) {
            shapeKey = ranked
            shape = relax(ranked)
        }
        val spacing = ranked.map { it.tile * it.bodyShare }.average().toFloat() + if (huddled) tuning.huddleGap else tuning.gap
        val nearest = nearestPair(shape)
        val scaled = if (nearest > 0f) shape.map { it * (spacing / nearest) } else shape
        val first = scaled.firstOrNull() ?: return scaled
        return scaled.map { it - first }
    }

    /** Kuiver's relaxed cluster around the anchor, folded into the up-right quadrant, sorted by distance. */
    private fun relax(ranked: List<CastBody>): List<Offset> {
        val graph = Kuiver()
        graph.addNode(KuiverNode(ANCHOR, NodeDimensions(ANCHOR_SIDE.dp, ANCHOR_SIDE.dp)))
        ranked.forEach { body ->
            val side = (body.tile * body.bodyShare).dp
            graph.addNode(KuiverNode(body.id, NodeDimensions(side, side)))
            graph.addEdge(KuiverEdge(ANCHOR, body.id))
        }
        ranked.zipWithNext { a, b -> graph.addEdge(KuiverEdge(a.id, b.id)) }
        val laid = kuiverLayout(graph, LayoutConfig.ForceDirected(ITERATIONS, REPULSION, ATTRACTION, DAMPING, SPACE, SPACE))
        val anchor = laid.nodes[ANCHOR]?.position ?: Offset.Zero
        return ranked
            .map { body -> (laid.nodes[body.id]?.position ?: anchor) - anchor }
            .map { Offset(abs(it.x), -abs(it.y)) }
            .sortedBy { it.getDistance() }
    }

    /**
     * The tile top-left nearest [wanted] whose tile is inside [field] and whose body covers nothing
     * in [blocked]; null when the field has no such spot. Candidates are [CastTuning.step] apart, in
     * rings around the wanted spot, nearest ring first, so a spot that is free or nearly free costs a
     * handful of checks rather than a sweep of the field.
     */
    private fun nearestFree(body: CastBody, wanted: Offset, field: CastField, blocked: List<Rect>): Offset? {
        val start = CastRules.keepInside(body, wanted, field)
        if (isFree(body, start, blocked)) return start
        val step = tuning.step.coerceAtLeast(MIN_STEP)
        val room = Offset(field.width - body.tile, field.height - body.tile)
        if (room.x < 0f || room.y < 0f) return null
        val search = RingSearch(start, step, room)
        val rings = (maxOf(room.x, room.y) / step).toInt() + 1
        for (ring in 1..rings) {
            search.ring(ring) { at -> isFree(body, at, blocked) }
            // Every spot in a further ring is at least that ring's radius away.
            if (search.bestDistance <= (ring + 1) * step) break
        }
        return search.best
    }

    private fun isFree(body: CastBody, at: Offset, blocked: List<Rect>): Boolean {
        val rect = CastRules.bodyRect(body, at)
        return blocked.none { CastRules.overlaps(rect, it) }
    }

    private fun nearestPair(points: List<Offset>): Float {
        var nearest = Float.MAX_VALUE
        for (i in points.indices) for (j in i + 1 until points.size) nearest = minOf(nearest, (points[i] - points[j]).getDistance())
        return if (nearest == Float.MAX_VALUE) points.firstOrNull()?.getDistance() ?: 0f else nearest
    }

    /** The nearest free spot found so far around [start], ring by ring, within [room]. */
    private class RingSearch(val start: Offset, val step: Float, val room: Offset) {
        var best: Offset? = null
            private set
        var bestDistance = Float.MAX_VALUE
            private set

        /** The spots [ring] steps out (its square's edge), each offered to [free]. */
        fun ring(ring: Int, free: (Offset) -> Boolean) {
            for (i in -ring..ring) {
                offer(i, -ring, free)
                offer(i, ring, free)
                if (i != -ring && i != ring) {
                    offer(-ring, i, free)
                    offer(ring, i, free)
                }
            }
        }

        private fun offer(dx: Int, dy: Int, free: (Offset) -> Boolean) {
            val px = start.x + dx * step
            val py = start.y + dy * step
            if (px !in 0f..room.x || py !in 0f..room.y) return
            val distance = hypot(px - start.x, py - start.y)
            if (distance >= bestDistance) return
            val at = Offset(px, py)
            if (free(at)) {
                best = at
                bestDistance = distance
            }
        }
    }

    private companion object {
        const val ANCHOR = "cast-anchor"
        const val ANCHOR_SIDE = 1f

        /** Kuiver's relaxation: enough passes for a dozen bodies to settle, in a fixed square space. */
        const val ITERATIONS = 240
        const val REPULSION = 3200f
        const val ATTRACTION = 0.14f
        const val DAMPING = 0.82f
        const val SPACE = 1000f

        const val MIN_STEP = 1f
    }
}

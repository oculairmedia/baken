package com.letta.mobile.ui.shell.pages.home.cast

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.dp
import com.dk.kuiver.model.Kuiver
import com.dk.kuiver.model.KuiverEdge
import com.dk.kuiver.model.KuiverNode
import com.dk.kuiver.model.NodeDimensions
import com.dk.kuiver.model.layout.LayoutConfig
import kotlin.math.abs
import com.dk.kuiver.model.layout.layout as kuiverLayout

/**
 * The cast's organic shape, from Kuiver's force-directed layout. Kuiver relaxes a small graph: an
 * anchor node (the attractor) tied to every mascot, and the mascots chained in order of activity, so
 * they repel each other into a cluster around the anchor. The relaxation depends only on the cast, so
 * it is computed once per cast and reused while a mascot is dragged or the window is resized.
 */
internal class KuiverCluster {
    private var key: List<CastBody>? = null
    private var shape: List<Offset> = emptyList()

    /**
     * Where each rank (busiest first) wants its centre, from the corner: the cluster folded up and to
     * the right, scaled so neighbours stand [spacing] apart, nearest spot first. The nearest spot is
     * the corner itself, so the busiest mascot is the one the attractor holds.
     */
    fun spots(ranked: List<CastBody>, spacing: Float): List<Offset> {
        if (key != ranked) {
            key = ranked
            shape = relax(ranked)
        }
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

    /** The shortest distance between two of [points] (a lone point's distance from the anchor). */
    private fun nearestPair(points: List<Offset>): Float {
        val nearest = points.indices.minOfOrNull { i -> closestAfter(points, i) } ?: Float.MAX_VALUE
        return if (nearest == Float.MAX_VALUE) points.firstOrNull()?.getDistance() ?: 0f else nearest
    }

    private fun closestAfter(points: List<Offset>, i: Int): Float =
        (i + 1 until points.size).minOfOrNull { j -> (points[i] - points[j]).getDistance() } ?: Float.MAX_VALUE

    private companion object {
        const val ANCHOR = "cast-anchor"
        const val ANCHOR_SIDE = 1f

        /** Kuiver's relaxation: enough passes for a dozen bodies to settle, in a fixed square space. */
        const val ITERATIONS = 240
        const val REPULSION = 3200f
        const val ATTRACTION = 0.14f
        const val DAMPING = 0.82f
        const val SPACE = 1000f
    }
}

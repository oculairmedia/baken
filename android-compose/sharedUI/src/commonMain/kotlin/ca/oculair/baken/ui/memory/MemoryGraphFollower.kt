package ca.oculair.baken.ui.memory

import ca.oculair.baken.data.memory.graph.MemoryGraphBounds
import ca.oculair.baken.data.memory.graph.MemoryGraphLayout
import ca.oculair.baken.data.memory.graph.MemoryGraphPoint
import kotlin.math.hypot

/**
 * Two low-pass stages: the guide follows the solver with bounded travel, and the drawn
 * point follows the guide. Keeping the guide across retargets preserves momentum even
 * if the solver changes direction. Neither stage skips ahead after a missed frame.
 */
internal class MemoryGraphFollower {
    private val guides = mutableMapOf<String, MemoryGraphPoint>()

    fun retain(layout: MemoryGraphLayout) {
        guides.keys.retainAll(layout.positions.keys)
    }

    fun pin(id: String) {
        guides.remove(id)
    }

    fun advance(shown: MemoryGraphLayout, target: MemoryGraphLayout): MemoryGraphLayout {
        val positions = target.positions.mapValues { (id, end) ->
            val start = shown[id] ?: end
            val guide = (guides[id] ?: start).towards(end)
            guides[id] = guide
            start.towards(guide)
        }
        return MemoryGraphLayout(positions, MemoryGraphBounds.of(positions.values))
    }

    private fun MemoryGraphPoint.towards(end: MemoryGraphPoint): MemoryGraphPoint {
        val dx = end.x - x
        val dy = end.y - y
        val distance = hypot(dx, dy)
        if (distance < REST_EPSILON) return end
        val gain = minOf(RESPONSE, MAX_TRAVEL / distance)
        return MemoryGraphPoint(x + gain * dx, y + gain * dy)
    }

    private companion object {
        const val RESPONSE = 0.2f
        const val MAX_TRAVEL = 3.5f
        const val REST_EPSILON = 0.01f
    }
}

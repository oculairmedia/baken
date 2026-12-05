package com.letta.mobile.ui.shell.pages.home.cast

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import kotlin.math.hypot

/**
 * Finds where a mascot can stand: the tile top-left nearest the one it wants whose tile is inside the
 * field and whose body covers nothing blocked. Candidates are [step] apart, in rings around the
 * wanted spot, nearest ring first, so a spot that is free or nearly free costs a handful of checks
 * rather than a sweep of the field.
 */
internal class CastSpotSearch(step: Float) {
    private val step = step.coerceAtLeast(MIN_STEP)

    /** The free spot nearest [wanted] for [body], or null when [field] has none. */
    fun nearest(
        body: CastBody,
        wanted: Offset,
        field: CastField,
        blocked: List<Rect>,
        minimumCornerDistance: Float = 0f,
    ): Offset? {
        val room = Offset(field.width - body.tile, field.height - body.tile)
        if (room.x < 0f || room.y < 0f) return null
        val start = CastRules.keepInside(body, wanted, field)
        val corner = Offset(0f, field.height)
        val free: (Offset) -> Boolean = { at ->
            (CastRules.bodyRect(body, at).center - corner).getDistance() + DISTANCE_EPSILON >= minimumCornerDistance &&
                isFree(body, at, blocked)
        }
        if (free(start)) return start
        val rings = Rings(start, step, room)
        val count = (maxOf(room.x, room.y) / step).toInt() + 1
        for (ring in 1..count) {
            rings.walk(ring, free)
            // Every spot in a further ring is at least that ring's radius away.
            if (rings.bestDistance <= (ring + 1) * step) break
        }
        return rings.best
    }

    private fun isFree(body: CastBody, at: Offset, blocked: List<Rect>): Boolean {
        val rect = CastRules.bodyRect(body, at)
        return blocked.none { CastRules.overlaps(rect, it) }
    }

    /** The nearest free spot found so far around [start], ring by ring, within [room]. */
    private class Rings(val start: Offset, val step: Float, val room: Offset) {
        var best: Offset? = null
            private set
        var bestDistance = Float.MAX_VALUE
            private set

        /** The spots [ring] steps out (its square's edge), each offered to [free]. */
        fun walk(ring: Int, free: (Offset) -> Boolean) {
            for (i in -ring..ring) {
                offer(Offset(i * step, -ring * step), free)
                offer(Offset(i * step, ring * step), free)
                if (i != -ring && i != ring) {
                    offer(Offset(-ring * step, i * step), free)
                    offer(Offset(ring * step, i * step), free)
                }
            }
        }

        private fun offer(delta: Offset, free: (Offset) -> Boolean) {
            val at = start + delta
            if (!inRoom(at)) return
            val distance = hypot(delta.x, delta.y)
            if (distance < bestDistance && free(at)) {
                best = at
                bestDistance = distance
            }
        }

        private fun inRoom(at: Offset): Boolean = at.x in 0f..room.x && at.y in 0f..room.y
    }

    private companion object {
        const val MIN_STEP = 1f
        const val DISTANCE_EPSILON = 0.001f
    }
}

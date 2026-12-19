package ca.oculair.baken.ui.shell.pages.home.cast

import androidx.compose.ui.geometry.Offset

/**
 * The cast's model: the [physics] settles the bodies in the field, and a hand can take one out of
 * the sim. While a mascot is [hold]-ed it stands where the hand is (kept in the field) and the rest
 * make room; on [release] the sim takes it over again and it settles back among them. Changes only
 * mark the model; [spots] settles once, on whatever thread reads it, so a burst of changes (a drag)
 * costs one settle. Not thread-safe: one reader at a time (the stage settles it off the main thread,
 * one batch after another).
 */
internal class MascotCastSim(private val physics: CastPhysics) {
    private var bodies: List<CastBody> = emptyList()
    private var castField: CastField? = null
    private val held = LinkedHashMap<String, Offset>()
    private var anchors: Map<String, PlazaAnchor> = emptyMap()
    private var settled: Map<String, Offset> = emptyMap()
    private var dirty = false

    /** Each body's tile top-left, a held one exactly where it is held; settles first if anything changed. */
    val spots: Map<String, Offset>
        get() {
            if (dirty) {
                dirty = false
                settled = castField?.let { physics.settle(bodies, it, held, anchors) } ?: emptyMap()
            }
            return settled
        }

    /** The cast or the field changed (new agents, a resize, a guard moved). */
    fun update(bodies: List<CastBody>, field: CastField) {
        if (bodies == this.bodies && field == castField) return
        this.bodies = bodies
        castField = field
        held.keys.retainAll(bodies.mapTo(HashSet()) { it.id })
        dirty = true
    }

    /** Replaces persistent homes after a restore or a completed drag. */
    fun updateAnchors(anchors: Map<String, PlazaAnchor>) {
        val retained = anchors.filterKeys { anchorId -> bodies.any { it.id == anchorId } }
        if (this.anchors != retained) {
            this.anchors = retained
            dirty = true
        }
    }

    /** The hand has [id] at [topLeft] (its tile's top-left): it leaves the sim until [release]. */
    fun hold(id: String, topLeft: Offset) {
        if (bodies.none { it.id == id }) return
        held[id] = topLeft
        dirty = true
    }

    /** The hand let go of [id]: the sim takes it over again. */
    fun release(id: String) {
        if (held.remove(id) != null) dirty = true
    }

    fun isHeld(id: String): Boolean = id in held
}

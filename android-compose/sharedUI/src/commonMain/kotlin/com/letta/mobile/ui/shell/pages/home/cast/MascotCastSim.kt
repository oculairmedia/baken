package com.letta.mobile.ui.shell.pages.home.cast

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset

/**
 * The living cast: the [physics] settles the bodies in the field, and a hand can take one out of the
 * sim. While a mascot is [hold]-ed it stands where the hand is (kept in the field) and the rest make
 * room; on [release] the sim takes it over again and it settles back among them. [spots] is what the
 * stage draws toward: each body's tile top-left, a held one exactly where it is held.
 */
@Stable
internal class MascotCastSim(private val physics: CastPhysics) {
    private var bodies: List<CastBody> = emptyList()
    private var field: CastField? = null
    private val held = LinkedHashMap<String, Offset>()

    var spots: Map<String, Offset> by mutableStateOf(emptyMap())
        private set

    /** The cast or the field changed (new agents, a resize, a guard moved): settle again. */
    fun update(bodies: List<CastBody>, field: CastField) {
        if (bodies == this.bodies && field == this.field) return
        this.bodies = bodies
        this.field = field
        held.keys.retainAll(bodies.mapTo(HashSet()) { it.id })
        settle()
    }

    /** The hand has [id] at [topLeft] (its tile's top-left): it leaves the sim until [release]. */
    fun hold(id: String, topLeft: Offset) {
        if (bodies.none { it.id == id }) return
        held[id] = topLeft
        settle()
    }

    /** The hand let go of [id]: the sim takes it over again. */
    fun release(id: String) {
        if (held.remove(id) != null) settle()
    }

    fun isHeld(id: String): Boolean = id in held

    private fun settle() {
        val field = field ?: return
        spots = physics.settle(bodies, field, held)
    }
}

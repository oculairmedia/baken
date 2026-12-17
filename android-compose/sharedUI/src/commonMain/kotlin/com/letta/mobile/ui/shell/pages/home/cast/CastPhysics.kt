package com.letta.mobile.ui.shell.pages.home.cast

import androidx.compose.runtime.Immutable
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect

/*
 * The mascot cast's physics port. Everything here is in dp as plain floats, measured from the
 * container's top-left, so a sim can be checked without a screen.
 */

/**
 * One mascot the cast places: its [id], its square [tile]'s side, the share of the tile its body
 * covers ([bodyShare]), and its [activity]. The more active a mascot, the nearer the attractor it
 * stands; ties keep the order the bodies came in.
 */
@Immutable
internal data class CastBody(val id: String, val tile: Float, val bodyShare: Float, val activity: Int)

/**
 * Where the cast may stand: a [width] by [height] container whose bottom-left corner is the
 * attractor, and the [guards] (text, rows, the rail) no body may ever cover. [huddled] draws the crew
 * closer together.
 */
@Immutable
internal data class CastField(val width: Float, val height: Float, val guards: List<Rect> = emptyList(), val huddled: Boolean = false) {
    /** No room at all: nothing can stand here. */
    val isEmpty: Boolean get() = width <= 0f || height <= 0f
}

/**
 * The cast's spacing: the [gap] kept between two bodies (and [huddleGap] while huddled), the
 * [guardMargin] kept clear around a guard, and the [step] a free spot is searched in.
 */
@Immutable
internal data class CastTuning(val gap: Float, val huddleGap: Float, val guardMargin: Float, val step: Float)

/**
 * A physics engine that settles the cast in a field. Engines are swappable behind this port: an
 * adapter does only placement and must keep the cast's rules, which [CastRules] checks.
 */
internal interface CastPhysics {
    /**
     * Each body's tile top-left once settled. A body that is [held] (dragged) stands where it is
     * held, kept inside the field; the others settle around it. A body with no room is left out
     * rather than squeezed, clipped or laid over a guard.
     */
    fun settle(
        bodies: List<CastBody>,
        field: CastField,
        held: Map<String, Offset>,
        anchors: Map<String, PlazaAnchor> = emptyMap(),
    ): Map<String, Offset>
}

/** The rules every settled cast keeps, whatever engine placed it. */
internal object CastRules {
    /** [body]'s body rect (the drawn character, not its padded tile) with its tile at [topLeft]. */
    fun bodyRect(body: CastBody, topLeft: Offset): Rect {
        val side = body.tile * body.bodyShare
        val inset = (body.tile - side) / 2f
        return Rect(topLeft.x + inset, topLeft.y + inset, topLeft.x + inset + side, topLeft.y + inset + side)
    }

    /** [body]'s whole tile with its top-left at [topLeft]. */
    fun tileRect(body: CastBody, topLeft: Offset): Rect = Rect(topLeft, androidx.compose.ui.geometry.Size(body.tile, body.tile))

    /** [topLeft] moved the least so [body]'s whole tile sits inside [field]. */
    fun keepInside(body: CastBody, topLeft: Offset, field: CastField): Offset = Offset(
        topLeft.x.coerceIn(0f, (field.width - body.tile).coerceAtLeast(0f)),
        topLeft.y.coerceIn(0f, (field.height - body.tile).coerceAtLeast(0f)),
    )

    /** True when [a] and [b] share any area (touching edges do not count). */
    fun overlaps(a: Rect, b: Rect): Boolean = a.left < b.right && b.left < a.right && a.top < b.bottom && b.top < a.bottom
}

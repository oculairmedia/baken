package com.letta.mobile.ui.shell.pages.home.cast

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The cast's geometry at every viewport the shell supports: the sim settles the crew toward the
 * bottom-left corner, the busiest nearest, every tile inside the container, no body over a guard
 * (the greeting's lines, the running row, Recent, the rail) or over another body; a dragged mascot
 * stands under the hand and goes back to the sim's spot when let go.
 */
class ClusterCastPhysicsTest {
    private val tuning = CastTuning(gap = 4f, huddleGap = 0f, guardMargin = 4f, step = 4f)

    private val crew = (1..CREW).map { index ->
        CastBody("agent-$index", tile = SIZES[index % SIZES.size], bodyShare = BODY_SHARE, activity = (index * ACTIVITY_SPREAD) % CREW)
    }

    private fun field(viewport: Float, huddled: Boolean = false): CastField {
        val width = viewport - GUTTER * 2
        val height = LINES_HEIGHT + BAND
        val guards = listOf(
            Rect(0f, 0f, LINE_WIDTH, LINE_HEIGHT),
            // The status line wraps across most of a phone, but is short on a wide page.
            Rect(0f, LINE_HEIGHT + LINE_GAP, minOf(width * STATUS_SHARE, STATUS_MAX), LINES_HEIGHT),
            // The running row and Recent sit under the greeting; reaching in a little must still repel.
            Rect(0f, height - INTRUSION, width, height + ROW_HEIGHT),
            // The rail is beside the page; one that overlaps its start edge must still repel.
            Rect(-RAIL_WIDTH, 0f, INTRUSION, height),
        )
        return CastField(width, height, guards, huddled)
    }

    private fun assertKeepsTheRules(bodies: List<CastBody>, field: CastField, spots: Map<String, Offset>, where: String) {
        val byId = bodies.associateBy { it.id }
        val placed = spots.map { (id, at) -> byId.getValue(id) to at }
        placed.forEach { (body, at) ->
            val tile = CastRules.tileRect(body, at)
            val inside = tile.left >= 0f && tile.top >= 0f && tile.right <= field.width + EDGE && tile.bottom <= field.height + EDGE
            assertTrue(inside, "${body.id} clipped $where: $tile")
            val rect = CastRules.bodyRect(body, at)
            field.guards.forEach { guard -> assertFalse(CastRules.overlaps(rect, guard), "${body.id} covers $guard $where") }
        }
        placed.forEachIndexed { i, (a, atA) ->
            placed.drop(i + 1).forEach { (b, atB) ->
                assertFalse(CastRules.overlaps(CastRules.bodyRect(a, atA), CastRules.bodyRect(b, atB)), "${a.id} on ${b.id} $where")
            }
        }
    }

    @Test
    fun theCastKeepsItsRulesAtEveryViewport() {
        VIEWPORTS.forEach { viewport ->
            listOf(false, true).forEach { huddled ->
                val field = field(viewport, huddled)
                val spots = ClusterCastPhysics(tuning).settle(crew, field, emptyMap())
                assertTrue(spots.isNotEmpty(), "someone stands at $viewport")
                assertKeepsTheRules(crew, field, spots, "at $viewport huddled=$huddled")
            }
        }
    }

    @Test
    fun aWiderPageFitsMoreMascots() {
        val counts = VIEWPORTS.map { ClusterCastPhysics(tuning).settle(crew, field(it), emptyMap()).size }
        assertTrue(counts.last() > counts.first(), "counts $counts")
    }

    @Test
    fun theBusiestStandsNearestTheCorner() {
        VIEWPORTS.forEach { viewport ->
            val field = field(viewport)
            val spots = ClusterCastPhysics(tuning).settle(crew, field, emptyMap())
            val corner = Offset(0f, field.height)
            val distances = spots.map { (id, at) ->
                id to (CastRules.bodyRect(crew.first { it.id == id }, at).center - corner).getDistance()
            }
            val busiest = crew.maxBy { it.activity }
            assertTrue(busiest.id in spots, "the busiest always finds room at $viewport")
            assertEquals(busiest.id, distances.minBy { it.second }.first, "nearest the corner at $viewport")
        }
    }

    @Test
    fun theSameCastSettlesTheSameWay() {
        val field = field(VIEWPORTS.last())
        assertEquals(ClusterCastPhysics(tuning).settle(crew, field, emptyMap()), ClusterCastPhysics(tuning).settle(crew, field, emptyMap()))
    }

    @Test
    fun aCrampedFieldLeavesMascotsOutRatherThanBreakingTheRules() {
        val field = CastField(SIZES.max() + 1f, SIZES.max() + 1f)
        val spots = ClusterCastPhysics(tuning).settle(crew, field, emptyMap())
        assertTrue(spots.size in 1 until crew.size)
        assertKeepsTheRules(crew, field, spots, "cramped")
    }

    @Test
    fun aDraggedMascotFollowsTheHandAndGoesBackToTheSimWhenReleased() {
        VIEWPORTS.forEach { viewport ->
            val field = field(viewport)
            val sim = MascotCastSim(ClusterCastPhysics(tuning))
            sim.update(crew, field)
            val settled = sim.spots
            val id = settled.keys.first()
            val body = crew.first { it.id == id }
            val hand = Offset(field.width / 2f, 0f)

            sim.hold(id, hand)
            assertTrue(sim.isHeld(id))
            assertEquals(CastRules.keepInside(body, hand, field), sim.spots[id], "under the hand at $viewport")
            // The rest make room: no settled body stands on the held one.
            val held = CastRules.bodyRect(body, sim.spots.getValue(id))
            sim.spots.filterKeys { it != id }.forEach { (other, at) ->
                val rect = CastRules.bodyRect(crew.first { it.id == other }, at)
                assertFalse(CastRules.overlaps(held, rect), "$other under the held one at $viewport")
            }

            sim.release(id)
            assertFalse(sim.isHeld(id))
            assertEquals(settled, sim.spots, "back to the sim's spots at $viewport")
            assertKeepsTheRules(crew, field, sim.spots, "after release at $viewport")
        }
    }

    @Test
    fun aHandOutsideTheContainerIsKeptInside() {
        val field = field(VIEWPORTS.first())
        val sim = MascotCastSim(ClusterCastPhysics(tuning))
        sim.update(crew, field)
        val id = sim.spots.keys.first()
        sim.hold(id, Offset(-OUTSIDE, field.height + OUTSIDE))
        val at = sim.spots.getValue(id)
        val tile = CastRules.tileRect(crew.first { it.id == id }, at)
        assertTrue(tile.left >= 0f && tile.bottom <= field.height + EDGE, "held tile $tile")
        assertNotEquals(Offset(-OUTSIDE, field.height + OUTSIDE), at)
    }

    @Test
    fun oversizedTilesAreOmittedEvenWhenUnblockedOrHeld() {
        val body = CastBody("large", 100f, BODY_SHARE, 1)
        val physics = ClusterCastPhysics(tuning)
        listOf(CastField(60f, 172f), CastField(172f, 60f)).forEach { field ->
            assertTrue(physics.settle(listOf(body), field, emptyMap()).isEmpty())
            assertTrue(physics.settle(listOf(body), field, mapOf(body.id to Offset.Zero)).isEmpty())
        }
    }

    @Test
    fun guardDisplacementDoesNotPutAQuieterMascotCloserToTheCorner() {
        val field = CastField(400f, 200f, listOf(Rect(70f, 0f, 170f, 200f)))
        val bodies = listOf(CastBody("busy", 100f, BODY_SHARE, 2), CastBody("idle", 72f, BODY_SHARE, 1))
        val spots = ClusterCastPhysics(tuning).settle(bodies, field, emptyMap())
        val corner = Offset(0f, field.height)
        val busyDistance = (CastRules.bodyRect(bodies[0], spots.getValue("busy")).center - corner).getDistance()
        val idleDistance = (CastRules.bodyRect(bodies[1], spots.getValue("idle")).center - corner).getDistance()
        assertTrue(idleDistance >= busyDistance, "idle $idleDistance is nearer than busy $busyDistance")
    }

    @Test
    fun aResizeSettlesTheCastAgain() {
        val sim = MascotCastSim(ClusterCastPhysics(tuning))
        sim.update(crew, field(VIEWPORTS.first()))
        val narrow = sim.spots
        sim.update(crew, field(VIEWPORTS.last()))
        assertNotEquals(narrow, sim.spots)
        assertKeepsTheRules(crew, field(VIEWPORTS.last()), sim.spots, "after a resize")
    }

    private companion object {
        val VIEWPORTS = listOf(360f, 700f, 760f, 1200f)
        val SIZES = listOf(72f, 84f, 100f)
        const val CREW = 12
        const val ACTIVITY_SPREAD = 5
        const val BODY_SHARE = 0.6f
        const val GUTTER = 16f
        const val LINE_WIDTH = 180f
        const val LINE_HEIGHT = 32f
        const val LINE_GAP = 4f
        const val LINES_HEIGHT = 56f
        const val STATUS_SHARE = 0.9f
        const val STATUS_MAX = 320f
        const val BAND = 116f
        const val ROW_HEIGHT = 40f
        const val INTRUSION = 8f
        const val RAIL_WIDTH = 72f
        const val OUTSIDE = 500f
        const val EDGE = 0.01f
    }
}

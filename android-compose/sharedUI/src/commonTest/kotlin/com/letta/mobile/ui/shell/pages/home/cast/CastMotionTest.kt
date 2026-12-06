package com.letta.mobile.ui.shell.pages.home.cast

import androidx.compose.ui.geometry.Offset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The cast's motion: eases to its spots without overshoot, then stops (no more frames); a held
 * mascot sits exactly under the hand; a released one eases back to the spot the sim gives it.
 */
class CastMotionTest {
    private fun motion() = CastMotion(CastFrame(STIFFNESS, ENTER_SECONDS))

    private fun CastMotion.positionOf(id: String): Offset? = slots.firstOrNull { it.id == id }?.position

    private fun CastMotion.slot(id: String): CastSlot = slots.first { it.id == id }

    /** Steps at 60 fps until the motion stops; the number of frames it took. */
    private fun CastMotion.settle(): Int {
        var frames = 0
        while (moving && frames < MAX_FRAMES) {
            step(FRAME)
            frames++
        }
        return frames
    }

    @Test
    fun aNewCastFadesInWhereItStandsAndThenStops() {
        val motion = motion()
        motion.retarget(mapOf("a" to Offset(10f, 20f)))
        val slot = motion.slots.single()
        assertEquals(10f, slot.x.floatValue)
        assertEquals(20f, slot.y.floatValue)
        val frames = motion.settle()
        assertFalse(motion.moving)
        assertTrue(frames < MAX_FRAMES, "settles")
        assertEquals(1f, slot.shown.floatValue)
        assertEquals(Offset(10f, 20f), motion.positionOf("a"), "no travel on the way in")
    }

    @Test
    fun aNewSpotIsReachedWithoutOvershootAndThenTheMotionStops() {
        val motion = motion()
        motion.retarget(mapOf("a" to Offset.Zero))
        motion.settle()
        motion.retarget(mapOf("a" to Offset(TRAVEL, 0f)))
        var last = 0f
        var frames = 0
        while (motion.moving && frames < MAX_FRAMES) {
            motion.step(FRAME)
            val x = motion.positionOf("a")!!.x
            assertTrue(x >= last - EDGE && x <= TRAVEL + EDGE, "monotone, no overshoot: $x after $last")
            last = x
            frames++
        }
        assertFalse(motion.moving, "stopped after $frames frames")
        assertEquals(Offset(TRAVEL, 0f), motion.positionOf("a"))
        val steps = motion.steps
        // Settled: nothing asks for frames, so no step runs until something wakes it.
        assertFalse(motion.moving)
        assertEquals(steps, motion.steps)
    }

    @Test
    fun retargetingWhileMovingDoesNotOvershootTheNewSpot() {
        val motion = motion()
        motion.retarget(mapOf("a" to Offset.Zero))
        motion.settle()
        motion.retarget(mapOf("a" to Offset(TRAVEL, 0f)))
        motion.step(FRAME)
        val target = motion.positionOf("a")!!.x + 2f
        motion.retarget(mapOf("a" to Offset(target, 0f)))
        while (motion.moving) {
            motion.step(FRAME)
            assertTrue(motion.positionOf("a")!!.x <= target + EDGE, "overshot $target")
        }
    }

    @Test
    fun enablingReducedMotionDuringMotionSnapsOnTheNextFrame() {
        val motion = motion()
        motion.retarget(mapOf("a" to Offset.Zero))
        motion.settle()
        motion.retarget(mapOf("a" to Offset(TRAVEL, 0f)))
        motion.step(FRAME)
        assertTrue(motion.slot("a").position.x < TRAVEL)
        motion.snap = true
        motion.step(FRAME)
        assertEquals(Offset(TRAVEL, 0f), motion.slot("a").position)
    }

    @Test
    fun resizingClampsCurrentAndHeldPositionsImmediately() {
        val motion = motion()
        val body = CastBody("a", 100f, 0.6f, 1)
        motion.retarget(mapOf("a" to Offset(280f, 0f)))
        motion.hold(motion.slot("a"), Offset(280f, 0f))
        motion.step(FRAME)
        motion.constrain(listOf(body), CastField(340f, 200f))
        assertEquals(Offset(240f, 0f), motion.slot("a").position)
        assertEquals(240f, motion.slot("a").x.floatValue)
        motion.release(motion.slot("a"))
        motion.constrain(listOf(body), CastField(200f, 200f))
        assertEquals(Offset(100f, 0f), motion.slot("a").position)
    }

    @Test
    fun aHeldMascotFollowsTheHandExactlyAndEasesBackWhenReleased() {
        val motion = motion()
        motion.retarget(mapOf("a" to Offset(5f, 5f), "b" to Offset(100f, 5f)))
        motion.settle()
        motion.hold(motion.slot("a"), Offset(60f, 40f))
        motion.step(FRAME)
        assertEquals(Offset(60f, 40f), motion.positionOf("a"), "under the hand at once")
        // The sim's next spots do not move a held mascot.
        motion.retarget(mapOf("a" to Offset(5f, 5f), "b" to Offset(150f, 5f)))
        motion.step(FRAME)
        assertEquals(Offset(60f, 40f), motion.positionOf("a"))
        motion.release(motion.slot("a"))
        motion.retarget(mapOf("a" to Offset(5f, 5f), "b" to Offset(150f, 5f)))
        motion.settle()
        assertEquals(Offset(5f, 5f), motion.positionOf("a"), "back at the sim's spot")
        assertFalse(motion.moving)
    }

    @Test
    fun reducedMotionSnapsInOneStep() {
        val motion = motion()
        motion.snap = true
        motion.retarget(mapOf("a" to Offset.Zero))
        motion.retarget(mapOf("a" to Offset(TRAVEL, TRAVEL)))
        motion.step(FRAME)
        assertEquals(Offset(TRAVEL, TRAVEL), motion.positionOf("a"))
        assertEquals(1f, motion.slots.single().shown.floatValue)
        assertFalse(motion.moving)
    }

    @Test
    fun aSlotThatStaysKeepsItsStateWhenTheCastChanges() {
        val motion = motion()
        motion.retarget(mapOf("a" to Offset(1f, 1f)))
        motion.settle()
        val slot = motion.slots.single()
        motion.retarget(mapOf("b" to Offset(50f, 1f), "a" to Offset(1f, 1f)))
        assertEquals(listOf("b", "a"), motion.slots.map { it.id })
        assertTrue(motion.slots[1] === slot, "the same slot, so its mascot is not recreated")
        assertEquals(1f, slot.shown.floatValue)
    }

    private companion object {
        const val STIFFNESS = 400f
        const val ENTER_SECONDS = 0.19f
        const val FRAME = 1f / 60f
        const val MAX_FRAMES = 600
        const val TRAVEL = 200f
        const val EDGE = 0.001f
    }
}

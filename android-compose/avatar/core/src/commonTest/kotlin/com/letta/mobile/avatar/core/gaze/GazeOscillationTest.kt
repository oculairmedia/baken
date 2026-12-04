package com.letta.mobile.avatar.core.gaze

import com.letta.mobile.avatar.core.model.AvatarState
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The side-to-side swing: a pointer that keeps moving a little to the left of the companion while the
 * agent works, with the reply's live edge up and to the right. The cursor's habituated interest used to
 * chatter across one threshold, so the look ping-ponged between the hand and the reply every couple of
 * seconds for as long as the hand moved. With the re-arm band, a habituated pointer is ignored until
 * its interest has really recovered.
 */
class GazeOscillationTest {
    private val config = GazeDirectorConfig()

    @Test
    fun aPointerThatKeepsMovingNearbyDoesNotPingPongTheLook() {
        val (sideChanges, ownerChanges) = swing(config)
        val allowed = allowedChanges()
        assertTrue(sideChanges <= allowed, "$sideChanges side changes in $SECONDS s (at most $allowed)")
        assertTrue(ownerChanges <= allowed, "$ownerChanges owner changes in $SECONDS s (at most $allowed)")
        assertTrue(sideChanges >= 1, "the pointer must still win a look once: $sideChanges")
    }

    @Test
    fun withoutTheReArmBandTheSameHandSwingsTheLook() {
        // The rule before this change: a habituated pointer re-armed as soon as its interest crept back
        // over the floor. The same input then swings the look side to side every couple of seconds.
        val old = GazeDirectorConfig().apply { cursorInterestRearm = cursorInterestFloor }
        val (sideChanges, _) = swing(old)
        assertTrue(sideChanges > allowedChanges(), "the old rule must reproduce the swing: $sideChanges side changes")
    }

    /** Side and owner changes over [FRAMES] of the moving hand, at work. */
    private fun swing(config: GazeDirectorConfig): Pair<Int, Int> {
        val gaze = GazeDirector(Random(SEED), config)
        var side = 0
        var sideChanges = 0
        var ownerChanges = 0
        var previousOwner = gaze.owner
        repeat(FRAMES) { frame ->
            val pose = gaze.tick(FRAME_SECONDS, AvatarState.WORKING, worldAt(frame))
            val now = sideOf(pose)
            if (now != 0) {
                if (side != 0 && now != side) sideChanges++
                side = now
            }
            if (gaze.owner != previousOwner) ownerChanges++
            previousOwner = gaze.owner
        }
        return sideChanges to ownerChanges
    }

    /** Each return to the pointer needs its interest to climb from the floor back to the re-arm level. */
    private fun allowedChanges(): Int {
        val cycle = (config.cursorInterestRearm - config.cursorInterestFloor) * config.habituationRestoreSeconds
        return 2 * (1 + (SECONDS / cycle).toInt())
    }

    @Test
    fun theMascotsOwnTravelDoesNotRenewAPointerDemand() {
        val gaze = GazeDirector(Random(SEED), config)
        var pointerFrames = 0
        repeat(FRAMES) { frame ->
            // The hand is still; the mascot's tile drifts (a glide, a nudge), moving the pointer in gaze units.
            val drift = (frame % DRIFT_PERIOD) * DRIFT_PX
            val world = GazeWorld.fromWindow(
                GazeWindow(
                    mascot = GazeRect(TILE_LEFT + drift, TILE_TOP, TILE_LEFT + drift + TILE_SIZE, TILE_TOP + TILE_SIZE),
                    reach = GazeReach(REACH_PX),
                    pointerPx = GazePoint(POINTER_PX_X, POINTER_PX_Y),
                ),
            )
            gaze.tick(FRAME_SECONDS, AvatarState.IDLE, world)
            if (frame > SETTLE_FRAMES && gaze.owner == GazeOwner.POINTER) pointerFrames++
        }
        assertEquals(0, pointerFrames, "a still hand must not keep demanding looks while the mascot moves")
    }

    private fun worldAt(frame: Int): GazeWorld {
        // The hand moves every frame by a pixel or two: in gaze units it barely shifts, always left.
        val wiggle = (frame % WIGGLE_PERIOD).toFloat()
        return GazeWorld(
            timeline = GazePoint(0.35f, -0.3f),
            pointer = GazePoint(POINTER_X + wiggle * POINTER_STEP, POINTER_Y),
            pointerPx = GazePoint(POINTER_PX_X + wiggle, POINTER_PX_Y),
        )
    }

    /** -1 when the eyes are left of where a planned look may go, 1 when as far right, 0 between. */
    private fun sideOf(pose: GazePose): Int {
        val x = pose.lookX
        return when {
            x < ContentGaze.MAX_LEFT_X -> -1
            x > -ContentGaze.MAX_LEFT_X -> 1
            else -> 0
        }
    }

    private companion object {
        const val SEED = 7
        const val FRAME_SECONDS = 1f / 60f
        const val FRAMES = 60 * 40
        const val SECONDS = FRAMES * FRAME_SECONDS
        const val SETTLE_FRAMES = 60 * 2
        const val WIGGLE_PERIOD = 4
        const val POINTER_X = -0.25f
        const val POINTER_Y = 0.1f
        const val POINTER_STEP = 0.002f
        const val POINTER_PX_X = 40f
        const val POINTER_PX_Y = 300f
        const val TILE_LEFT = 100f
        const val TILE_TOP = 260f
        const val TILE_SIZE = 64f
        const val REACH_PX = 360f
        const val DRIFT_PERIOD = 30
        const val DRIFT_PX = 0.5f
    }
}

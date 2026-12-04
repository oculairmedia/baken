package com.letta.mobile.avatar.core.gaze

import com.letta.mobile.avatar.core.model.AvatarState
import io.kotest.common.ExperimentalKotest
import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.bind
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.checkAll
import kotlinx.coroutines.runBlocking
import kotlin.math.abs
import kotlin.math.exp
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Invariants of the pure gaze code over generated input sequences: frame deltas from 1 ms to 500 ms,
 * state flicker, a pointer that keeps moving (near centre, far, gone), a live edge that jumps every
 * frame, and the mascot's own tile jittering under a still hand. A failure shrinks to the shortest
 * sequence that breaks the invariant; the seed is fixed so CI replays it.
 */
@OptIn(ExperimentalKotest::class)
class GazePropertyTest {
    private val tune = GazeDirectorConfig()

    /** Eyes: the want spans -1..1, and head compensation can add its own share of the head's span. */
    private val lookSpan = 2f * (1f + tune.eyeHeadCompensation)

    /** One generated frame: its delta, the sustained state, and the inputs' jitter this frame. */
    data class Frame(val dtMs: Int, val state: AvatarState, val dx: Int, val dy: Int, val pointerOn: Boolean)

    private fun frames(states: List<AvatarState>, sizes: IntRange) = Arb.list(
        Arb.bind(
            Arb.int(1..500),
            Arb.element(states),
            Arb.int(-JITTER..JITTER),
            Arb.int(-JITTER..JITTER),
            Arb.boolean(),
        ) { dt, state, dx, dy, on -> Frame(dt, state, dx, dy, on) },
        sizes,
    )

    private fun seconds(frame: Frame): Float = frame.dtMs / 1000f

    /** The director's own time for this frame: long frames are clamped, so bounds are measured on it. */
    private fun ticked(frame: Frame): Float = minOf(seconds(frame), tune.maxDeltaSeconds)

    @Test
    fun aMovingPointerOnOneSideCannotSwingTheLookFasterThanItsHabituationCycle() = runBlocking<Unit> {
        checkAll(PROPS, frames(AWAKE, 200..1_500), Arb.int(0..1_000)) { sequence, seed ->
            val gaze = GazeDirector(Random(seed), tune)
            var side = 0
            var transitions = 0
            var time = 0f
            sequence.forEachIndexed { i, frame ->
                // The hand keeps moving (a new pixel every frame), always left and near; the reply is
                // always right, its live edge jumping every frame.
                val world = GazeWorld(
                    pointer = GazePoint(-0.34f + frame.dx * 0.002f, frame.dy * 0.002f),
                    pointerPx = GazePoint(i.toFloat(), 0f),
                    timeline = GazePoint(0.5f + frame.dx * 0.01f, -0.3f + frame.dy * 0.01f),
                )
                val pose = gaze.tick(seconds(frame), frame.state, world)
                time += ticked(frame)
                val now = eyeSide(pose)
                if (now != 0) {
                    if (side != 0 && now != side) transitions++
                    side = now
                }
            }
            val cycle = (tune.cursorInterestRearm - tune.cursorInterestFloor) * tune.habituationRestoreSeconds
            val allowed = 2 * (1 + (time / cycle).toInt())
            assertTrue(transitions <= allowed, "$transitions side transitions in $time s, at most $allowed")
        }
    }

    @Test
    fun everyStepIsBoundedWhateverTheFrameDelta() = runBlocking<Unit> {
        checkAll(PROPS, frames(AvatarState.entries, 1..400), Arb.int(0..1_000)) { sequence, seed ->
            val gaze = GazeDirector(Random(seed), tune)
            var previous = gaze.lastPose
            sequence.forEachIndexed { i, frame ->
                if (i % CUE_EVERY == 0) gaze.cue(if (frame.pointerOn) GazeCue.SENT else GazeCue.APPROVAL_ASK)
                if (i % LEAD_EVERY == 0) gaze.lead(GazePoint(frame.dx / 10f, frame.dy / 10f), 0.45f)
                val pose = gaze.tick(seconds(frame), frame.state, anyWorld(frame, i))
                val dt = ticked(frame)
                val eyeStep = (1f - exp(-dt / tune.scanTauSeconds)) * lookSpan
                assertTrue(abs(pose.lookX - previous.lookX) <= eyeStep + EPS, "eye x step at $i: $previous -> $pose")
                assertTrue(abs(pose.lookY - previous.lookY) <= eyeStep + EPS, "eye y step at $i: $previous -> $pose")
                val headStep = HEAD_SPEED_CAP * tune.springOmega * dt
                assertTrue(abs(pose.headX - previous.headX) <= headStep + EPS, "head x step at $i: $previous -> $pose")
                assertTrue(abs(pose.headY - previous.headY) <= headStep + EPS, "head y step at $i: $previous -> $pose")
                assertTrue(GazeContainment.fits(pose.lookX, pose.lookY), "eyes left the plate at $i: $pose")
                assertTrue(abs(pose.headX) <= 1f && abs(pose.headY) <= 1f, "head out of range at $i: $pose")
                previous = pose
            }
        }
    }

    @Test
    fun withNoHandAndNoSceneLookEveryLookStaysTowardTheContent() = runBlocking<Unit> {
        checkAll(PROPS, frames(AvatarState.entries, 1..400), Arb.int(0..1_000)) { sequence, seed ->
            val gaze = GazeDirector(Random(seed), tune)
            sequence.forEachIndexed { i, frame ->
                val world = anyWorld(frame, i).copy(pointer = null, pointerPx = null)
                if (i % CUE_EVERY == 0) gaze.cue(GazeCue.SENT)
                val pose = gaze.tick(seconds(frame), frame.state, world)
                assertTrue(pose.lookX >= ContentGaze.MAX_LEFT_X - EPS, "a planned look went left at $i: $pose")
                assertTrue(gaze.owner != GazeOwner.POINTER && gaze.owner != GazeOwner.SCENE, "owner ${gaze.owner} at $i")
            }
        }
    }

    @Test
    fun aHeldTargetSettlesWithNoLimitCycle() = runBlocking<Unit> {
        checkAll(PROPS, Arb.list(Arb.int(1..500), 50..400), Arb.int(-60..60), Arb.int(-60..30)) { deltas, x, y ->
            val gaze = GazeDirector(Random(x * 131 + y), tune)
            val world = GazeWorld(timeline = GazePoint(x / 100f, y / 100f))
            var time = 0f
            // Settle first, on whatever frame pacing; then watch a long stretch at the same pacing.
            while (time < SETTLE_SECONDS) {
                for (dt in deltas) {
                    gaze.tick(dt / 1000f, AvatarState.THINKING, world)
                    time += minOf(dt / 1000f, tune.maxDeltaSeconds)
                }
            }
            var minX = Float.MAX_VALUE
            var maxX = -Float.MAX_VALUE
            var watched = 0f
            while (watched < WATCH_SECONDS) {
                for (dt in deltas) {
                    val pose = gaze.tick(dt / 1000f, AvatarState.THINKING, world)
                    watched += minOf(dt / 1000f, tune.maxDeltaSeconds)
                    val total = pose.lookX + pose.headX
                    minX = minOf(minX, total)
                    maxX = maxOf(maxX, total)
                }
            }
            // Only the at-work drift may move it, and that by at most its reach on eyes and head.
            val allowed = 2f * tune.workDriftReach * (1f + tune.headXScale) + SETTLE_EPS
            assertTrue(maxX - minX <= allowed, "range ${maxX - minX} > $allowed after settling on $world")
        }
    }

    @Test
    fun theMascotsOwnTravelCannotRenewAPointerDemand() = runBlocking<Unit> {
        checkAll(PROPS, frames(AWAKE, 50..600), Arb.int(0..1_000)) { sequence, seed ->
            val gaze = GazeDirector(Random(seed), tune)
            var time = 0f
            sequence.forEach { frame ->
                // A still hand to the tile's left; the tile itself jitters (lean, nudge, glide).
                val world = GazeWorld.fromWindow(
                    GazeWindow(
                        mascot = GazeRect(
                            TILE_LEFT + frame.dx, TILE_TOP + frame.dy,
                            TILE_LEFT + frame.dx + TILE_SIZE, TILE_TOP + frame.dy + TILE_SIZE,
                        ),
                        reach = GazeReach(REACH_PX),
                        pointerPx = GazePoint(HAND_X, HAND_Y),
                    ),
                )
                gaze.tick(seconds(frame), frame.state, world)
                time += ticked(frame)
                if (time > DEMAND_EXPIRY_SECONDS) {
                    assertTrue(gaze.owner != GazeOwner.POINTER, "a still hand owns the look at $time s")
                }
            }
        }
    }

    @Test
    fun reducedMotionHoldsStillWhateverTheHandDoes() = runBlocking<Unit> {
        checkAll(PROPS, frames(listOf(AvatarState.IDLE), 50..400), Arb.element(AWAKE)) { sequence, state ->
            val gaze = GazeDirector(Random(1), tune)
            val base = GazeWorld(timeline = GazePoint(0.4f, -0.3f), input = GazePoint(0.3f, 0.3f), reducedMotion = true)
            var time = 0f
            while (time < SETTLE_SECONDS) {
                gaze.tick(FRAME, state, base)
                time += FRAME
            }
            val settled = gaze.lastPose
            sequence.forEachIndexed { i, frame ->
                val world = if (frame.pointerOn) {
                    base.copy(pointer = GazePoint(frame.dx / 100f, frame.dy / 100f), pointerPx = GazePoint(i.toFloat(), 0f))
                } else {
                    base
                }
                val pose = gaze.tick(seconds(frame), state, world)
                assertTrue(abs(pose.lookX - settled.lookX) < STILL_EPS, "eyes moved at $i: $settled -> $pose")
                assertTrue(abs(pose.lookY - settled.lookY) < STILL_EPS, "eyes moved at $i: $settled -> $pose")
                assertTrue(abs(pose.headX - settled.headX) < STILL_EPS, "head moved at $i: $settled -> $pose")
            }
        }
    }

    @Test
    fun ownershipIsAFunctionOfTheClaimsAndThePointerHasHysteresis() = runBlocking<Unit> {
        checkAll(PROPS, Arb.list(Arb.int(0..100), 1..200)) { interests ->
            var armed = true
            interests.forEach { percent ->
                val interest = percent / 100f
                val next = GazeArbiter.pointerArmed(armed, interest, tune.cursorInterestFloor, tune.cursorInterestRearm)
                // Inside the band nothing changes; only the floor disarms and only the re-arm level arms.
                if (next != armed) {
                    if (armed) assertTrue(interest <= tune.cursorInterestFloor, "disarmed at $interest")
                    else assertTrue(interest >= tune.cursorInterestRearm, "re-armed at $interest")
                }
                armed = next
            }
        }
        for (bits in 0 until 16) {
            val claims = GazeClaims(scene = bits and 1 != 0, pointer = bits and 2 != 0, reaction = bits and 4 != 0, work = bits and 8 != 0)
            val expected = when {
                claims.scene -> GazeOwner.SCENE
                claims.pointer -> GazeOwner.POINTER
                claims.reaction -> GazeOwner.REACTION
                claims.work -> GazeOwner.WORK
                else -> GazeOwner.REST
            }
            assertEquals(expected, GazeArbiter.owner(claims), "claims $claims")
        }
    }

    /** Everything at once: a pointer anywhere (near centre included) or gone, jumping geometry, peers, attention. */
    private fun anyWorld(frame: Frame, i: Int): GazeWorld = GazeWorld(
        pointer = if (frame.pointerOn) GazePoint(frame.dx / 50f, frame.dy / 50f) else null,
        pointerPx = if (frame.pointerOn) GazePoint(frame.dx.toFloat(), frame.dy.toFloat()) else null,
        timeline = GazePoint(0.4f + frame.dx / 100f, -0.3f + frame.dy / 100f),
        input = if (i % 2 == 0) GazePoint(0.3f, 0.4f + frame.dy / 100f) else null,
        peers = if (frame.dx > 0) listOf(GazePoint(-0.6f, 0f), GazePoint(0.7f, 0.1f)) else emptyList(),
        attention = listOf(
            AttentionPoint(AttentionKey("m${i / 10}"), AttentionKind.MESSAGE, GazePoint(0.6f, -0.4f + frame.dy / 200f)),
            AttentionPoint(AttentionKey("caret"), AttentionKind.CARET, GazePoint(0.2f + frame.dx / 200f, 0.4f)),
        ),
    )

    /** -1 when the eyes are left of what a planned look may reach, 1 when as far right, 0 between. */
    private fun eyeSide(pose: GazePose): Int = when {
        pose.lookX < ContentGaze.MAX_LEFT_X -> -1
        pose.lookX > -ContentGaze.MAX_LEFT_X -> 1
        else -> 0
    }

    private companion object {
        val PROPS = PropTestConfig(seed = 20_261_203L, iterations = 60)
        val AWAKE = listOf(
            AvatarState.IDLE, AvatarState.LISTENING, AvatarState.THINKING, AvatarState.WORKING,
            AvatarState.SPEAKING, AvatarState.WAITING_INPUT,
        )
        const val JITTER = 20
        const val CUE_EVERY = 97
        const val LEAD_EVERY = 131
        const val EPS = 1e-4f
        const val STILL_EPS = 0.01f
        const val SETTLE_EPS = 0.02f
        const val SETTLE_SECONDS = 8f
        const val WATCH_SECONDS = 12f
        const val FRAME = 1f / 60f

        /** A generous ceiling on the head spring's speed, in spans per radian: catches a blow-up, not taste. */
        const val HEAD_SPEED_CAP = 4f

        /** After this much ticked time, a demand from the first sighting of the hand has expired. */
        const val DEMAND_EXPIRY_SECONDS = 2f
        const val TILE_LEFT = 200f
        const val TILE_TOP = 300f
        const val TILE_SIZE = 64f
        const val REACH_PX = 360f
        const val HAND_X = 80f
        const val HAND_Y = 330f
    }
}

@file:OptIn(ExperimentalTestApi::class)

package com.letta.mobile.ui.mascot

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.ui.theme.tokens.LettaHandoffMotion
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * How the character moves between seats. A stage change is a handoff in place: a short exit at the
 * old seat (a fade that is over early, a slight shrink), then a quick entrance at the new one (a
 * fade-in and a tiny scale-up), never travelling between them and never landing. Only a stage
 * change to a seat that rides on its surface's own move ([LocalMascotSeatInTransit], the chat
 * page going to or from canvas mode) still hops: a spring that travels (never snaps), overshoots
 * once, settles on the destination and lands once, with the renderer's node at the destination
 * size the whole way and no recomposition per frame. Under reduced motion every change snaps.
 */
class MascotHopUiTest {
    private class Stage(val shell: FakeMascotShell, val landings: MutableList<Float>) {
        /** Whether the hero seat is composed; taking it away is how a surface leaving takes its seat with it. */
        var heroShown by mutableStateOf(true)
    }

    private fun ComposeUiTest.stage(reducedMotion: Boolean, host: MascotHost = FakeMascotHost, heroInTransit: Boolean = false): Stage {
        val shell = FakeMascotShell(AGENT, layerMounted = false, host = host)
        val landings = mutableListOf<Float>()
        val stage = Stage(shell, landings)
        shell.transport.motionListener = MascotMotionListener { agent, impact ->
            assertEquals(AGENT, agent.value)
            landings += impact
        }
        mainClock.autoAdvance = false
        setContent {
            shell.Provide {
                MascotTransportLayer(reducedMotion = reducedMotion) {
                    Box(Modifier.size(WIDTH.dp, HEIGHT.dp)) {
                        val companion = Modifier.offset(40.dp, 520.dp)
                        val hero = Modifier.offset(640.dp, 40.dp)
                        MascotSeat(AGENT, MascotStage.COMPOSER_COMPANION, size = SMALL.dp, modifier = companion, empty = {})
                        if (stage.heroShown) {
                            CompositionLocalProvider(LocalMascotSeatInTransit provides heroInTransit) {
                                MascotSeat(AGENT, MascotStage.AGENT_PANE_HERO, size = LARGE.dp, modifier = hero, empty = {})
                            }
                        }
                    }
                }
            }
        }
        mainClock.advanceTimeBy(SETTLE_MILLIS)
        waitForIdle()
        return stage
    }

    private fun ComposeUiTest.character(): Rect = onNodeWithTag(FakeMascotHost.SURFACE_TAG).fetchSemanticsNode().boundsInRoot

    private fun ComposeUiTest.nodeWidth(): Int = onNodeWithTag(FakeMascotHost.SURFACE_TAG).fetchSemanticsNode().size.width

    private fun Stage.flight(): MascotTransport.Flight = shell.transport.flight(SLOT)

    /** Steps the switch's own frames until the exit starts; on every one the character is still at [x]. */
    private fun ComposeUiTest.awaitExit(stage: Stage, x: Float) {
        var frames = 0
        while (stage.flight().leaving == null && frames < NO_LEAD_FRAMES) {
            mainClock.advanceTimeByFrame()
            frames++
            assertEquals(x, character().center.x, 1f, "no frame at the new seat before the exit")
        }
        assertNotNull(stage.flight().leaving, "the exit runs at the old seat")
    }

    @Test
    fun aStageChangeLeavesTheOldSeatAndEntersTheNewOneWithoutTravelling() = runComposeUiTest {
        val stage = stage(reducedMotion = false)
        stage.landings.clear()
        val from = character()
        stage.shell.transport.transportTo(AGENT, MascotStage.AGENT_PANE_HERO)
        // The exit: in place at the old seat, fading out and receding a little, never a hard cut.
        awaitExit(stage, from.center.x)
        val compositionsAtSwitch = stage.shell.transport.transportedCompositions
        assertEquals(from.center.x, character().center.x, 1f, "the exit stays where the character stood")
        val exitAlphas = mutableListOf(stage.flight().handoffAlpha())
        val exitWidths = mutableListOf(character().width)
        while (stage.flight().leaving != null && exitAlphas.size < HANDOFF_FRAMES) {
            mainClock.advanceTimeByFrame()
            if (stage.flight().leaving != null) {
                exitAlphas += stage.flight().handoffAlpha()
                exitWidths += character().width
                assertEquals(from.center.x, character().center.x, 1f, "no travel during the exit")
            }
        }
        val exitBudget = LettaHandoffMotion.EXIT_MILLIS + 2 * FRAME_MILLIS
        assertTrue(exitAlphas.size * FRAME_MILLIS <= exitBudget, "the exit is brief: ${exitAlphas.size} frames")
        assertTrue(exitAlphas.size >= 2, "the exit is animated, not a hard cut: $exitAlphas")
        exitAlphas.zipWithNext().forEach { (a, b) -> assertTrue(b <= a + 1e-4f, "the exit only fades out: $exitAlphas") }
        val minExitWidth = from.width * LettaHandoffMotion.EXIT_SCALE - 1f
        exitWidths.forEach { assertTrue(it >= minExitWidth, "only a slight shrink: $it of ${from.width}") }
        // The entrance: at the new seat from its first frame, fading in from a tiny scale-down.
        val to = stage.shell.transport.seat(MascotTransport.SeatKey(AGENT, MascotStage.AGENT_PANE_HERO))!!.bounds
        val entering = character()
        assertNull(stage.flight().leaving)
        assertEquals(to.center.x, entering.center.x, 1f, "the entrance is at the new seat")
        val minEnterWidth = to.width * LettaHandoffMotion.ENTER_SCALE - 1f
        assertTrue(entering.width >= minEnterWidth, "a tiny scale-up at most: ${entering.width} of ${to.width}")
        assertTrue(entering.width <= to.width + 1f, "no overshoot: ${entering.width} of ${to.width}")
        val enterAlphas = mutableListOf(stage.flight().handoffAlpha())
        repeat((LettaHandoffMotion.ENTER_MILLIS / FRAME_MILLIS).toInt() + 2) {
            mainClock.advanceTimeByFrame()
            enterAlphas += stage.flight().handoffAlpha()
            assertEquals(to.center.x, character().center.x, 1f, "no travel during the entrance")
            assertTrue(character().width <= to.width + 1f, "no overshoot")
        }
        enterAlphas.zipWithNext().forEach { (a, b) -> assertTrue(b >= a - 1e-4f, "the entrance only fades in: $enterAlphas") }
        assertEquals(1f, stage.flight().handoff.value, "fully in within the entrance's time")
        assertEquals(to.width, character().width, 1f, "at full size")
        assertEquals(compositionsAtSwitch, stage.shell.transport.transportedCompositions, "no recomposition per frame")
        assertTrue(stage.landings.isEmpty(), "a handoff is no landing: ${stage.landings}")
        assertTrue(stage.flight().body.atRest, "no squash or lean from a handoff")
    }

    @Test
    fun aStageChangeBackMidHandoffLeavesFromWhereItIsShown() = runComposeUiTest {
        val stage = stage(reducedMotion = false)
        val companion = character()
        stage.shell.transport.transportTo(AGENT, MascotStage.AGENT_PANE_HERO)
        repeat(EXIT_FRAMES + 2) { mainClock.advanceTimeByFrame() }
        assertNull(stage.flight().leaving, "entering the hero seat")
        val hero = character().center
        stage.shell.transport.rest(AGENT)
        awaitExit(stage, hero.x)
        assertEquals(hero.x, character().center.x, 1f, "it leaves the hero seat, where it was coming in")
        repeat(HANDOFF_FRAMES) { mainClock.advanceTimeByFrame() }
        assertEquals(companion.center.x, character().center.x, 1f, "and stands at the companion seat")
        assertEquals(1f, stage.flight().handoff.value)
    }

    @Test
    fun aHopSpringsAlongAPathAndLandsOnce() = runComposeUiTest {
        // Only a seat moving with its surface (the chat page's move to or from canvas mode) hops.
        val stage = stage(reducedMotion = false, heroInTransit = true)
        assertEquals(1, stage.landings.size, "the entrance lands")
        stage.landings.clear()
        val from = character().center
        stage.shell.transport.transportTo(AGENT, MascotStage.AGENT_PANE_HERO)
        mainClock.advanceTimeByFrame()
        val destinationWidth = nodeWidth()
        val centers = mutableListOf(from)
        val compositionsAtTakeOff = stage.shell.transport.transportedCompositions
        repeat(FLIGHT_FRAMES) {
            mainClock.advanceTimeByFrame()
            centers += character().center
            assertEquals(destinationWidth, nodeWidth(), "the renderer keeps the destination size")
        }
        val to = centers.last()
        val distance = (to - from).getDistance()
        assertTrue(distance > 0f)
        assertEquals(compositionsAtTakeOff, stage.shell.transport.transportedCompositions, "no recomposition per frame")
        // Never a snap: no frame covers more than a quarter of the way.
        centers.zipWithNext().forEach { (a, b) -> assertTrue((b - a).getDistance() < distance / 4f, "jumped $a -> $b") }
        // Somewhere in between half-way, and past the seat once before it settles back on it.
        assertTrue(centers.any { abs((it - from).getDistance() - distance / 2f) < distance / 4f }, "travelled the path")
        assertTrue(centers.any { it.x > to.x + 1f }, "overshot the seat")
        assertTrue(abs(to.x - centers[centers.size - 2].x) < 1f, "settled")
        assertEquals(1, stage.landings.size, "landed once")
    }

    @Test
    fun aSeatThatLeavesWithItsSurfaceStillCarriesTheCharacterAway() = runComposeUiTest {
        // The chat page landing in canvas mode takes its welcome seat with it on the morph's last
        // frame: the stage change that follows is part of that move, so it still travels.
        val stage = stage(reducedMotion = false, heroInTransit = true)
        stage.shell.transport.transportTo(AGENT, MascotStage.AGENT_PANE_HERO)
        mainClock.advanceTimeBy(SETTLE_MILLIS)
        waitForIdle()
        stage.landings.clear()
        val from = character().center
        stage.heroShown = false
        val centers = mutableListOf(from)
        repeat(FLIGHT_FRAMES) {
            mainClock.advanceTimeByFrame()
            centers += character().center
            assertNull(stage.flight().leaving, "a move with the surface is no handoff")
        }
        val to = centers.last()
        val distance = (to - from).getDistance()
        assertTrue(distance > 0f)
        centers.zipWithNext().forEach { (a, b) -> assertTrue((b - a).getDistance() < distance / 4f, "jumped $a -> $b") }
        assertEquals(1, stage.landings.size, "landed once")
    }

    @Test
    fun whenTheRigCarriesTheBodyTheLayerOnlyMovesIt() = runComposeUiTest {
        val stage = stage(reducedMotion = false, heroInTransit = true)
        stage.shell.transport.rigCarriesBody = true
        stage.shell.transport.transportTo(AGENT, MascotStage.AGENT_PANE_HERO)
        var moved = false
        val start = character().center
        repeat(FLIGHT_FRAMES / 2) {
            mainClock.advanceTimeByFrame()
            val shown = character()
            if (shown.center != start) moved = true
            assertEquals(shown.width, shown.height, 0.5f, "no squash, stretch or lean on the layer")
        }
        assertTrue(moved, "still carried along the hop")
        assertNotNull(stage.shell.transport.bodyOf(AgentId(AGENT)), "the director can read the body's motion")
        assertEquals(2, stage.landings.size, "the entrance's and the hop's landings still reach the director")
    }

    @Test
    fun aContextSwitchHopsAtOnceWithTheEyesOnTheNextSeat() = runComposeUiTest {
        val host = CachingMascotHost()
        val stage = stage(reducedMotion = false, host = host, heroInTransit = true)
        val rest = character()
        // The hop begins on the frames that commit the switch - no lead, no debounce. Its first
        // beat is the body's own crouch (MascotBodyTune.anticipationSeconds), then it travels.
        stage.shell.transport.transportTo(AGENT, MascotStage.AGENT_PANE_HERO)
        repeat(NO_LEAD_FRAMES) { mainClock.advanceTimeByFrame() }
        assertTrue(character() != rest, "already crouching into the hop")
        repeat(CROUCH_FRAMES) { mainClock.advanceTimeByFrame() }
        assertTrue((character().center - rest.center).getDistance() > 1f, "and on its way")
        val gaze = assertNotNull(host.made["mascot-focus-0"], "the slot's scene").lastGaze
        // The hero seat is up and to the right of the companion.
        assertTrue(gaze.lookX > 0.1f && gaze.lookY < 0f, "the eyes are on the next seat: $gaze")
    }

    @Test
    fun underReducedMotionAHopSnapsWithNoSquash() = runComposeUiTest {
        val stage = stage(reducedMotion = true)
        stage.shell.transport.transportTo(AGENT, MascotStage.AGENT_PANE_HERO)
        mainClock.advanceTimeByFrame()
        mainClock.advanceTimeByFrame()
        val shown = character()
        val settledCenter = shown.center
        mainClock.advanceTimeBy(SETTLE_MILLIS)
        waitForIdle()
        assertEquals(settledCenter, character().center, "already there")
        assertEquals(nodeWidth().toFloat(), shown.width, 0.5f, "no squash or stretch")
        assertEquals(shown.width, shown.height, 0.5f, "no lean")
        assertTrue(stage.landings.isEmpty(), "no landing")
        assertNull(stage.flight().leaving, "no exit")
        assertEquals(1f, stage.flight().handoff.value, "no fade")
    }

    @Test
    fun underReducedMotionAnInTransitHopSnapsToo() = runComposeUiTest {
        val stage = stage(reducedMotion = true, heroInTransit = true)
        stage.shell.transport.transportTo(AGENT, MascotStage.AGENT_PANE_HERO)
        mainClock.advanceTimeByFrame()
        mainClock.advanceTimeByFrame()
        val settledCenter = character().center
        mainClock.advanceTimeBy(SETTLE_MILLIS)
        waitForIdle()
        assertEquals(settledCenter, character().center, "already there")
        assertTrue(stage.landings.isEmpty(), "no landing")
    }

    @Test
    fun underReducedMotionTheEntranceIsAShortFade() = runComposeUiTest {
        val shell = FakeMascotShell(AGENT, layerMounted = false)
        mainClock.autoAdvance = false
        setContent {
            shell.Provide {
                MascotTransportLayer(reducedMotion = true) {
                    MascotSeat(AGENT, MascotStage.COMPOSER_COMPANION, size = SMALL.dp, empty = {})
                }
            }
        }
        // The seat publishes its bounds a frame or two after layout; the layer draws from then.
        repeat(SEAT_FRAMES) { mainClock.advanceTimeByFrame() }
        val width = nodeWidth().toFloat()
        // Full size from its first frame: only its opacity comes in.
        assertEquals(width, character().width, 0.5f)
        assertTrue(shell.transport.flight("mascot-focus-0").presence.value < 1f, "still fading in")
        mainClock.advanceTimeBy(REDUCED_FADE_MILLIS.toLong() + FRAME_MILLIS)
        assertEquals(1f, shell.transport.flight("mascot-focus-0").presence.value)
    }

    private companion object {
        const val AGENT = "agent-hop"
        const val WIDTH = 800
        const val HEIGHT = 600
        const val SMALL = 48
        const val LARGE = 96
        const val SETTLE_MILLIS = 2_000L
        const val FLIGHT_FRAMES = 60
        const val SLOT = "mascot-focus-0"

        /** The exit in 16 ms frames, rounded up. */
        const val EXIT_FRAMES = (LettaHandoffMotion.EXIT_MILLIS + 15) / 16

        /** Comfortably more than the whole handoff (exit then entrance). */
        const val HANDOFF_FRAMES = (LettaHandoffMotion.EXIT_MILLIS + LettaHandoffMotion.ENTER_MILLIS) / 16 + 6

        /** The switch's own frame, the one the hop is woken on and the first it moves on. */
        const val NO_LEAD_FRAMES = 3

        /** MascotBodyTune.anticipationSeconds (0.07 s) in 16 ms frames, rounded up. */
        const val CROUCH_FRAMES = 5
        const val FRAME_MILLIS = 16L
        const val SEAT_FRAMES = 3
    }
}

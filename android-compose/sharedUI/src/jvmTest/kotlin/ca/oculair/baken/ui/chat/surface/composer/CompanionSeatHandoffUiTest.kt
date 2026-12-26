@file:OptIn(ExperimentalTestApi::class)

package ca.oculair.baken.ui.chat.surface.composer

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import ca.oculair.baken.ui.mascot.FakeMascotShell
import ca.oculair.baken.ui.mascot.MascotStage
import ca.oculair.baken.ui.mascot.MascotTransport
import ca.oculair.baken.ui.mascot.MascotTransportLayer
import ca.oculair.baken.ui.theme.ChatMascotDimens
import ca.oculair.baken.ui.theme.LocalReducedMotion
import ca.oculair.baken.ui.theme.tokens.LettaHandoffMotion
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The chat page's one companion seat as its docked spot changes hands. At rest (the dock folding
 * to its bar, or opening again) the seat goes straight to the new spot and the character is handed
 * off: a short exit where it stood, a quick entrance where it now stands, never travelling between
 * them. The canvas-mode move is unchanged: the seat stands between the docked and the page spot by
 * the morph's fraction, and a change of hands during the morph still glides. Held at phone,
 * tablet and desktop widths.
 */
class CompanionSeatHandoffUiTest {
    private class Rig(val shell: FakeMascotShell) {
        val anchors = CompanionSeatAnchors()
        var badge by mutableStateOf(true)
        var withPage by mutableStateOf(false)
        var pageWeight by mutableFloatStateOf(0f)
    }

    private fun ComposeUiTest.mount(widthDp: Int, reducedMotion: Boolean = false): Rig {
        val rig = Rig(FakeMascotShell(AGENT))
        mainClock.autoAdvance = false
        setContent {
            rig.shell.Provide {
                CompositionLocalProvider(LocalReducedMotion provides reducedMotion) {
                    Box(Modifier.size(widthDp.dp, HEIGHT_DP.dp)) {
                        MascotTransportLayer(reducedMotion = reducedMotion) {
                            val anchors = rig.anchors
                            CompositionLocalProvider(LocalCompanionSeatAnchors provides anchors) {
                                Box(Modifier.size(widthDp.dp, HEIGHT_DP.dp)) {
                                    if (rig.badge) {
                                        // The open panel's badge, top centre.
                                        val left = widthDp / 2f - ChatMascotDimens.dockBadgeSeat.value / 2f
                                        CompanionSeatAnchor(
                                            anchors,
                                            Modifier.offset(left.dp, BADGE_TOP_DP.dp),
                                            ChatMascotDimens.dockBadgeSeat,
                                        )
                                    } else {
                                        // The minimised dock's spot, above the bar at the start.
                                        CompanionSeatAnchor(anchors, Modifier.offset(DOCK_LEFT_DP.dp, DOCK_TOP_DP.dp))
                                    }
                                    if (rig.withPage) {
                                        CompositionLocalProvider(LocalCompanionLayer provides CompanionLayer.Page) {
                                            CompanionSeatAnchor(anchors, Modifier.offset(PAGE_LEFT_DP.dp, PAGE_TOP_DP.dp))
                                        }
                                    }
                                    CompanionSeatOverlay(anchors, AGENT, pageWeight = { rig.pageWeight }, onClick = null, onEdit = null)
                                }
                            }
                        }
                    }
                }
            }
        }
        mainClock.advanceTimeBy(SETTLE_MILLIS)
        waitForIdle()
        return rig
    }

    private fun Rig.seat(): Rect = assertNotNull(shell.transport.seat(KEY), "the companion seat").bounds

    private fun Rig.flight(): MascotTransport.Flight = shell.transport.flight(SLOT)

    private fun ComposeUiTest.dpCenter(leftDp: Float, topDp: Float, sizeDp: Float): Offset {
        val px = density.density
        return Offset((leftDp + sizeDp / 2f) * px, (topDp + sizeDp / 2f) * px)
    }

    private fun assertNear(expected: Offset, actual: Offset, message: String) {
        assertEquals(expected.x, actual.x, TOLERANCE_PX, "$message: x of $actual, expected $expected")
        assertEquals(expected.y, actual.y, TOLERANCE_PX, "$message: y of $actual, expected $expected")
    }

    @Test
    fun partialWorkKeepsBothEndpointsAcrossAnchorRemoval() = runComposeUiTest {
        val rig = mount(360)
        rig.withPage = true
        mainClock.advanceTimeBy(SETTLE_MILLIS)
        val anchors = rig.anchors
        val dock = assertNotNull(anchors.docked)
        val page = assertNotNull(anchors.page)
        for (fraction in listOf(1f, 0.1f)) {
            rig.pageWeight = fraction
            for (shown in listOf(0.25f, 0.75f, 0.5f)) {
                anchors.pageShown = shown
                mainClock.advanceTimeBy(64)
                val before = rig.seat().center
                anchors.clear(CompanionLayer.Docked, dock.owner)
                mainClock.advanceTimeBy(64)
                assertNear(before, rig.seat().center, "dock removed at $fraction / $shown")
                anchors.report(CompanionLayer.Docked, dock.owner, dock.rect)
                anchors.clear(CompanionLayer.Page, page.owner)
                mainClock.advanceTimeBy(64)
                assertNear(before, rig.seat().center, "page removed at $fraction / $shown")
                anchors.report(CompanionLayer.Page, page.owner, page.rect)
            }
        }
    }

    /** Settled in the full chat, the character comes and goes at the bar, however it once stood on the canvas. */
    @Test
    fun workStartingAndEndingInTheFullChatStaysAtTheBar() = runComposeUiTest {
        val rig = mount(360)
        rig.withPage = true
        mainClock.advanceTimeBy(SETTLE_MILLIS)
        val anchors = rig.anchors
        val dock = assertNotNull(anchors.docked)
        val page = assertNotNull(anchors.page).rect.center
        assertTrue((dock.rect.center - page).getDistance() > TOLERANCE_PX, "the two places must differ")
        anchors.pageShown = 0f
        rig.pageWeight = 1f
        mainClock.advanceTimeBy(64)
        anchors.clear(CompanionLayer.Docked, dock.owner)
        mainClock.advanceTimeBy(64)
        for (shown in listOf(0.25f, 0.75f, 1f, 0.75f, 0.25f)) {
            anchors.pageShown = shown
            mainClock.advanceTimeBy(64)
            assertNear(page, rig.seat().center, "at the bar with $shown shown")
        }
    }

    @Test
    fun gazeLeavesAtTheBadgeWhileTheSeatIsAlreadyDocked() = runComposeUiTest {
        val rig = mount(360)
        val badge = rig.seat().center
        rig.badge = false
        repeat(SEAT_FRAMES) { mainClock.advanceTimeByFrame() }
        waitForIdle()
        assertNear(badge, assertNotNull(rig.flight().leaving).center, "exit")
        assertTrue((rig.seat().center - badge).getDistance() > TOLERANCE_PX)
        val gaze = rig.shell.registry.mascotBounds.values.single().bounds
        assertNear(badge, Offset(gaze.centerX, gaze.centerY), "gaze during exit")
    }

    @Test
    fun aHandoffAtRestJumpsTheSeatAndHandsTheCharacterOff() = VIEWPORTS_DP.forEach { width ->
        runComposeUiTest {
            val rig = mount(width)
            val badge = rig.seat().center
            val dock = dpCenter(DOCK_LEFT_DP, DOCK_TOP_DP, ChatMascotDimens.composerCompanion.value)
            rig.badge = false
            val centers = mutableListOf<Offset>()
            var exited = false
            repeat(HANDOFF_FRAMES) {
                mainClock.advanceTimeByFrame()
                centers += rig.seat().center
                if (rig.flight().leaving != null) {
                    exited = true
                    assertNear(badge, rig.flight().leaving!!.center, "[$width dp] the character leaves from the badge")
                }
            }
            // The seat is only ever at one spot or the other: it jumps, it never glides.
            centers.forEach { c ->
                val atBadge = (c - badge).getDistance() <= TOLERANCE_PX
                val atDock = (c - dock).getDistance() <= TOLERANCE_PX
                assertTrue(atBadge || atDock, "[$width dp] the seat stood between the spots: $c (badge $badge, dock $dock)")
            }
            assertNear(dock, centers.last(), "[$width dp] the seat stands on the minimised dock")
            assertTrue(exited, "[$width dp] the character left the badge with an exit, not a hard cut")
            assertNull(rig.flight().leaving, "[$width dp] the exit is over")
            assertEquals(1f, rig.flight().handoff.value, "[$width dp] fully in at the new spot within the handoff's time")
            assertTrue(rig.flight().body.atRest, "[$width dp] no squash or overshoot")

            // And back: opening the dock again hands it to the badge the same way.
            rig.badge = true
            repeat(HANDOFF_FRAMES) { mainClock.advanceTimeByFrame() }
            assertNear(badge, rig.seat().center, "[$width dp] the seat is back on the badge")
            assertEquals(1f, rig.flight().handoff.value)
        }
    }

    @Test
    fun underReducedMotionTheHandoffIsAJumpWithNoFade() = VIEWPORTS_DP.forEach { width ->
        runComposeUiTest {
            val rig = mount(width, reducedMotion = true)
            rig.badge = false
            repeat(SEAT_FRAMES) {
                mainClock.advanceTimeByFrame()
                assertNull(rig.flight().leaving, "[$width dp] no exit under reduced motion")
                assertEquals(1f, rig.flight().handoff.value, "[$width dp] no fade under reduced motion")
            }
            val dock = dpCenter(DOCK_LEFT_DP, DOCK_TOP_DP, ChatMascotDimens.composerCompanion.value)
            assertNear(dock, rig.seat().center, "[$width dp] on the dock")
        }
    }

    @Test
    fun theCanvasMorphStillLerpsTheSeatByItsFraction() = VIEWPORTS_DP.forEach { width ->
        runComposeUiTest {
            val rig = mount(width)
            rig.withPage = true
            mainClock.advanceTimeBy(SETTLE_MILLIS)
            val docked = rig.seat()
            val pageSize = ChatMascotDimens.composerCompanion.value
            val page = dpCenter(PAGE_LEFT_DP, PAGE_TOP_DP, pageSize)
            MORPH_FRACTIONS.forEach { fraction ->
                rig.pageWeight = fraction
                repeat(SEAT_FRAMES) { mainClock.advanceTimeByFrame() }
                val expected = docked.center + (page - docked.center) * fraction
                assertNear(expected, rig.seat().center, "[$width dp] the seat at $fraction of the morph")
                val expectedWidth = docked.width + (pageSize * density.density - docked.width) * fraction
                assertEquals(expectedWidth, rig.seat().width, TOLERANCE_PX, "[$width dp] its size at $fraction of the morph")
                assertNull(rig.flight().leaving, "[$width dp] the morph hands nothing off")
            }
        }
    }

    @Test
    fun aChangeOfHandsDuringTheMorphStillGlides() = VIEWPORTS_DP.forEach { width ->
        runComposeUiTest {
            val rig = mount(width)
            rig.withPage = true
            rig.pageWeight = MID_MORPH
            mainClock.advanceTimeBy(SETTLE_MILLIS)
            val before = rig.seat().center
            // The docked spot changes hands while the chat is on its way to or from canvas mode
            // (the panel composed again on the way back to the canvas).
            rig.badge = false
            val centers = mutableListOf<Offset>()
            repeat(GLIDE_FRAMES) {
                mainClock.advanceTimeByFrame()
                centers += rig.seat().center
                assertNull(rig.flight().leaving, "[$width dp] no handoff during the morph")
            }
            val after = centers.last()
            val distance = (after - before).getDistance()
            assertTrue(distance > TOLERANCE_PX, "[$width dp] the docked end moved")
            assertTrue(
                centers.any { (it - before).getDistance() > TOLERANCE_PX && (it - after).getDistance() > TOLERANCE_PX },
                "[$width dp] it glided through the space between: $centers",
            )
        }
    }

    private companion object {
        const val AGENT = "agent-companion-handoff"
        val KEY = MascotTransport.SeatKey(AGENT, MascotStage.COMPOSER_COMPANION)
        const val SLOT = "mascot-focus-0"

        /** Phone, the mobile breakpoint's edges, and desktop. */
        val VIEWPORTS_DP = listOf(360, 700, 760, 1200)
        const val HEIGHT_DP = 800
        const val BADGE_TOP_DP = 80f
        const val DOCK_LEFT_DP = 16f
        const val DOCK_TOP_DP = 600f
        const val PAGE_LEFT_DP = 24f
        const val PAGE_TOP_DP = 520f
        const val SETTLE_MILLIS = 2_000L
        const val SEAT_FRAMES = 3

        /** Comfortably more than the whole handoff (exit then entrance) in 16 ms frames. */
        const val HANDOFF_FRAMES = (LettaHandoffMotion.EXIT_MILLIS + LettaHandoffMotion.ENTER_MILLIS) / 16 + 8
        const val GLIDE_FRAMES = 40
        const val MID_MORPH = 0.5f
        val MORPH_FRACTIONS = listOf(0f, 0.25f, 0.5f, 1f)
        const val TOLERANCE_PX = 1.5f
    }
}

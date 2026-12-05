@file:OptIn(ExperimentalTestApi::class)

package com.letta.mobile.ui.shell.pages.home

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import com.letta.mobile.data.home.FleetAgentStat
import com.letta.mobile.data.home.HomeAgentRef
import com.letta.mobile.data.home.greeting.GreetingMood
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.presence.AgentActivityKind
import com.letta.mobile.data.presence.AgentPresence
import com.letta.mobile.data.presence.RunEdges
import com.letta.mobile.ui.components.LETTA_FACTS_POPOVER_TAG
import com.letta.mobile.ui.mascot.MascotIdentityRegistry
import com.letta.mobile.ui.mascot.greetingLiveFacts
import com.letta.mobile.ui.mascot.greetingMood
import com.letta.mobile.ui.shell.tokens.ShellDimens
import com.letta.mobile.ui.theme.LocalReducedMotion
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

/**
 * Home's greeting at every viewport: two lines and a living cast that fills the container the page
 * leaves it. Mascots never leave the container or cover the lines; the busiest stands nearest the
 * bottom-left corner; a dragged mascot goes back to the sim when let go; a tap shows its stats.
 */
class HomeGreetingTest {
    private val pool = (1..GREETING_POOL).map { HomeAgentRef("agent-$it", "Agent $it") }
    private val updates = pool.withIndex().associate { (index, agent) -> agent.id to (index * UPDATE_SPREAD) % GREETING_POOL }

    private fun ComposeUiTest.showGreeting(width: () -> Dp) {
        setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    Box(Modifier.requiredWidth(width())) {
                        HomeGreeting(GreetingCast(pool, updates), HomeGreetingOptions(hour = EVENING), hydrating = false)
                    }
                }
            }
        }
    }

    private fun ComposeUiTest.drawnMascots(): List<Pair<HomeAgentRef, DpRect>> = pool.mapNotNull { agent ->
        val tag = HomeGreetingTags.mascot(AgentId(agent.id))
        if (onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty()) null else agent to onNodeWithTag(tag).getUnclippedBoundsInRoot()
    }

    /** The drawn character inside a tile's bounds. */
    private fun body(tile: DpRect): DpRect {
        val inset = (tile.right - tile.left) * (1f - ShellDimens.homeLineupBodyShare) / 2
        return DpRect(tile.left + inset, tile.top + inset, tile.right - inset, tile.bottom - inset)
    }

    private fun DpRect.overlaps(other: DpRect): Boolean =
        left < other.right && other.left < right && top < other.bottom && other.top < bottom

    @Test
    fun theCastFillsTheContainerAndNeverCoversTheLines() = runComposeUiTest {
        var width by mutableStateOf(VIEWPORTS.first())
        showGreeting { width }
        val counts = VIEWPORTS.map { viewport ->
            width = viewport
            waitForIdle()
            val line = onNodeWithTag(HomeGreetingTags.LINE).getUnclippedBoundsInRoot()
            val status = onNodeWithTag(HomeGreetingTags.STATUS).getUnclippedBoundsInRoot()
            val stage = onNodeWithTag(HomeGreetingTags.STAGE).getUnclippedBoundsInRoot()
            val mascots = drawnMascots()
            assertTrue(mascots.isNotEmpty(), "someone on stage at $viewport")
            mascots.forEach { (agent, tile) ->
                val inside = tile.left >= stage.left - TOLERANCE && tile.right <= stage.right + TOLERANCE &&
                    tile.top >= stage.top - TOLERANCE && tile.bottom <= stage.bottom + TOLERANCE
                assertTrue(inside, "${agent.id} clipped at $viewport: $tile in $stage")
                assertFalse(body(tile).overlaps(line), "${agent.id} covers the line at $viewport")
                assertFalse(body(tile).overlaps(status), "${agent.id} covers the status at $viewport")
            }
            // The placeholder mark is not drawn: it would read as broken.
            assertEquals(0, onAllNodesWithTag(HomeGreetingTags.MARK).fetchSemanticsNodes().size)
            mascots.size
        }
        assertTrue(counts.last() > counts.first(), "a wider page fits more of the crew: $counts")
    }

    @Test
    fun theBusiestStandsNearestTheCorner() = runComposeUiTest {
        showGreeting { VIEWPORTS.last() }
        waitForIdle()
        val stage = onNodeWithTag(HomeGreetingTags.STAGE).getUnclippedBoundsInRoot()
        val corner = Offset(stage.left.value, stage.bottom.value)
        val busiest = pool.maxBy { updates.getValue(it.id) }
        val nearest = drawnMascots().minBy { (_, tile) ->
            val box = body(tile)
            (Offset((box.left.value + box.right.value) / 2f, (box.top.value + box.bottom.value) / 2f) - corner).getDistance()
        }
        assertEquals(busiest.id, nearest.first.id)
    }

    @Test
    fun aDraggedMascotGoesBackToTheSimWhenLetGo() = runComposeUiTest {
        showGreeting { VIEWPORTS.last() }
        waitForIdle()
        val (agent, before) = drawnMascots().first()
        onNodeWithTag(HomeGreetingTags.mascot(AgentId(agent.id))).performTouchInput {
            down(center)
            moveBy(Offset(DRAG_PX, -DRAG_PX / 2f))
            moveBy(Offset(DRAG_PX, 0f))
            up()
        }
        waitForIdle()
        val after = onNodeWithTag(HomeGreetingTags.mascot(AgentId(agent.id))).getUnclippedBoundsInRoot()
        assertEquals(before.left.value, after.left.value, EDGE, "back at its spot")
        assertEquals(before.top.value, after.top.value, EDGE, "back at its spot")
    }

    @Test
    fun tappingAMascotShowsItsStats() = runComposeUiTest {
        showGreeting { VIEWPORTS.last() }
        waitForIdle()
        val (agent, _) = drawnMascots().first()
        onNodeWithTag(HomeGreetingTags.mascot(AgentId(agent.id))).performClick()
        waitForIdle()
        val card = onAllNodesWithTag(LETTA_FACTS_POPOVER_TAG, useUnmergedTree = true).fetchSemanticsNodes()
        assertTrue(card.isNotEmpty(), "the stats card opens")
    }

    @Test
    fun theStatsCardReadsWhatTheAppKnows() {
        val now = Instant.fromEpochSeconds(NOW_SECONDS)
        val stat = FleetAgentStat(
            agentId = "a",
            name = "Planner",
            model = "openai/gpt-x",
            conversationCount = 7,
            lastActivity = now - 2.hours,
            running = true,
            activityByDay = listOf(0, 3, 0, 1, 2, 5),
        )
        val registry = MascotIdentityRegistry()
        // Presence names a tool each time the agent reaches for one: memory twice, web_search once.
        listOf("memory", "web_search", "memory").forEach { tool ->
            registry.setPresence("a", AgentPresence(AgentActivityKind.WORKING, toolName = tool))
        }
        registry.setPresence(
            "a",
            AgentPresence(
                activity = AgentActivityKind.WORKING,
                toolName = "memory",
                edges = RunEdges(sent = 4, toolsStarted = 9, completed = 3, failed = 1),
            ),
        )
        val facts = (registry.greetingLiveFacts(AgentId("a")) + fleetFacts(stat, now)).toMap()
        assertEquals("Busy with memory", facts["Mood"])
        assertEquals("4 this session", facts["Messages"])
        assertEquals("9 calls", facts["Tools used"])
        assertEquals("memory", facts["Favourite"])
        assertEquals("3 done · 1 missed", facts["Runs"])
        assertEquals("7", facts["Chats"])
        assertEquals("3 days", facts["Streak"])
        assertEquals("4 of 6 days", facts["Uptime"])
        assertEquals("2h ago", facts["Last seen"])
        assertEquals("gpt-x", facts["Model"])
    }

    @Test
    fun theCrewLooksTheSameEveryVisitAndVaries() {
        val traits = pool.map { LineupTrait.of(LineupMember(it.id)) }
        assertEquals(traits.map { it.size to it.tilt }, pool.map { LineupTrait.of(LineupMember(it.id)) }.map { it.size to it.tilt })
        assertTrue(traits.map { it.size }.distinct().size > 1, "sizes vary")
        assertTrue(traits.map { it.tilt }.distinct().size > 1, "tilts vary")
    }

    @Test
    fun aBusyAgentStandsBigger() {
        pool.forEach { agent ->
            val idle = LineupTrait.of(LineupMember(agent.id))
            val busy = LineupTrait.of(LineupMember(agent.id, busy = true))
            assertTrue(busy.size >= idle.size)
        }
    }

    @Test
    fun presenceFoldsIntoAMood() {
        assertEquals(GreetingMood.IDLE, null.greetingMood())
        assertEquals(GreetingMood.ERROR, AgentPresence(activity = AgentActivityKind.WORKING, error = true).greetingMood())
        assertEquals(GreetingMood.WAITING, AgentPresence(awaitingApproval = true).greetingMood())
        assertEquals(GreetingMood.THINKING, AgentPresence(activity = AgentActivityKind.THINKING).greetingMood())
        assertEquals(GreetingMood.WORKING, AgentPresence(activity = AgentActivityKind.SPEAKING).greetingMood())
        assertEquals(GreetingMood.ASLEEP, AgentPresence(dreaming = true).greetingMood())
    }

    private companion object {
        val VIEWPORTS: List<Dp> = listOf(360.dp, 700.dp, 760.dp, 1200.dp)
        const val GREETING_POOL = 12
        const val UPDATE_SPREAD = 5
        const val EVENING = 19
        const val DRAG_PX = 80f
        const val NOW_SECONDS = 1_800_000_000L

        /** Dp rounding when comparing an edge. */
        const val EDGE = 0.5f

        /** A tilted tile's bounds grow by about this much; the body inside it does not. */
        val TOLERANCE = 3.dp
    }
}

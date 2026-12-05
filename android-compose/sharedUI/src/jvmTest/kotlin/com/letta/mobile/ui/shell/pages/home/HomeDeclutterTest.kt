@file:OptIn(ExperimentalTestApi::class)

package com.letta.mobile.ui.shell.pages.home

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.letta.mobile.data.home.FleetAgentStat
import com.letta.mobile.data.home.FleetOverview
import com.letta.mobile.data.home.FleetRecentConversation
import com.letta.mobile.data.home.FleetSummary
import com.letta.mobile.data.home.HomePageReducer
import com.letta.mobile.data.home.HomePageState
import com.letta.mobile.data.home.HomeShortcut
import com.letta.mobile.data.home.HomeStats
import com.letta.mobile.ui.mascot.AgentAvatarTestTag
import com.letta.mobile.ui.theme.LocalReducedMotion
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes

/**
 * Home's greeting lineup stays at every width with every agent's still disc inside the page and the
 * stage, never cut off at an edge. The RECENT block is left out with no conversations, and its
 * "See all" draws only when there is more than the block shows.
 */
class HomeDeclutterTest {
    private val now = Clock.System.now()

    @Test
    fun theLineupStaysAtEveryWidthAndEveryDiscIsInsideThePage() = ALL_VIEWPORTS.forEach { width ->
        runComposeUiTest {
            show(loaded(), width)
            onNodeWithTag(HomeGreetingTags.STAGE).assertExists()
            val page = onNodeWithTag(HomePageTags.PAGE).getUnclippedBoundsInRoot()
            assertEquals(width.value, (page.right - page.left).value, 0.5f, "page width at $width")
            val stage = onNodeWithTag(HomeGreetingTags.STAGE).getUnclippedBoundsInRoot()
            val inStage = hasTestTag(AgentAvatarTestTag) and hasAnyAncestor(hasTestTag(HomeGreetingTags.STAGE))
            val discs = onAllNodes(inStage, useUnmergedTree = true)
            val count = discs.fetchSemanticsNodes().size
            assertTrue(count > 0, "the lineup draws agents at $width")
            (0 until count).forEach { index ->
                // Unclipped: a disc cut off by the list's edge must still count as outside.
                val disc = discs[index].getUnclippedBoundsInRoot()
                val left = disc.left
                val right = disc.right
                assertTrue(left >= page.left && right <= page.right, "a disc ($left..$right) leaves the page at $width")
                val inside = left >= stage.left - TOLERANCE && right <= stage.right + TOLERANCE
                assertTrue(inside, "a disc ($left..$right) leaves the stage (${stage.left}..${stage.right}) at $width")
            }
        }
    }

    @Test
    fun withNoConversationsTheRecentBlockIsLeftOut() = ALL_VIEWPORTS.forEach { width ->
        runComposeUiTest {
            val empty = HomePageReducer.withStats(HomePageState(availableShortcuts = OFFERED), HomeStats(loading = false))
            show(empty, width)
            onNodeWithTag(HomePageTags.RECENTS).assertDoesNotExist()
            onNodeWithTag(HomePageTags.seeAll(HomeShortcut.CONVERSATIONS)).assertDoesNotExist()
            onNodeWithTag(HomePageTags.STATS_STRIP).assertExists()
        }
    }

    @Test
    fun seeAllDrawsOnlyWhenThereIsMoreThanTheBlockShows() = ALL_VIEWPORTS.forEach { width ->
        runComposeUiTest {
            show(loaded(recents = RECENT_MANY, total = TOTAL_MANY), width)
            onNodeWithTag(HomePageTags.RECENTS).assertExists()
            onNodeWithTag(HomePageTags.seeAll(HomeShortcut.CONVERSATIONS)).assertExists()
        }
        runComposeUiTest {
            val few = loaded(recents = RECENT_FEW, total = RECENT_FEW)
            show(few, width)
            onNodeWithTag(HomePageTags.RECENTS).assertExists()
            onNodeWithTag(HomePageTags.seeAll(HomeShortcut.CONVERSATIONS)).assertDoesNotExist()
            assertEquals(
                RECENT_FEW,
                few.fleet.recent.count { onAllNodesWithTag(HomePageTags.recent(it)).fetchSemanticsNodes().isNotEmpty() },
            )
        }
    }

    private fun ComposeUiTest.show(state: HomePageState, width: Dp) {
        setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    Box(Modifier.requiredSize(width, PAGE_HEIGHT)) {
                        HomePage(state = state, callbacks = InertHomeCallbacks, options = GREETED)
                    }
                }
            }
        }
        waitForIdle()
    }

    private fun loaded(recents: Int = RECENT_MANY, total: Int = TOTAL_MANY): HomePageState {
        val agents = AGENTS.mapIndexed { index, name ->
            FleetAgentStat(
                agentId = "a-$index",
                name = name,
                model = "openai/gpt-5",
                conversationCount = AGENTS.size - index,
                lastActivity = now,
                running = index == 1,
                activityByDay = List(DAYS) { it % 3 },
            )
        }
        val recent = (0 until recents).map { index ->
            val at = now - (index * 10 + 4).minutes
            val agent = agents[index % agents.size]
            FleetRecentConversation("c-$index", agent.agentId, agent.name, "Chat $index", "Preview $index", at, at.toString())
        }
        val summary = FleetSummary(totalAgents = agents.size, totalConversations = total, activeToday = 2, runningNow = 1)
        val withFleet = HomePageReducer.withFleet(HomePageState(availableShortcuts = OFFERED), FleetOverview(summary, agents, recent))
        return HomePageReducer.withStats(withFleet, HomeStats(loading = false, toolCount = 14))
    }

    private companion object {
        val AGENTS = listOf("Scout", "Planner", "Archivist", "Courier", "Sage")
        val GREETED = HomePageOptions(greeting = HomeGreetingOptions(hour = 9))
        val OFFERED = setOf(HomeShortcut.CONVERSATIONS, HomeShortcut.AGENTS)
        val ALL_VIEWPORTS: List<Dp> = listOf(360.dp, 700.dp, 760.dp, 1200.dp)
        val PAGE_HEIGHT = 1400.dp
        const val DAYS = 14
        const val RECENT_MANY = 8
        const val TOTAL_MANY = 42
        const val RECENT_FEW = 2

        /** A tilted disc's bounds grow by about this much. */
        val TOLERANCE = 2.dp
    }
}

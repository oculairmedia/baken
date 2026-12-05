@file:OptIn(ExperimentalTestApi::class)

package com.letta.mobile.ui.shell.pages.schedules

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.AgentSummary
import com.letta.mobile.data.schedules.CronTask
import com.letta.mobile.data.schedules.ScheduleClock
import com.letta.mobile.data.schedules.ScheduleLibraryState
import com.letta.mobile.data.schedules.SchedulesView
import com.letta.mobile.ui.host.LettaHost
import com.letta.mobile.ui.host.LocalPaneWindowClass
import com.letta.mobile.ui.host.PaneWindowClass
import com.letta.mobile.ui.host.ProvideLettaHost
import com.letta.mobile.ui.schedules.SCHEDULE_AGENDA_EMPTY_DAYS_TAG
import com.letta.mobile.ui.theme.LettaDimens
import com.letta.mobile.ui.theme.SharedMaterialTheme
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.datetime.TimeZone

/**
 * The Schedules page's layout at the four widths every UI change is checked at, opened for one
 * agent the way the shell opens it. No per-agent chips repeat the shell's choice, one "All agents"
 * switch widens the scope, the view switcher sits in the header from a wide window (even where the
 * shell's rail leaves the page itself narrower) and at the bottom below it, and the agenda folds the
 * empty weekend into one line.
 */
class SchedulesPageGeometryTest {
    @Test
    fun noAgentChipsAndOneAllAgentsSwitchAtEveryWidth() = WIDTHS.forEach { width ->
        runAt(width) {
            onNodeWithTag(SchedulesPageTags.ALL_AGENTS).assertExists().assertIsOff()
            AGENTS.drop(1).forEach { agent -> onAllNodesWithText(agent.name).assertCountEquals(0) }
            onAllNodesWithText("All").assertCountEquals(0)
        }
    }

    @Test
    fun theSwitcherSitsInTheHeaderFromAWideWindowAndAtTheBottomBelowIt() = WIDTHS.forEach { width ->
        runAt(width) {
            val agenda = onNodeWithTag(SchedulesPageTags.view(SchedulesView.Agenda)).getBoundsInRoot()
            if (width >= LettaDimens.Pane.wideBreakpoint) {
                onNodeWithTag(SchedulesPageTags.VIEW_BAR).assertDoesNotExist()
                val tabs = onNodeWithTag(SchedulesPageTags.VIEW_TABS).getBoundsInRoot()
                assertTrue(tabs.top < agenda.top, "at $width the switcher (top ${tabs.top}) sits above the agenda (${agenda.top})")
            } else {
                onNodeWithTag(SchedulesPageTags.VIEW_TABS).assertDoesNotExist()
                val bar = onNodeWithTag(SchedulesPageTags.VIEW_BAR).getBoundsInRoot()
                assertTrue(bar.top >= agenda.bottom, "at $width the switcher (top ${bar.top}) sits below the agenda (${agenda.bottom})")
                val page = onRoot().getBoundsInRoot()
                assertTrue(bar.bottom >= page.bottom - 1.dp, "at $width the switcher ends at the page's bottom edge (${bar.bottom})")
            }
        }
    }

    @Test
    fun theEmptyWeekendFoldsIntoOneQuietLineAtEveryWidth() = WIDTHS.forEach { width ->
        runAt(width) {
            onAllNodesWithTag(SCHEDULE_AGENDA_EMPTY_DAYS_TAG).assertCountEquals(1)
            onNodeWithText("Sat 31 – Sun 1 · nothing scheduled").assertExists()
            onAllNodesWithText("· 0 runs", substring = true, ignoreCase = true).assertCountEquals(0)
            // Days with runs keep their headings.
            val friday = onAllNodesWithText("Friday, Oct 30", substring = true, ignoreCase = true).fetchSemanticsNodes()
            assertTrue(friday.isNotEmpty(), "at $width Friday keeps its heading")
        }
    }

    /**
     * The page as the shell draws it at a [width]dp window: a wide window pins the wide window class
     * and leaves the page what the agent rail does not take, so at 760 the page is under the wide
     * breakpoint while the window is over it.
     */
    private fun runAt(width: Dp, block: ComposeUiTest.() -> Unit) =
        runDesktopComposeUiTest(width = width.value.toInt(), height = HEIGHT) {
            val windowClass = PaneWindowClass.of(width)
            val wide = windowClass == PaneWindowClass.Wide
            val pageWidth = if (wide) width - LettaDimens.Pane.railWidth else width
            setContent {
                SharedMaterialTheme(darkTheme = true) {
                    ProvideLettaHost(if (wide) LettaHost.Pointer else LettaHost.Touch) {
                        CompositionLocalProvider(LocalPaneWindowClass provides windowClass) {
                            Surface(Modifier.width(pageWidth).fillMaxHeight()) {
                                Box {
                                    SchedulesPage(
                                        state = STATE,
                                        actions = SchedulesPageActions(),
                                        options = SchedulesPageOptions(
                                            initialView = SchedulesView.Agenda, fixedClock = CLOCK, touch = !wide,
                                        ),
                                    )
                                }
                            }
                        }
                    }
                }
            }
            waitForIdle()
            block()
        }

    private companion object {
        val WIDTHS = listOf(360.dp, 700.dp, 760.dp, 1200.dp)

        // Tall enough that the whole agenda week is composed at every width.
        const val HEIGHT = 1800
        val ZONE = TimeZone.of("America/New_York")

        // Wednesday, Oct 28 2026, 10:20 in New York: the agenda runs Wed 28 to Tue 3.
        val CLOCK = ScheduleClock(Instant.parse("2026-10-28T14:20:00Z"), ZONE)
        val AGENTS = listOf("Scout", "Planner", "Archivist").mapIndexed { i, name -> AgentSummary(AgentId("agent-${i + 1}"), name) }

        // Scout's schedules run on weekdays only; the other agents' daily ones are out of scope.
        val CRONS = listOf(
            CronTask("c1", "agent-1", name = "Morning standup", cron = "0 9 * * 1-5", recurring = true, timezone = "America/New_York"),
            CronTask("c2", "agent-1", name = "Release check-in", cron = "0 15 * * 1-5", recurring = true, timezone = "America/New_York"),
            CronTask("c3", "agent-2", name = "Calendar sync", cron = "0 9 * * *", recurring = true, timezone = "America/New_York"),
            CronTask("c4", "agent-3", name = "Nightly memory sweep", cron = "30 2 * * *", recurring = true, timezone = "America/New_York"),
        )
        val STATE = SchedulesPageState(
            library = ScheduleLibraryState(isLoading = false, agents = AGENTS, selectedAgentId = "agent-1"),
            crons = CRONS,
            focusedAgentId = "agent-1",
            canCreate = true,
        )
    }
}

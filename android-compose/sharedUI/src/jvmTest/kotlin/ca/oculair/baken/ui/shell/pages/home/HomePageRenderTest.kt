@file:OptIn(ExperimentalTestApi::class)

package ca.oculair.baken.ui.shell.pages.home

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.ExperimentalTestApi
import ca.oculair.baken.data.presence.AgentPresence
import ca.oculair.baken.ui.host.LettaPane
import ca.oculair.baken.ui.host.LettaPaneKind
import ca.oculair.baken.ui.mascot.LocalMascotRegistry
import ca.oculair.baken.ui.mascot.MascotIdentityRegistry
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.runDesktopComposeUiTest
import ca.oculair.baken.data.home.FleetAgentStat
import ca.oculair.baken.data.home.FleetOverview
import ca.oculair.baken.data.home.FleetRecentConversation
import ca.oculair.baken.data.home.FleetSummary
import ca.oculair.baken.data.home.HomePageReducer
import ca.oculair.baken.data.home.HomePageState
import ca.oculair.baken.data.home.HomeStats
import ca.oculair.baken.ui.host.LettaHost
import ca.oculair.baken.ui.host.ProvideLettaHost
import ca.oculair.baken.ui.theme.SharedMaterialTheme
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.datetime.TimeZone

/**
 * Home with a realistic fleet, rendered to build/home-render/ for review (letta-mobile-ob7z8),
 * plus the Today / Yesterday / Previous 7 days / Earlier bucketing of the recents list.
 */
class HomePageRenderTest {
    @Test
    fun plazaRemovesWarmTintFromLightAndDarkThemes() {
        // Warm, cool and green themes, light and dark: each becomes a grey of the same brightness.
        for (base in listOf(Color(0xFFFFF1DA), Color(0xFF241A12), Color(0xFFDDE8FF), Color(0xFF102418))) {
            val neutral = plazaBackground(base)
            assertEquals(neutral.red, neutral.green, "no red or green cast in $base")
            assertEquals(neutral.green, neutral.blue, "no blue cast in $base")
            assertEquals(base.luminance(), neutral.luminance(), 0.01f, "the brightness is kept for $base")
        }
    }

    private val now = Clock.System.now()

    @Test
    fun recentsBucketByLocalDayKeepingOrder() {
        val noon = Instant.parse("2026-10-30T12:00:00Z")
        val rows = listOf(
            conversation("c-0", null),
            conversation("c-1", noon - 2.hours),
            conversation("c-2", noon - 1.days),
            conversation("c-3", noon - 3.days),
            conversation("c-4", noon - 30.days),
            conversation("c-5", noon - 3.hours),
        )
        val groups = recentDayGroups(rows, noon, TimeZone.UTC)
        assertEquals(RecentDay.entries, groups.map { it.day })
        assertEquals(listOf("c-0", "c-1", "c-5"), groups.first().conversations.map { it.conversationId }, "undated rows count as today")
        assertEquals(emptyList(), recentDayGroups(emptyList(), noon, TimeZone.UTC))
    }

    @Test
    fun wideHomeRendersRecentsAboveTheCounters() = render("home-wide.png", WIDE_PX, HEIGHT_PX)

    @Test
    fun compactHomeRendersRecentsAboveTheCounters() = render("home-compact.png", COMPACT_PX, HEIGHT_PX)

    private fun render(name: String, width: Int, height: Int) = runDesktopComposeUiTest(width = width, height = height) {
        setContent {
            SharedMaterialTheme(darkTheme = true) {
                ProvideLettaHost(LettaHost.Pointer) {
                    Surface(Modifier.fillMaxSize()) {
                        HomePage(
                            state = state(),
                            callbacks = InertHomeCallbacks,
                            options = HomePageOptions(greeting = HomeGreetingOptions(hour = if (width == COMPACT_PX) 9 else 21)),
                        )
                    }
                }
            }
        }
        waitForIdle()
        val recents = onNodeWithTag(HomePageTags.RECENTS).getUnclippedBoundsInRoot().top
        val stats = onNodeWithTag(HomePageTags.STATS_STRIP).getUnclippedBoundsInRoot().top
        assertTrue(recents < stats, "recents ($recents) sit above the stats strip ($stats)")
        val file = File("build/home-render").apply { mkdirs() }.resolve(name)
        ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", file)
        println("home snapshot: ${file.absolutePath}")
    }

    private fun tap(current: Int, shown: Int): String {
        val outcomes = mutableListOf<String>()
        val navigation = InertHomeCallbacks.navigation.copy(
            onOpenAgent = { outcomes.add(it) },
            onOpenConversation = { outcomes.add(it.conversationId) },
        )
        fun rows(count: Int, prefix: String) = List(count) { conversation("$prefix$it", now) }
        runningTap(RunningChats(rows(current, "now"), rows(shown, "shown")), "agent", navigation) { outcomes.add("list") }
        return outcomes.single()
    }

    @Test fun endedMeanwhileOpensShownChat() = assertEquals("shown0", tap(0, 1))
    @Test fun unknownConversationOpensAgent() = assertEquals("agent", tap(0, 0))
    @Test fun oneOfTwoOpensTheRightOne() = assertEquals("now0", tap(1, 2))

    @Test
    fun noStateIsDead() {
        for (current in 0..2) for (shown in 0..2) assertTrue(tap(current, shown).isNotEmpty())
    }

    @Test fun twoRunningShowTitlesAndTime() = runningRender(COMPACT_PX, true)
    @Test fun tileFollowsTheSameRule() = runningRender(WIDE_PX, false)
    @Test fun phoneLight() = runningRender(COMPACT_PX, false)
    @Test fun desktopDark() = runningRender(WIDE_PX, true)

    private fun runningRender(width: Int, dark: Boolean) = runDesktopComposeUiTest(width = width, height = HEIGHT_PX) {
        val registry = MascotIdentityRegistry()
        val opened = mutableListOf<String>()
        val navigation = InertHomeCallbacks.navigation.copy(onOpenConversation = { opened.add(it.conversationId) })
        val callbacks = InertHomeCallbacks.copy(navigation = navigation)
        val options = HomePageOptions(runningPane = { dismiss, content ->
            LettaPane(LettaPaneKind.Adaptive(), onDismiss = dismiss) { content() }
        })
        val titles = mapOf("first" to "Review migration", "second" to "Fix dashboard")
        val base = state()
        val model = base.copy(fleet = base.fleet.copy(conversationTitles = titles))
        fun publish(count: Int) {
            val chats = titles.keys.take(count).associateWith { (now - 4.minutes).toEpochMilliseconds() }
            registry.updatePresence(mapOf("a-1" to AgentPresence(runningChats = chats)))
        }
        publish(1)
        setContent {
            SharedMaterialTheme(darkTheme = dark) {
                ProvideLettaHost(if (width == COMPACT_PX) LettaHost.Touch else LettaHost.Pointer) {
                    CompositionLocalProvider(LocalMascotRegistry provides registry) {
                        Surface(Modifier.fillMaxSize()) { HomePage(model, callbacks, options = options) }
                    }
                }
            }
        }
        fun capture(stage: String) {
            waitForIdle()
            val file = File("build/home-running").apply { mkdirs() }.resolve("$width-$dark-$stage.png")
            val root = if (stage == "list") onAllNodes(isRoot())[1] else onRoot()
            ImageIO.write(root.captureToImage().toAwtImage(), "png", file)
        }
        capture("one")
        onNodeWithTag(HomePageTags.NOW_STRIP).performClick()
        runOnIdle { publish(2) }
        capture("two")
        onNodeWithTag(HomePageTags.NOW_STRIP).performClick()
        capture("list")
        onNodeWithTag("running-first").performClick()
        onNodeWithTag(HomePageTags.stat("Running now")).performScrollTo().performClick()
        onNodeWithTag("running-second").performClick()
        runOnIdle { assertEquals(listOf("first", "first", "second"), opened) }
    }

    private fun state(): HomePageState {
        val agents = listOf("Scout", "Planner", "Archivist", "Courier", "Sage").mapIndexed { index, name ->
            FleetAgentStat(
                agentId = "a-$index",
                name = name,
                model = "openai/gpt-5",
                conversationCount = 10 - index,
                lastActivity = now,
                running = index == 1,
                activityByDay = List(14) { it % 3 },
            )
        }
        val ages = listOf(4.minutes, 50.minutes, 3.hours, 26.hours, 30.hours, 3.days, 5.days, 20.days)
        val titles = listOf(
            "Trip planning", "Quarterly review notes", "Fix the flaky login test", "Groceries",
            "Reading list", "Garden layout", "Tax documents", "Birthday ideas",
        )
        val recent = titles.mapIndexed { index, title ->
            val at = now - ages[index]
            val agent = agents[index % agents.size]
            FleetRecentConversation("c-$index", agent.agentId, agent.name, title, "Last message preview for $title", at, at.toString())
        }
        val summary = FleetSummary(totalAgents = 5, totalConversations = 42, activeToday = 2, runningNow = 1)
        val fleet = FleetOverview(summary = summary, agents = agents, recent = recent)
        val withFleet = HomePageReducer.withFleet(HomePageState(), fleet)
        val withPins = HomePageReducer.withPins(withFleet, listOf("shortcut:SCHEDULES", "agent:a-2"))
        return HomePageReducer.withStats(withPins, HomeStats(loading = false, toolCount = 14, blockCount = 1441))
    }

    private fun conversation(id: String, at: Instant?) =
        FleetRecentConversation(id, "a-1", "Scout", id, "", at, at?.toString() ?: "Queued")

    private companion object {
        const val WIDE_PX = 1200
        const val COMPACT_PX = 420
        const val HEIGHT_PX = 1400
    }
}

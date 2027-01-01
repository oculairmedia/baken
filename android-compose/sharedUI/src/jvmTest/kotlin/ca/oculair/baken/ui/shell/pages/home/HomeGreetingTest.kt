@file:OptIn(ExperimentalTestApi::class)

package ca.oculair.baken.ui.shell.pages.home

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composer
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.CompositionTracer
import androidx.compose.runtime.InternalComposeTracingApi
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.getOrNull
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
import ca.oculair.baken.data.home.FleetAgentStat
import ca.oculair.baken.data.home.HomeAgentRef
import ca.oculair.baken.data.home.greeting.GreetingMood
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.presence.AgentActivityKind
import ca.oculair.baken.data.presence.AgentPresence
import ca.oculair.baken.data.presence.RunEdges
import ca.oculair.baken.ui.components.LETTA_FACTS_POPOVER_TAG
import ca.oculair.baken.ui.mascot.MascotIdentityRegistry
import ca.oculair.baken.ui.mascot.greetingLiveFacts
import ca.oculair.baken.ui.mascot.greetingMood
import ca.oculair.baken.ui.shell.pages.home.cast.CastBody
import ca.oculair.baken.ui.shell.pages.home.cast.CastField
import ca.oculair.baken.ui.shell.pages.home.cast.CastMotionWork
import ca.oculair.baken.ui.shell.pages.home.cast.CastGuards
import ca.oculair.baken.ui.shell.pages.home.cast.LocalCastGuards
import ca.oculair.baken.ui.shell.tokens.ShellDimens
import ca.oculair.baken.ui.theme.LocalDecorationActive
import ca.oculair.baken.ui.theme.LocalReducedMotion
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
    @Test
    fun runningFleetIsNotQuietEvenOutsideTheVisibleCast() {
        val planner = FleetAgentStat("p", "Planner", null, 1, null, true, emptyList())
        val cast = GreetingCast(listOf(HomeAgentRef("p", "Planner")), fleet = listOf(planner))
        assertEquals(GreetingMood.WORKING, cast.statusAgents { GreetingMood.IDLE }.single().mood)
        assertEquals(GreetingMood.WAITING, cast.statusAgents { GreetingMood.WAITING }.single().mood)
        val hidden = cast.copy(agents = emptyList()).statusAgents { GreetingMood.IDLE }
        assertEquals("Planner is on it", ca.oculair.baken.data.home.greeting.greetingStatusLine(hidden))
    }

    private val pool = (1..GREETING_POOL).map { HomeAgentRef("agent-$it", "Agent $it") }
    private val updates = pool.withIndex().associate { (index, agent) -> agent.id to (index * UPDATE_SPREAD) % GREETING_POOL }

    private fun ComposeUiTest.showGreeting(reduced: Boolean = true, open: ((String) -> Unit)? = null, width: () -> Dp) {
        setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalReducedMotion provides reduced) {
                    Box(Modifier.requiredWidth(width())) {
                        HomeGreeting(GreetingCast(pool, updates, openAgent = open), HomeGreetingOptions(hour = EVENING), hydrating = false)
                    }
                }
            }
        }
    }

    @Test
    fun aHomeOpenedInTheBackgroundShowsItsCastAndThenRests() = runComposeUiTest {
        setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalDecorationActive provides false) {
                    Box(Modifier.requiredWidth(900.dp)) {
                        HomeGreeting(GreetingCast(pool, updates, openAgent = null), HomeGreetingOptions(hour = EVENING), hydrating = false)
                    }
                }
            }
        }
        awaitSettled()
        assertTrue(drawnMascots().isNotEmpty())
        val steps = CastMotionWork.steps
        mainClock.advanceTimeBy(2_000)
        assertEquals(steps, CastMotionWork.steps, "a settled cast in the background asks for no frames")
    }

    private fun ComposeUiTest.drawnMascots(): List<Pair<HomeAgentRef, DpRect>> = pool.mapNotNull { agent ->
        val tag = HomeGreetingTags.mascot(AgentId(agent.id))
        if (onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty()) null else agent to onNodeWithTag(tag).getUnclippedBoundsInRoot()
    }

    /** Wait for both queued placement and motion, not just temporarily unchanged bounds. */
    private fun ComposeUiTest.awaitSettled() {
        waitUntil(timeoutMillis = SETTLE_TIMEOUT_MS) {
            val stage = onAllNodesWithTag(HomeGreetingTags.STAGE).fetchSemanticsNodes().singleOrNull()
            stage?.config?.getOrNull(CastSettledKey) == true
        }
        waitForIdle()
    }

    /** The drawn character inside a tile's bounds. */
    private fun body(tile: DpRect): DpRect {
        val inset = (tile.right - tile.left) * (1f - ShellDimens.homeLineupBodyShare) / 2
        return DpRect(tile.left + inset, tile.top + inset, tile.right - inset, tile.bottom - inset)
    }

    private fun DpRect.overlaps(other: DpRect): Boolean =
        left < other.right && other.left < right && top < other.bottom && other.top < bottom

    @Test
    fun wideOffscreenGreetingGuardsMatchUnclippedTextBounds() = runComposeUiTest {
        val guards = CastGuards()
        setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalReducedMotion provides true, LocalCastGuards provides guards) {
                    Box(Modifier.requiredWidth(VIEWPORTS.last())) {
                        HomeGreeting(GreetingCast(pool, updates), HomeGreetingOptions(hour = EVENING), hydrating = false)
                    }
                }
            }
        }
        awaitSettled()
        val stage = onNodeWithTag(HomeGreetingTags.STAGE).getUnclippedBoundsInRoot()
        val line = onNodeWithTag(HomeGreetingTags.LINE).getUnclippedBoundsInRoot()
        val status = onNodeWithTag(HomeGreetingTags.STATUS).getUnclippedBoundsInRoot()
        assertTrue(stage.left < 0.dp, "test must place the stage partly outside the window: $stage")
        assertEquals(VIEWPORTS.last().value, (stage.right - stage.left).value, TOLERANCE.value)
        listOf("greeting-line" to line, "greeting-status" to status).forEach { (key, expected) ->
            val actual = checkNotNull(guards.rects[key])
            assertEquals(expected.left.value, actual.left, TOLERANCE.value, "$key left")
            assertEquals(expected.top.value, actual.top, TOLERANCE.value, "$key top")
            assertEquals(expected.right.value, actual.right, TOLERANCE.value, "$key right")
            assertEquals(expected.bottom.value, actual.bottom, TOLERANCE.value, "$key bottom")
        }
    }

    @Test
    fun theCastFillsTheContainerAndNeverCoversTheLines() = runComposeUiTest {
        var width by mutableStateOf(VIEWPORTS.first())
        showGreeting { width }
        val counts = VIEWPORTS.map { viewport ->
            width = viewport
            awaitSettled()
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
        awaitSettled()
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
    fun aDraggedMascotKeepsItsNewHomeWhenLetGo() = runComposeUiTest {
        showGreeting { VIEWPORTS.last() }
        awaitSettled()
        val (agent, before) = drawnMascots().first()
        onNodeWithTag(HomeGreetingTags.mascot(AgentId(agent.id))).performTouchInput {
            down(center)
            moveBy(Offset(DRAG_PX, -DRAG_PX / 2f))
            moveBy(Offset(DRAG_PX, 0f))
            up()
        }
        val node = onNodeWithTag(HomeGreetingTags.mascot(AgentId(agent.id)))
        awaitSettled()
        val after = node.getUnclippedBoundsInRoot()
        assertTrue(after.left.value > before.left.value + EDGE, "drag moved the mascot right")
        mainClock.advanceTimeBy(1000L)
        val settled = node.getUnclippedBoundsInRoot()
        assertEquals(after.left.value, settled.left.value, EDGE, "keeps new x")
        assertEquals(after.top.value, settled.top.value, EDGE, "keeps new y")
    }

    @Test
    fun plazaTapOpensOnlyTheChosenAgent() = runComposeUiTest {
        val opened = mutableListOf<String>()
        showGreeting(open = { opened += it }) { VIEWPORTS.last() }
        awaitSettled()
        val agent = drawnMascots().last().first
        onNodeWithTag(HomeGreetingTags.mascot(AgentId(agent.id))).performClick()
        waitForIdle()
        assertEquals(listOf(agent.id), opened)
    }

    @Test
    fun visitsApproachAFriendWithoutChangingHome() {
        val stage = CastStage()
        stage.field = CastField(400f, 200f)
        stage.bodies = listOf("a", "b").map { CastBody(it, 80f, 0.6f, 0) }
        val homes = mapOf("a" to Offset(10f, 50f), "b" to Offset(180f, 50f))
        stage.afterBatch(0, homes)
        val visit = checkNotNull(stage.visitSpot("a", "b"))
        assertTrue(visit.x > homes.getValue("a").x)
        assertEquals(homes, stage.homes)
    }

    @Test
    fun tappingAMascotShowsItsStats() = runComposeUiTest {
        showGreeting { VIEWPORTS.last() }
        awaitSettled()
        val (agent, _) = drawnMascots().first()
        onNodeWithTag(HomeGreetingTags.mascot(AgentId(agent.id))).performClick()
        waitForIdle()
        val card = onAllNodesWithTag(LETTA_FACTS_POPOVER_TAG, useUnmergedTree = true).fetchSemanticsNodes()
        assertTrue(card.isNotEmpty(), "the stats card opens")
    }

    @Test
    fun pendingPlacementCannotReportSettledOrReplaceNewerWork() {
        val stage = CastStage()
        val body = CastBody("a", 72f, ShellDimens.homeLineupBodyShare, 1)
        val field = CastField(300f, 200f)
        stage.field = field
        stage.bodies = listOf(body)
        stage.queue(CastCommand.Update(listOf(body), field))
        stage.queue(CastCommand.Hold(body.id, Offset(20f, 20f)))
        assertFalse(stage.settled)
        stage.afterBatch(1, mapOf(body.id to Offset.Zero))
        assertFalse(stage.settled)
        assertTrue(stage.motion.slots.isEmpty())
        stage.afterBatch(1, mapOf(body.id to Offset(20f, 20f)))
        while (stage.motion.moving) stage.motion.step(1f / 60f)
        assertTrue(stage.settled)
        assertEquals(Offset(20f, 20f), stage.motion.slots.single().position)
        stage.motion.hold(stage.motion.slots.single(), Offset(100f, 20f))
        stage.place(androidx.compose.ui.geometry.Rect(0f, 0f, 150f, 200f), androidx.compose.ui.unit.Density(1f))
        assertEquals(Offset(78f, 20f), stage.motion.slots.single().position)
    }

    @Test
    fun removingAnActorDismissesItsStatsInsteadOfReopeningThem() = runComposeUiTest {
        val agent = pool.first()
        val scene = GreetingScene(seed = 1, booted = true)
        var shown by mutableStateOf(true)
        setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    GreetingCastStage(scene, GreetingCast(if (shown) listOf(agent) else emptyList()), Modifier.requiredWidth(700.dp)) {}
                }
            }
        }
        waitUntil(timeoutMillis = SETTLE_TIMEOUT_MS) {
            onAllNodesWithTag(HomeGreetingTags.mascot(AgentId(agent.id))).fetchSemanticsNodes().isNotEmpty()
        }
        scene.statsFor = agent.id
        waitForIdle()
        shown = false
        waitForIdle()
        assertEquals(null, scene.statsFor)
        shown = true
        waitUntil(timeoutMillis = SETTLE_TIMEOUT_MS) {
            onAllNodesWithTag(HomeGreetingTags.mascot(AgentId(agent.id))).fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(onAllNodesWithTag(LETTA_FACTS_POPOVER_TAG, useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
    }

    /**
     * The perf contract: once the cast has settled, a frame costs it nothing. Over two seconds of
     * frames no motion step runs, no snapshot state is written (so nothing relayouts or redraws on
     * its account) and no composable recomposes. The recomposition counter is checked to see
     * recompositions at all, so a zero cannot come from a tracer that never fires.
     */
    @OptIn(InternalComposeTracingApi::class)
    @Test
    fun aSettledCastDoesNoWorkAndRecomposesNothingPerFrame() = runComposeUiTest {
        var width by mutableStateOf(VIEWPORTS.last())
        showGreeting(reduced = false) { width }
        awaitSettled()
        mainClock.autoAdvance = false
        var composed = 0
        var writes = 0
        Composer.setTracer(
            object : CompositionTracer {
                override fun isTraceInProgress(): Boolean = true
                override fun traceEventStart(key: Int, dirty1: Int, dirty2: Int, info: String) {
                    composed++
                }
                override fun traceEventEnd() = Unit
            },
        )
        val observer = Snapshot.registerApplyObserver { changed, _ -> writes += changed.size }
        try {
            val steps = CastMotionWork.steps
            repeat(IDLE_FRAMES) { mainClock.advanceTimeByFrame() }
            assertEquals(steps, CastMotionWork.steps, "no motion step while settled")
            assertEquals(0, writes, "no state written while settled")
            assertEquals(0, composed, "nothing recomposed while settled")
            // The counter does see recompositions: a resize recomposes the greeting.
            width = VIEWPORTS.first()
            repeat(RESIZE_FRAMES) { mainClock.advanceTimeByFrame() }
            assertTrue(composed > 0, "the tracer counts recompositions")
        } finally {
            observer.dispose()
            Composer.setTracer(
                object : CompositionTracer {
                    override fun isTraceInProgress(): Boolean = false
                    override fun traceEventStart(key: Int, dirty1: Int, dirty2: Int, info: String) = Unit
                    override fun traceEventEnd() = Unit
                },
            )
        }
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
        assertEquals("4 in tracked chats", facts["Messages"])
        assertEquals("9 calls", facts["Tools used"])
        assertEquals("memory", facts["Favourite"])
        assertEquals("3 done · 1 missed", facts["Runs"])
        assertEquals("7", facts["Chats"])
        assertEquals("3 days", facts["Streak"])
        assertEquals("4 of 6 days", facts["Active days"])
        assertEquals("—", fleetFacts(null, now).toMap()["Active days"])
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
    fun aBusyAgentKeepsItsFootprint() {
        pool.forEach { agent ->
            val idle = LineupTrait.of(LineupMember(agent.id))
            val busy = LineupTrait.of(LineupMember(agent.id, busy = true))
            assertEquals(idle.size, busy.size)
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
        const val IDLE_FRAMES = 120
        const val RESIZE_FRAMES = 5
        const val SETTLE_TIMEOUT_MS = 10_000L

        /** Dp rounding when comparing an edge. */
        const val EDGE = 0.5f

        /** A tilted tile's bounds grow by about this much; the body inside it does not. */
        val TOLERANCE = 3.dp
    }
}

package ca.oculair.baken.ui.memory

import androidx.compose.ui.geometry.Offset
import androidx.compose.runtime.BroadcastFrameClock
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import ca.oculair.baken.data.memory.MemoryGraphEdge
import ca.oculair.baken.data.memory.MemoryGraphEdgeKind
import ca.oculair.baken.data.memory.MemoryGraphNode
import ca.oculair.baken.data.memory.MemoryGraphNodeKind
import ca.oculair.baken.data.memory.MemoryParityGraph
import ca.oculair.baken.data.memory.graph.MemoryGraphLayout
import ca.oculair.baken.data.memory.graph.MemoryGraphLayoutEngine
import ca.oculair.baken.data.memory.graph.MemoryGraphPoint
import ca.oculair.baken.data.memory.graph.MemoryGraphSize
import ca.oculair.baken.data.memory.graph.MemoryGraphView
import ca.oculair.baken.data.memory.graph.MemoryGraphViews
import ca.oculair.baken.data.memory.graph.MemoryGraphZoomLimits
import ca.oculair.baken.ui.components.lettaCount
import ca.oculair.baken.ui.components.lettaPercent
import ca.oculair.baken.ui.components.lettaUsage
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The memory graph's live layout, label rules and number formatting. */
class MemoryGraphPhysicsTest {
    private val view: MemoryGraphView = MemoryGraphViews.build(star(LEAVES), emptySet())
    private val target: MemoryGraphLayout = MemoryGraphLayoutEngine.layout(view)

    private fun physics(previous: MemoryGraphLayout? = null, motion: Boolean = true) = MemoryGraphPhysics.create(
        view = view,
        target = target,
        radiusOf = { MemoryNodeLooks.SMALL_RADIUS },
        start = MemoryGraphPhysicsStart(previous, bloom = true, motion = motion, tuning = MemoryGraphTestTunings.classic),
    )

    @Test
    fun slowFramesStillPresentEachCompletedStep() = runTest {
        val clock = BroadcastFrameClock()
        val live = MemoryGraphLiveLayout()
        live.retarget(view, target, emptyMap(), motion = true)
        val start = live.layout.positions
        backgroundScope.launch(clock) { live.run() }
        repeat(4) { frame ->
            testScheduler.runCurrent()
            clock.sendFrame(frame * 40_000_000L)
        }
        testScheduler.runCurrent()
        assertTrue(live.layout.positions != start, "25 fps must not freeze the bloom until settlement")
    }

    @Test
    fun theFirstChangedTuningKeepsAnExistingLayoutHot() {
        val live = MemoryGraphLiveLayout()
        live.retarget(view, target, emptyMap(), motion = true)
        live.retune(ca.oculair.baken.data.memory.graph.MemoryGraphTuning(repulsion = 6400f), 0)
        assertFalse(live.isSettled, "changed forces must run after the first retune")
        live.retarget(view, target, emptyMap(), motion = false)
        live.retune(ca.oculair.baken.data.memory.graph.MemoryGraphTuning(repulsion = 6500f), 1)
        assertTrue(live.isSettled, "reduced motion stays settled")
    }

    @Test
    fun aFirstOpenBloomsFromTheCentreAndSettlesNearTheControllersLayout() {
        val sim = physics()
        assertTrue(sim.isHot, "a first open blooms")
        val spread = { layout: MemoryGraphLayout -> layout.bounds.width }
        assertTrue(spread(sim.snapshot()) < spread(target) * 0.5f, "the bloom starts compressed")
        var ticks = 0
        while (sim.tick()) ticks++
        assertTrue(ticks in 10..400, "settled in $ticks ticks")
        assertFalse(sim.isHot)
        val settled = sim.snapshot()
        assertTrue(abs(spread(settled) - spread(target)) < spread(target) * 0.15f, "settled near the target spread")
        assertFalse(sim.tick(), "a settled graph does no more work")
    }

    @Test
    fun aPinnedNodeStaysPutWhileItsNeighboursFollow() {
        val sim = physics(previous = target)
        assertFalse(sim.isHot, "an unchanged graph does not move")
        val hub = "agent"
        val pin = MemoryGraphPoint(target[hub]!!.x + 200f, target[hub]!!.y)
        // The leaf the drag stretches most, not one the hub is dragged onto (which collision, not
        // its spring, would move).
        val leaf = (0 until LEAVES).map { "leaf-$it" }.maxBy { id ->
            val at = target[id]!!
            hypot(at.x - pin.x, at.y - pin.y)
        }
        val before = sim.snapshot()[leaf]!!
        repeat(30) {
            sim.pin(hub, pin)
            sim.tick()
        }
        assertEquals(pin, sim.snapshot()[hub])
        val after = sim.snapshot()[leaf]!!
        val followed = hypot(after.x - before.x, after.y - before.y)
        assertTrue(followed > 5f, "a neighbour follows the dragged hub: moved $followed")
        sim.release()
        while (sim.tick()) Unit
        assertFalse(sim.isHot)
    }

    @Test
    fun reducedMotionNeverHeatsAndADraggedNodeMovesAlone() {
        val sim = physics(motion = false)
        assertFalse(sim.isHot, "no bloom under reduced motion")
        assertEquals(target.positions, sim.snapshot().positions, "the graph opens settled")
        val pin = MemoryGraphPoint(10f, 10f)
        sim.pin("leaf-1", pin)
        assertFalse(sim.isHot)
        assertFalse(sim.tick())
        assertEquals(pin, sim.snapshot()["leaf-1"])
        assertEquals(target["leaf-2"], sim.snapshot()["leaf-2"], "nothing else drifts")
    }

    @Test
    fun zoomRevealsFilesWithoutLosingThePinchAnchor() {
        val state = MemoryGraphViewportState(MemoryGraphZoomLimits(0.01f, 10f, 1f), 20f, 20f)
        val size = MemoryGraphSize(360f, 640f)
        state.sync(target, size)
        state.zoomBy(2f)
        assertTrue(state.showDetails)
        val zoomed = state.viewport
        state.sync(target.copy(), size)
        assertEquals(zoomed, state.viewport)
        state.zoomBy(0.8f)
        assertTrue(state.showDetails)
        state.zoomBy(0.6f)
        assertFalse(state.showDetails)
    }

    @Test
    fun settledBoundsReplaceInitialFitButNeverOverridePanning() {
        val state = MemoryGraphViewportState(MemoryGraphZoomLimits.forDensity(2f), fitPaddingPx = 80f, compactFitPaddingPx = 40f)
        val size = MemoryGraphSize(720f, 1220f)
        state.sync(target, size)
        val shifted = target.positions.mapValues { (_, point) -> point.copy(x = point.x + 1000f) }
        val live = MemoryGraphLayout(shifted, ca.oculair.baken.data.memory.graph.MemoryGraphBounds.of(shifted.values))
        state.fitIfUntouched(live)
        shifted.values.forEach { assertTrue(state.viewport.toScreen(it).x in 0f..size.width) }
        state.transform(Offset.Zero, Offset(100f, 0f), 1f)
        val panned = state.viewport
        state.fitIfUntouched(target)
        assertEquals(panned, state.viewport)
    }

    @Test
    fun framingKeepsTheGraphOutOfTheSheetAndTheFitCorner() = kotlinx.coroutines.runBlocking {
        val state = MemoryGraphViewportState(MemoryGraphZoomLimits.forDensity(2f), fitPaddingPx = 176f, compactFitPaddingPx = 80f)
        state.sync(target, MemoryGraphSize(720f, 1220f))
        state.compact = true
        state.insets = MemoryGraphInsets(right = 128f, bottom = 800f)
        state.frame(target.bounds, reducedMotion = true)
        target.positions.values.map(state.viewport::toScreen).forEach { point ->
            assertTrue(point.x in 0f..(720f - 128f), "x ${point.x} is under the fit corner")
            assertTrue(point.y in 0f..(1220f - 800f), "y ${point.y} is under the sheet")
        }
    }

    @Test
    fun labelsKeepTheMeaningfulPart() {
        assertEquals("Emmanuel authorized…", MemoryLabelText.shorten("Emmanuel authorized check-ins every weekday"))
        val id = MemoryLabelText.shorten("iroh://330415cc15c111a9f0e2b7d4c8a1e5f6")
        assertTrue(id.startsWith("iroh://3304") && id.endsWith("a1e5f6") && "…" in id, id)
        assertEquals("persona", MemoryLabelText.shorten("persona"))
    }

    @Test
    fun aLeafsLabelPointsAwayFromItsHub() {
        val direction = MemoryLabelPlacement.direction(Offset(100f, 0f), listOf(Offset(0f, 0f)))
        assertTrue(direction.x > 0.99f, "label points away from the hub: $direction")
        val below = MemoryLabelPlacement.direction(Offset.Zero, emptyList())
        assertEquals(Offset(0f, 1f), below)
    }

    @Test
    fun numbersAreGrouped() {
        assertEquals("1,000,000", lettaCount(1_000_000))
        assertEquals("801 / 1,000,000 tokens", lettaUsage(801, 1_000_000, "tokens"))
        assertEquals("<0.1%", lettaPercent(801, 1_000_000))
        assertEquals("4%", lettaPercent(4, 100))
        assertEquals("37%", lettaPercent(1_840, 5_000))
    }

    private fun star(leaves: Int): MemoryParityGraph {
        val hub = MemoryGraphNode("agent", "Agent", "", MemoryGraphNodeKind.Agent)
        val nodes = (0 until leaves).map { MemoryGraphNode("leaf-$it", "Leaf $it", "", MemoryGraphNodeKind.Memory) }
        val edges = nodes.map { MemoryGraphEdge("agent->${it.id}", "agent", it.id, "remembers", MemoryGraphEdgeKind.Remembers) }
        return MemoryParityGraph(listOf(hub) + nodes, edges)
    }

    private companion object {
        const val LEAVES = 6
    }
}

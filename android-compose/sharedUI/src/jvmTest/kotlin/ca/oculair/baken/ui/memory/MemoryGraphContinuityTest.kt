@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.memory

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import ca.oculair.baken.data.memory.graph.MemoryGraphPoint
import ca.oculair.baken.data.memory.graph.MemoryGraphViewport
import ca.oculair.baken.data.memory.graph.MemoryGraphZoomLimits
import ca.oculair.baken.ui.theme.SharedMaterialTheme
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Drive the canvas effects as well as the live solver: both can move a node on screen. */
class MemoryGraphContinuityTest {
    @Test
    fun filesDuringBloom() = checkMotion(arrival = DURING_BLOOM)

    @Test
    fun filesAfterRest() = checkMotion(arrival = 380)

    private fun checkMotion(arrival: Int) = runDesktopComposeUiTest(width = 360, height = 780) {
        mainClock.autoAdvance = false
        val fixture = MemoryGraphRenderTest()
        val primary = fixture.pageState(MemoryGraphRenderTest.AGENT).copy(selection = null)
        val expanded = primary.withExternalMemory(List(8) { "notes/$it.md" })
        val page = mutableStateOf(primary)
        val session = GraphSession(MemoryGraphViewportState(MemoryGraphZoomLimits.forDensity(1f), 40f, 20f))
        val actions = fixture.actions()
        setContent {
            CompositionLocalProvider(LocalGraphSession provides session) {
                SharedMaterialTheme(darkTheme = true) { MemoryPage(page.value, actions) }
            }
        }
        val frames = mutableListOf<Sample>()
        repeat(arrival + 400) { frame ->
            if (frame == arrival) page.value = expanded
            if (frame > 0) mainClock.advanceTimeByFrame()
            frames += Sample(session.viewport.viewport, session.live.layout.positions, session.live.isSettled)
        }
        assertEquals(primary.view.nodes.size, frames.first().points.size)
        assertEquals(expanded.view.nodes.size, frames.last().points.size)
        checkFrames(frames, arrival)
    }

    private fun checkFrames(frames: List<Sample>, arrival: Int) {
        val velocities = frames.zipWithNext { a, b -> b.delta(a) }
        val steps = velocities.map { it.peak() }
        val acceleration = velocities.zipWithNext { a, b -> b.minusPoints(a).peak() }.max()
        val last = steps.indexOfLast { it > 0f }
        val transforms = frames.map { it.viewport }.distinct()
        val stats = "initial=${steps.take(arrival - 1).max()} after=${steps.drop(arrival - 1).max()} " +
            "acceleration=$acceleration last=$last finalStep=${steps.getOrNull(last)} transforms=$transforms"
        println(stats)
        assertEquals(arrival != DURING_BLOOM, frames[arrival - 1].settled, stats)
        assertTrue(steps.take(arrival - 1).max() > 0.1f, stats)
        assertTrue(steps.max() < 4f, stats)
        assertTrue(acceleration < 1f, stats)
        assertEquals(1, transforms.size, stats)
        assertTrue(last in arrival until steps.size - 10, stats)
        assertTrue(steps[last] < 0.05f, stats)
        val agent = frames.last().points.getValue(MemoryGraphRenderTest.AGENT)
        val firstWithFiles = frames.first { it.points.size > frames.first().points.size }
        val root = firstWithFiles.points.getValue(MemoryGraphRenderTest.AGENT)
        val files = firstWithFiles.points.keys - frames.first().points.keys
        files.forEach { id ->
            val start = firstWithFiles.points.getValue(id)
            val end = frames.last().points.getValue(id)
            assertTrue(hypot(start.x - root.x, start.y - root.y) < 35f, "File should enter near its owner")
            assertTrue(hypot(end.x - agent.x, end.y - agent.y) > 150f, "File should reach the outer ring")
        }
        assertTrue(frames.last().settled, stats)
        if (frames[arrival - 1].settled) {
            val primary = frames.first().points.keys
            assertTrue(velocities.drop(arrival - 1).all { it.filterKeys(primary::contains).peak() < 0.5f }, stats)
        }
    }

    private companion object {
        const val DURING_BLOOM = 18
    }

    private class Sample(val viewport: MemoryGraphViewport, val points: Map<String, MemoryGraphPoint>, val settled: Boolean) {
        private val screen = points.mapValues { viewport.toScreen(it.value) }
        fun delta(previous: Sample) = screen.minusPoints(previous.screen)
    }
}

private fun Map<String, MemoryGraphPoint>.minusPoints(previous: Map<String, MemoryGraphPoint>) =
    mapValues { (id, p) ->
        val before = previous[id] ?: p
        MemoryGraphPoint(p.x - before.x, p.y - before.y)
    }

private fun Map<String, MemoryGraphPoint>.peak() = values.maxOf { hypot(it.x, it.y) }

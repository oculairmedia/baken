package ca.oculair.baken.ui.scroll

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(InternalComposeUiApi::class, ExperimentalTestApi::class)
class TouchpadScrollTest {
    @Test
    fun sharedListsKeepWheelPolicy() {
        val root = generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }
            .flatMap { listOf(it, it.resolve("sharedUI"), it.resolve("android-compose/sharedUI")) }
            .map { it.resolve("src/commonMain/kotlin/ca/oculair/baken/ui") }.first { it.isDirectory }
        val lazy = Regex("""\bLazy(Column|Row|VerticalGrid|HorizontalGrid)\s*\(""")
        val direct = Regex("""import androidx.compose.foundation.(vertical|horizontal)Scroll\b""")
        root.walkTopDown().filter { it.extension == "kt" && it.name != "ListFling.kt" }.forEach { file ->
            val text = file.readText()
            assertTrue(!direct.containsMatchIn(text), file.name)
            lazy.findAll(text).forEach { call ->
                val args = text.substring(call.range.last + 1).trimStart()
                assertTrue(args.startsWith("flingBehavior = rememberListFling()") || file.name == "LettaImageCarousel.kt", file.name)
            }
        }
    }

    @Test
    fun flickDecays() = checkBurst(2.75f, glide = true)

    @Test
    fun wholeStepsStop() = checkBurst(1f)

    @Test
    fun smallTailContinues() {
        val burst = WheelBurst()
        repeat(8) {
            val delta = if (it == 7) 0.01f else 0.75f
            burst.record(it * 16L, delta, false)
            burst.measure(delta * 20)
        }
        assertEquals(805.36f, burst.launchVelocity(0f, false), 0.1f)
    }

    @Test
    fun replayWindow() {
        val burst = WheelBurst()
        fun run(start: Long, batch: Int, delta: Float = 0.75f): Float {
            repeat(11) {
                burst.record(start + it / batch * batch * 10L, delta, false)
                burst.measure(delta * 20)
            }
            return burst.launchVelocity(127592f * delta, false)
        }
        assertEquals(1500f, run(0, 1))
        assertEquals(1500f, run(200, 2))
        burst.remaining = 800f
        assertEquals(1900f, run(400, 1))
        burst.remaining = 800f
        assertEquals(-1500f, run(600, 1, -0.75f))
        assertEquals(6000f, run(800, 1, 9.5f))
        burst.record(1000, 0.01f, false)
        assertEquals(0f, burst.launchVelocity(3000f, false))
        burst.interrupt(true)
        assertEquals(9000f, burst.launchVelocity(9000f, false))
    }

    @Test
    fun otherHostsStop() = checkBurst(0.75f, enabled = false)

    @Test
    fun clickInterrupts() = checkBurst(2.75f, click = true)

    @Test
    fun zoomAndReducedMotionStop() {
        val burst = WheelBurst()
        repeat(5) { burst.record(it * 10L, 0.5f, true) }
        assertEquals(0f, burst.launchVelocity(1000f, false))
        repeat(5) { burst.record(100 + it * 10L, 0.5f, false) }
        assertEquals(0f, burst.launchVelocity(1000f, true))
    }

    private fun checkBurst(
        delta: Float,
        enabled: Boolean = true,
        glide: Boolean = false,
        click: Boolean = false,
    ) = runDesktopComposeUiTest(width = 400, height = 400) {
        val state = LazyListState()
        setContent {
            TouchpadHost(enabled) {
                LazyColumn(state = state, flingBehavior = rememberListFling()) {
                    items(500) { Box(Modifier.size(100.dp)) }
                }
            }
        }
        waitForIdle()
        mainClock.autoAdvance = false
        val point = Offset(40f, 40f)
        repeat(8) {
            mainClock.advanceTimeByFrame()
            runOnUiThread {
                scene.sendPointerEvent(
                    PointerEventType.Scroll, point, scrollDelta = Offset(0f, delta),
                    type = PointerType.Mouse, timeMillis = mainClock.currentTime,
                )
            }
        }
        fun position() = state.firstVisibleItemIndex * 100 + state.firstVisibleItemScrollOffset
        if (glide) {
            // Linux sqrt(400) and Windows 400/20 both give 20 px/unit. The wheel
            // timeout varies; find the first frame beyond the eight input steps.
            val step = delta * 20f
            val input = 8 * step
            mainClock.advanceTimeUntil(2000) { position() > input + 1 }
            assertEquals(step, position() - input, step * 0.1f)
        } else {
            mainClock.advanceTimeBy(160)
            if (click) {
                val before = position()
                mainClock.advanceTimeUntil(2000) { position() > before }
            }
        }
        val start = position()
        assertTrue(start > 0)
        if (click) runOnUiThread { scene.sendPointerEvent(PointerEventType.Press, point) }
        mainClock.advanceTimeBy(96)
        val middle = position()
        mainClock.advanceTimeBy(96)
        val finish = position()
        if (glide) assertTrue(middle - start > finish - middle && finish > middle, "$start $middle $finish")
        else assertEquals(start, finish)
    }
}

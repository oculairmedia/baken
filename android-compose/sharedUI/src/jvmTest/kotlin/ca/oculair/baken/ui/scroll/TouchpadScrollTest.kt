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
    fun slowTailStops() = checkBurst(0.75f, end = 0.01f)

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
        end: Float = delta,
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
        repeat(8) { index ->
            mainClock.advanceTimeByFrame()
            runOnUiThread {
                scene.sendPointerEvent(
                    PointerEventType.Scroll, point, scrollDelta = Offset(0f, if (index == 7) end else delta),
                    type = PointerType.Mouse, timeMillis = mainClock.currentTime,
                )
            }
        }
        fun position() = state.firstVisibleItemIndex * 100 + state.firstVisibleItemScrollOffset
        mainClock.advanceTimeBy(160)
        if (glide || click) {
            // Wait for the first coast frame, not the wheel animation or its timeout.
            val before = position()
            mainClock.advanceTimeUntil(2000) { position() > before }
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

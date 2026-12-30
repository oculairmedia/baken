package ca.oculair.baken.ui.scroll

import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.size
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
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(InternalComposeUiApi::class, ExperimentalTestApi::class)
@RunWith(Parameterized::class)
class TouchpadScrollTest(private val run: Int) {
    companion object {
        @JvmStatic
        @Parameterized.Parameters
        fun runs() = (1..Integer.getInteger("touchpadRuns", 1)).toList()
    }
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
                val staticGrid = file.name == "HomePinnedGrid.kt" && args.contains("userScrollEnabled = false")
                assertTrue(staticGrid || file.name == "LettaImageCarousel.kt", file.name)
            }
        }
    }

    @Test
    fun flickDecays() = checkBurst(2.75f, glide = true)

    /** The end of a real swipe on a Wayland touchpad (2026-12-30): the stop arrives as a zero movement. */
    @Test
    fun liftedFingersStartTheGlide() {
        val burst = WheelBurst()
        listOf(0 to -0.69f, 6 to -1.08f, 16 to -1.27f, 20 to -1.53f, 33 to -1.63f, 35 to -1.53f, 41 to -1.82f, 52 to -1.68f)
            .forEach { (time, delta) ->
                burst.record(time.toLong(), delta, false)
                burst.measure(delta * 39.5f)
            }
        burst.record(69L, -0f, false)
        assertTrue(burst.lifted.isCompleted)
        assertTrue(burst.launchVelocity(-1f, false) < -5000f)
    }

    @Test
    fun stopSignalKeepsTheListGliding() = runDesktopComposeUiTest(width = 400, height = 400) {
        val state = LazyListState(50)
        setContent { TouchpadHost(true) { WheelColumn(state = state) { items(500) { Box(Modifier.size(100.dp)) } } } }
        waitForIdle()
        mainClock.autoAdvance = false
        for (delta in List(8) { 2.75f } + 0f) {
            mainClock.advanceTimeByFrame()
            runOnUiThread {
                scene.sendPointerEvent(
                    PointerEventType.Scroll, Offset(40f, 40f), scrollDelta = Offset(0f, delta),
                    type = PointerType.Mouse, timeMillis = mainClock.currentTime,
                )
            }
        }
        fun position() = state.firstVisibleItemIndex * 100 + state.firstVisibleItemScrollOffset
        mainClock.advanceTimeByFrame()
        val lifted = position()
        mainClock.advanceTimeBy(200)
        assertTrue(position() > lifted + 100, "stopped at $lifted")
    }

    /** A real swipe of 2026-12-30: one of its movements is exactly -2.0 and used to end it as a mouse notch. */
    @Test
    fun wholeNumberInsideASwipeKeepsTheGlide() {
        val burst = WheelBurst()
        listOf(0 to -1.34f, 10 to -1.61f, 16 to -1.65f, 30 to -2.0f, 30 to -2.1f).forEach { (time, delta) ->
            burst.record(time.toLong(), delta, false)
            burst.measure(delta * 39.6f)
        }
        burst.record(47L, -0f, false)
        assertTrue(burst.launchVelocity(-1f, false) < -5000f)
    }

    /** The fastest swipes recorded on 2026-12-30 moved at about 11,500 px/s; the glide has to start as fast. */
    @Test
    fun fastSwipeKeepsItsSpeed() {
        val burst = WheelBurst()
        repeat(9) {
            burst.record(it * 8L, 2.3f, false)
            burst.measure(2.3f * 40f)
        }
        burst.record(72L, 0f, false)
        assertEquals(11_500f, burst.launchVelocity(1f, false), 50f)
    }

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
        assertEquals(16_000f, run(800, 1, 29.5f))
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

    @Test
    fun smallTailRealList() = checkBurst(0.75f, glide = true, end = 0.01f)

    @Test
    fun reverseDuringHandoff() = checkBurst(0.75f, replacement = -0.75f)

    @Test
    fun negativeTail() = checkBurst(-0.75f, glide = true, end = -0.01f)

    @Test
    fun slowScrollPreservesDistance() {
        for (direction in listOf(-1, 1)) {
            for (prefix in listOf(0, 3)) {
                val baseline = slowDistance(direction, prefix, false)
                val hosted = slowDistance(direction, prefix, true)
                println("direction=$direction prefix=$prefix baseline=$baseline hosted=$hosted")
                assertTrue(hosted >= baseline)
            }
            assertEquals(100, slowDistance(direction, 0, true, 0.05f))
        }
    }

    private fun slowDistance(direction: Int, prefix: Int, enabled: Boolean, step: Float = 0.01f): Int {
        var distance = 0
        runDesktopComposeUiTest(width = 400, height = 400) {
            val state = LazyListState(50)
            setContent {
                TouchpadHost(enabled) {
                    WheelColumn(state = state) {
                        items(500) { Box(Modifier.size(100.dp)) }
                    }
                }
            }
            waitForIdle()
            mainClock.autoAdvance = false
            repeat(prefix + 100) { index ->
                mainClock.advanceTimeByFrame()
                runOnUiThread {
                    scene.sendPointerEvent(
                        PointerEventType.Scroll, Offset(40f, 40f),
                        scrollDelta = Offset(0f, direction * (if (index < prefix) 0.75f else step)),
                        type = PointerType.Mouse, timeMillis = mainClock.currentTime,
                    )
                }
            }
            fun position() = direction * ((state.firstVisibleItemIndex - 50) * 100 + state.firstVisibleItemScrollOffset)
            mainClock.advanceTimeBy(160)
            distance = position()
            mainClock.advanceTimeBy(1200)
            assertEquals(distance, position())
        }
        return distance
    }

    @Test
    fun resumeDuringHandoff() = checkBurst(0.75f, replacement = 0.25f)

    @Test
    fun stationaryTail() {
        val wheel = WheelBurst()
        repeat(18) {
            val delta = if (it < 7) 0.75f else 0.01f
            wheel.record(it * 10L, delta, false)
            wheel.measure(delta * 20)
        }
        assertEquals(0f, wheel.launchVelocity(1f, false))
    }

    @Test
    fun nestedWheel() = runDesktopComposeUiTest(width = 400, height = 400) {
        val outer = LazyListState()
        val inner = ScrollState(0)
        val wide = ScrollState(0)
        val sources = mutableSetOf<NestedScrollSource>()
        val observer = object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                sources.add(source)
                return Offset.Zero
            }
        }
        setContent {
            TouchpadHost(true) {
                WheelColumn(Modifier.nestedScroll(observer), outer) {
                    item {
                        Box(Modifier.size(400.dp).verticalScroll(inner).horizontalScroll(wide)) {
                            Box(Modifier.size(500.dp))
                        }
                    }
                    items(20) { Box(Modifier.size(400.dp)) }
                }
            }
        }
        waitForIdle()
        mainClock.autoAdvance = false
        fun send(delta: Offset) {
            mainClock.advanceTimeByFrame()
            runOnUiThread {
                scene.sendPointerEvent(
                    PointerEventType.Scroll, Offset(40f, 40f), scrollDelta = delta,
                    type = PointerType.Mouse, timeMillis = mainClock.currentTime,
                )
            }
        }
        send(Offset(0.75f, 0f))
        assertTrue(wide.value > 0)
        send(Offset(0f, 0.75f))
        assertTrue(inner.value > 0)
        assertEquals(0, outer.firstVisibleItemScrollOffset)
        repeat(10) { send(Offset(0f, 0.75f)) }
        assertEquals(inner.maxValue, inner.value)
        assertTrue(outer.firstVisibleItemScrollOffset > 0)
        mainClock.advanceTimeBy(96)
        assertTrue(sources.containsAll(listOf(NestedScrollSource.UserInput, NestedScrollSource.SideEffect)))
    }

    @Test
    fun wheelOwnership() = runDesktopComposeUiTest(width = 400, height = 400) {
        val state = LazyListState(50)
        lateinit var scope: CoroutineScope
        setContent {
            scope = rememberCoroutineScope()
            TouchpadHost(true) {
                WheelColumn(state = state) { items(500) { Box(Modifier.size(100.dp)) } }
            }
        }
        waitForIdle()
        mainClock.autoAdvance = false
        val animation = runOnUiThread { scope.launch { state.animateScrollToItem(10) } }
        repeat(6) {
            mainClock.advanceTimeByFrame()
            runOnUiThread {
                scene.sendPointerEvent(
                    PointerEventType.Scroll, Offset(40f, 40f), scrollDelta = Offset(0f, 0.75f),
                    type = PointerType.Mouse, timeMillis = mainClock.currentTime,
                )
            }
        }
        assertTrue(animation.isCancelled)
        assertTrue(state.isScrollInProgress)
        mainClock.advanceTimeBy(96)
        assertTrue(state.isScrollInProgress)
        runOnUiThread { scope.launch { state.scrollToItem(15) } }
        mainClock.advanceTimeBy(160)
        assertEquals(15, state.firstVisibleItemIndex)
        assertEquals(0, state.firstVisibleItemScrollOffset)
    }

    @Test
    fun dragTakesGlide() = runDesktopComposeUiTest(width = 400, height = 400) {
        val state = LazyListState(50)
        lateinit var scope: CoroutineScope
        setContent {
            scope = rememberCoroutineScope()
            TouchpadHost(true) {
                WheelColumn(state = state) { items(500) { Box(Modifier.size(100.dp)) } }
            }
        }
        waitForIdle()
        mainClock.autoAdvance = false
        repeat(6) {
            mainClock.advanceTimeByFrame()
            runOnUiThread {
                scene.sendPointerEvent(
                    PointerEventType.Scroll, Offset(40f, 40f), scrollDelta = Offset(0f, 0.75f),
                    type = PointerType.Mouse, timeMillis = mainClock.currentTime,
                )
            }
        }
        mainClock.advanceTimeBy(64)
        assertTrue(state.isScrollInProgress)
        var landed = -1
        fun position() = state.firstVisibleItemIndex * 100 + state.firstVisibleItemScrollOffset
        runOnUiThread {
            scope.launch {
                state.scroll(MutatePriority.UserInput) {
                    scrollBy(-24f)
                    landed = position()
                    kotlinx.coroutines.delay(80)
                }
            }
        }
        mainClock.advanceTimeBy(192)
        assertEquals(landed, position())
    }

    private fun checkBurst(
        delta: Float,
        enabled: Boolean = true,
        glide: Boolean = false,
        click: Boolean = false,
        end: Float = delta,
        replacement: Float? = null,
    ) = runDesktopComposeUiTest(width = 400, height = 400) {
        val state = LazyListState(50)
        var started = System.nanoTime()
        setContent {
            TouchpadHost(enabled) {
                WheelColumn(state = state) {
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
                started = System.nanoTime()
                scene.sendPointerEvent(
                    PointerEventType.Scroll, point, scrollDelta = Offset(0f, if (index == 7) end else delta),
                    type = PointerType.Mouse, timeMillis = mainClock.currentTime,
                )
            }
        }
        val sign = if (delta < 0) -1 else 1
        fun position() = sign * ((state.firstVisibleItemIndex - 50) * 100 + state.firstVisibleItemScrollOffset)
        mainClock.advanceTimeByFrame()
        val input = position()
        if (replacement != null) runOnUiThread {
            scene.sendPointerEvent(
                PointerEventType.Scroll, point, scrollDelta = Offset(0f, replacement),
                type = PointerType.Mouse, timeMillis = mainClock.currentTime,
            )
        }
        mainClock.advanceTimeByFrame()
        if (!enabled || delta % 1f == 0f) mainClock.advanceTimeBy(128)
        val start = position()
        println("run=$run input=$input start=$start wallNs=${System.nanoTime() - started}")
        if (replacement != null) {
            assertEquals(20f * replacement, (start - input).toFloat(), 1f)
            return@runDesktopComposeUiTest
        }
        if (glide || click) {
            val step = sign * (6 * delta + end) * 20f / 7
            assertEquals(step, (start - input).toFloat(), step * 0.1f)
        }
        assertTrue(start > 0)
        if (click) runOnUiThread { scene.sendPointerEvent(PointerEventType.Press, point) }
        mainClock.advanceTimeBy(96)
        val middle = position()
        mainClock.advanceTimeBy(96)
        val finish = position()
        println("sign=$sign positions=$start,$middle,$finish")
        if (glide) assertTrue(middle - start > finish - middle && finish > middle, "$start $middle $finish")
        else assertEquals(start, finish)
    }
}

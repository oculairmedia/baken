package ca.oculair.baken.ui.scroll

import androidx.compose.foundation.gestures.FlingBehavior
import androidx.compose.foundation.gestures.ScrollScope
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
import kotlinx.coroutines.currentCoroutineContext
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

    @Test
    fun smallTailRealList() = checkBurst(0.75f, glide = true, end = 0.01f)

    @Test
    fun zeroVelocityDown() = checkBurst(0.75f, glide = true, end = 0.01f, zero = true)

    @Test
    fun zeroVelocityUp() = checkBurst(-0.75f, glide = true, end = -0.01f, zero = true)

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
                    LazyColumn(state = state, flingBehavior = rememberListFling()) {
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

    private class Probe(
        val delegate: FlingBehavior,
        val zero: Boolean,
        val frame: () -> Long,
        val clock: () -> String,
    ) : FlingBehavior {
        override suspend fun ScrollScope.performFling(initialVelocity: Float): Float {
            println("Compose velocity=$initialVelocity forceZero=$zero ${clock()}")
            val dispatcher = currentCoroutineContext()[kotlin.coroutines.ContinuationInterceptor]
            println("dispatcher=$dispatcher thread=${Thread.currentThread().name}")
            val source = this
            val callbackFrame = frame()
            val scope = object : ScrollScope {
                var first = true
                override fun scrollBy(pixels: Float): Float {
                    if (first) {
                        println("coast step=$pixels ${clock()}")
                        assertTrue(frame() - callbackFrame <= 32, "More than two frames after Foundation released the wheel")
                    }
                    first = false
                    return source.scrollBy(pixels)
                }
            }
            return with(delegate) { scope.performFling(if (zero) 0f else initialVelocity) }
        }
    }

    private fun checkBurst(
        delta: Float,
        enabled: Boolean = true,
        glide: Boolean = false,
        click: Boolean = false,
        end: Float = delta,
        zero: Boolean = false,
    ) = runDesktopComposeUiTest(width = 400, height = 400) {
        val state = LazyListState(50)
        var started = System.nanoTime()
        setContent {
            TouchpadHost(enabled) {
                val wheel = LocalWheel.current
                val probe = Probe(rememberListFling(), zero, { mainClock.currentTime }) {
                    "run=$run version=${wheel?.version} frame=${mainClock.currentTime} elapsed=${System.nanoTime() - started}"
                }
                LazyColumn(state = state, flingBehavior = probe) {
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
        if (glide) {
            // Linux sqrt(400) and Windows 400/20 both give 20 px/unit. The wheel
            // timeout varies; find the first frame beyond the eight input steps.
            val step = sign * (6 * delta + end) * 20f / 7
            val input = sign * (7 * delta + end) * 20f
            val deadline = System.nanoTime() + 2_000_000_000L
            val lastEvent = mainClock.currentTime
            // In stress runs replay the former tight virtual-clock loop before yielding to desktop dispatch.
            if (zero && run > 1) {
                val until = mainClock.currentTime + 2000
                while (mainClock.currentTime < until && position() <= input + 1) mainClock.advanceTimeByFrame()
                println("tight run=$run frame=${mainClock.currentTime} elapsed=${System.nanoTime() - started} pos=${position()}")
            }
            waitUntil(timeoutMillis = (deadline - System.nanoTime()) / 1_000_000L) {
                if (position() <= input + 1) mainClock.advanceTimeByFrame()
                position() > input + 1
            }
            assertEquals(step, position() - input, maxOf(2f, step * 0.1f))
            println("last=$lastEvent first=${mainClock.currentTime} wallNs=${System.nanoTime() - started}")
        } else {
            mainClock.advanceTimeBy(160)
            if (click) {
                val before = position()
                waitUntil(timeoutMillis = 2000) {
                    mainClock.advanceTimeByFrame()
                    position() > before
                }
            }
        }
        val start = position()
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

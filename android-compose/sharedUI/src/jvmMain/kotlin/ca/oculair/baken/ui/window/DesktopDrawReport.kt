package ca.oculair.baken.ui.window

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import ca.oculair.baken.ui.theme.tokens.countDraw
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.delay

private val reportFile = System.getProperty("baken.drawReport")?.let(::File)

/** Process-wide passive counts. Never request a frame just to measure the window. */
@Composable
internal fun reportActivity(visible: Boolean, minimized: Boolean, focused: Boolean) {
    val report = reportFile ?: return
    val counts = DrawCounts
    LaunchedEffect(visible, minimized, focused) {
        val state = "visible=$visible minimized=$minimized focused=$focused"
        report.appendText("focus $state\n")
        counts.read()
        while (true) {
            val start = TimeSource.Monotonic.markNow()
            delay(1.seconds)
            val sample = counts.read()
            val fps = (sample["root"] ?: 0L) / (start.elapsedNow() / 1.seconds)
            report.appendText("$state rootDrawsPerSecond=$fps $sample\n")
        }
    }
}

private object DrawCounts {
    private val totals = ConcurrentHashMap<String, AtomicLong>()

    init {
        countDraw = { tag -> totals.computeIfAbsent(tag) { AtomicLong() }.incrementAndGet() }
    }

    fun read(): Map<String, Long> = totals.mapValues { it.value.getAndSet(0L) }
}

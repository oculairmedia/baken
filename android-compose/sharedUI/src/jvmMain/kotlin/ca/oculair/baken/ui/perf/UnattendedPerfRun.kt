package ca.oculair.baken.ui.perf

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import java.util.concurrent.atomic.AtomicLong
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import ca.oculair.baken.data.chat.runtime.ChatConversationSummary
import ca.oculair.baken.data.model.UiMessage
import ca.oculair.baken.data.shell.ShellDestination
import ca.oculair.baken.data.shell.ShellRouteWalk
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The desktop perf harness's in-app half, off unless the launch sets [PROPERTY] to a report path
 * (scripts/desktop/native-perf.py sets it and reads the report). It drives one scripted session
 * through the real shell and appends a line per milestone, so the driver can sample the process's
 * memory at the right moments from outside:
 *
 * - `first-frame <epoch ms>` once the shell draws;
 * - `settled` after startup's loads, then `frames home …` over the idle Home page (each measured
 *   phase opens with `begin <phase>`, so the driver can time the process's CPU over it);
 * - `frames chat-scroll …` while a long synthetic transcript scrolls up and back down;
 * - `frames canvas-open …` from opening the canvas page until it settles;
 * - `frames route-walk …` over every shell page in turn;
 * - `session-done`, `heap …` lines, `gc-done` after a collection, then `done` and the app quits.
 *
 * A step that cannot run writes `fail <reason>` and the session ends there.
 *
 * One instance per window, owned by its composition ([fromSystemProperty] under `remember`), so the
 * timeline it watches lives and dies with that window rather than with the process.
 */
class UnattendedPerfRun(private val report: Path?, readProperty: (String) -> String? = System::getProperty) {
    private val diagnostic = report != null && readProperty(DRAW_PROPERTY) == "true"
    internal val drawCount: Long get() = draws.get()
    private val draws = AtomicLong()
    val drawProbe: Modifier = if (!diagnostic) Modifier else Modifier.drawWithContent {
        drawContent()
        draws.incrementAndGet()
    }

    private val timeline = MutableStateFlow<LazyListState?>(null)

    /** For LocalTimelineListProbe: null (and nothing composed differently) unless a perf run asked. */
    val timelineProbe: ((LazyListState) -> Unit)? = if (report == null) null else { state -> timeline.value = state }

    val disabledDrawCandidates = if (diagnostic) {
        readProperty("letta.desktop.perfDrawOff").orEmpty().split(',').map(String::trim).filter(String::isNotEmpty).toSet()
    } else emptySet()

    private suspend fun runDrawPhases(output: PerfReport, targets: PerfTargets) {
        val session = PerfSession(output, targets, timeline)
        val list = session.openTranscript() ?: return session.finish("fail the perf transcript did not appear")
        measureDraws(output, "idle-still") { delay(5.seconds) }
        targets.setWorking()
        delay(1.seconds)
        measureDraws(output, "working-still") { delay(5.seconds) }
        measureDraws(output, "working-scroll") { session.scrollThrough(list) }
        session.finish("done")
    }

    private suspend fun measureDraws(output: PerfReport, name: String, action: suspend () -> Unit) {
        output.line("draw-begin $name")
        val start = System.nanoTime()
        val count = draws.get()
        action()
        output.line("draw-end $name ${draws.get() - count} ${System.nanoTime() - start}")
    }

    /** Runs the session when a perf run asked; returns at once otherwise. Call from the window's composition. */
    suspend fun runIfRequested(targets: PerfTargets) {
        val path = report ?: return
        val output = PerfReport(path)
        if (diagnostic) runDrawPhases(output, targets) else PerfSession(output, targets, timeline).run()
    }

    companion object {
        const val DRAW_PROPERTY = "letta.desktop.perfDraw"
        const val PROPERTY: String = "letta.desktop.perfReport"

        /** The run [PROPERTY] asks for, or an inert one when the launch did not set it. */
        fun fromSystemProperty(): UnattendedPerfRun =
            UnattendedPerfRun(System.getProperty(PROPERTY)?.trim()?.takeIf(String::isNotEmpty)?.let(Path::of))
    }
}

/** What the session drives, as verbs, so this package needs nothing from the shell's own packages. */
class PerfTargets(
    val presentTranscript: (ChatConversationSummary, List<UiMessage>) -> Unit,
    val navigate: (ShellDestination) -> Unit,
    val exit: () -> Unit,
    val setWorking: () -> Unit,
)

private class PerfSession(
    private val report: PerfReport,
    private val targets: PerfTargets,
    private val timeline: MutableStateFlow<LazyListState?>,
) {
    suspend fun run() {
        withFrameNanos { }
        report.line("first-frame ${System.currentTimeMillis()}")
        delay(SETTLE)
        report.heap("start")
        report.line("settled")
        phase("home") { delay(IDLE) }

        val list = openTranscript() ?: return finish("fail the chat timeline never showed the perf transcript")
        phase("chat-scroll") { scrollThrough(list) }
        phase("canvas-open") { targets.navigate(ShellDestination.Canvas()); delay(CANVAS) }
        phase("route-walk") { ShellRouteWalk.destinations().forEach { targets.navigate(it); delay(WALK_DWELL) } }
        report.heap("session")
        report.line("session-done")
        delay(SAMPLE_HOLD)
        @Suppress("ExplicitGarbageCollectionCall") // Separates what the session retains from its garbage.
        System.gc()
        report.heap("after-gc")
        report.line("gc-done")
        delay(SAMPLE_HOLD)
        finish("done")
    }

    /** `begin <name>`, then [block] under the frame recorder, then its `frames <name> …` line. */
    private suspend fun phase(name: String, block: suspend () -> Unit) {
        report.line("begin $name")
        report.line(recordFrames(block).reportLine(name))
    }

    fun finish(last: String) {
        report.line(last)
        targets.exit()
    }

    /** Shows the transcript in the chat page and waits for its list to hold most of the rows. */
    suspend fun openTranscript(): LazyListState? {
        val messages = PerfTranscript.messages(TURNS)
        targets.presentTranscript(PerfTranscript.summary(messages), messages)
        targets.navigate(ShellDestination.Chat(PerfTranscript.AGENT_ID, PerfTranscript.CONVERSATION_ID))
        val list = withTimeoutOrNull(OPEN_TIMEOUT) {
            @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
            timeline.flatMapLatest { state ->
                if (state == null) flowOf(null) else snapshotFlow { state.takeIf { it.layoutInfo.totalItemsCount >= MIN_ROWS } }
            }.first { it != null }
        } ?: return null
        delay(SETTLE_CHAT)
        return list
    }

    /** Scrolls toward the oldest row in strokes, then back to the newest, at a steady wheel-like pace. */
    suspend fun scrollThrough(list: LazyListState) {
        repeat(STROKES) { if (list.canScrollForward) list.animateScrollBy(STROKE_PX, STROKE) }
        repeat(STROKES) { if (list.canScrollBackward) list.animateScrollBy(-STROKE_PX, STROKE) }
    }

    private companion object {
        val SETTLE = 8.seconds
        val IDLE = 3.seconds
        val SETTLE_CHAT = 1.seconds
        val OPEN_TIMEOUT = 20.seconds
        val CANVAS = 4.seconds
        val WALK_DWELL = 1500.milliseconds
        val SAMPLE_HOLD = 3.seconds
        const val TURNS = 150
        const val MIN_ROWS = 100
        const val STROKES = 24
        const val STROKE_PX = 900f
        val STROKE = tween<Float>(durationMillis = 300, easing = LinearEasing)
    }
}

/** Frame gaps while [block] runs, from a recorder that waits on every frame the window's clock sends. */
internal suspend fun recordFrames(block: suspend () -> Unit): FrameIntervalStats = coroutineScope {
    val gaps = ArrayList<Long>(GAP_CAPACITY)
    val recorder = launch {
        var last = -1L
        while (isActive) {
            withFrameNanos { now ->
                if (last >= 0) gaps += now - last
                last = now
            }
        }
    }
    try {
        block()
    } finally {
        recorder.cancelAndJoin()
    }
    FrameIntervalStats.of(gaps.toLongArray())
}

private const val GAP_CAPACITY = 4096

/** The report file, one line per milestone, each written through so a killed run keeps what it had. */
private class PerfReport(private val path: Path) {
    init {
        path.parent?.let(Files::createDirectories)
        Files.writeString(path, "")
    }

    fun line(text: String) {
        Files.writeString(path, text + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND)
    }

    fun heap(label: String) {
        val runtime = Runtime.getRuntime()
        val committed = runtime.totalMemory()
        line("heap $label used=${(committed - runtime.freeMemory()) / MB} committed=${committed / MB} max=${runtime.maxMemory() / MB}")
    }

    private companion object {
        const val MB = 1024L * 1024L
    }
}

@file:OptIn(ExperimentalTestApi::class)

package com.letta.mobile.ui.text

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.TextToolbar
import androidx.compose.ui.platform.TextToolbarStatus
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.float
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.checkAll
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.fail

/**
 * A finger dragging a touch selection must not make it flicker: once the finger holds still the
 * selection, its handles and the selection bar settle, and the bar does not blink while it moves.
 * Gestures are generated, so a path that sets off a loop is found and shrunk to a small one.
 */
class TouchSelectionFlickerPropertyTest {

    @Test
    fun aHeldFingerLeavesTheSelectionStill() = runBlocking<Unit> {
        checkGestures(emulatedMouse = false)
    }

    private suspend fun checkGestures(emulatedMouse: Boolean) {
        checkAll(
            PropTestConfig(iterations = ITERATIONS, seed = SEED),
            Arb.list(Arb.float(-60f, 60f), 1..6),
            Arb.int(1, 3),
        ) { steps, scaleIndex ->
            val scale = scaleIndex.toFloat()
            val trace = runGesture(scale, steps, emulatedMouse)
            val where = "scale=$scale steps=$steps emulatedMouse=$emulatedMouse"
            if (trace.events.none { it.startsWith("handles[") && !it.startsWith("handles[]") }) {
                fail("$where: the long press never made a selection, so nothing was tested")
            }
            trace.settledWindows.forEach { window ->
                val distinct = window.distinct()
                if (distinct.size > 1) {
                    fail("$where: with the finger still, the selection kept changing over ${window.size} frames: ${distinct.take(4)}")
                }
            }
            // Within one move in one direction the selection only grows or shrinks; a return to a
            // state it just left is a flip, not the finger reversing.
            trace.moves.flatMap { it.windowed(3) }.firstOrNull { (a, b, c) -> a == c && a != b }?.let { (a, b) ->
                fail("$where: the selection flipped between two states and back: $a  /  $b")
            }
            if (trace.toolbarFlips > MAX_TOOLBAR_FLIPS) {
                fail("$where: the selection bar flipped ${trace.toolbarFlips} times in one gesture: ${trace.calls.takeLast(12)}")
            }
        }
    }

    private class Trace(
        val settledWindows: List<List<String>>,
        val events: List<String>,
        val moves: List<List<String>>,
        val toolbarFlips: Int,
        val calls: List<String>,
    )

    /**
     * Long-presses a word, then drags by each of [steps] (dp along x) in small moves and holds still
     * after each. With [emulatedMouse], every touch event is followed by a mouse event at the same spot.
     */
    private fun runGesture(scale: Float, steps: List<Float>, emulatedMouse: Boolean): Trace {
        lateinit var result: Trace
        runComposeUiTest {
            val toolbar = RecordingToolbar(TouchTextToolbar())
            setContent {
                MaterialTheme {
                    CompositionLocalProvider(
                        LocalSelectionHandleScale provides scale,
                        LocalTextToolbar provides toolbar,
                    ) {
                        Box(Modifier.size(600.dp, 300.dp).padding(24.dp)) {
                            LettaSelectionContainer(Modifier.testTag(TEXT)) {
                                Text(SAMPLE)
                            }
                        }
                    }
                }
            }
            mainClock.autoAdvance = false
            val node = onNodeWithTag(TEXT)
            val start = Offset(80f, 20f)
            var finger = start
            val events = mutableListOf<String>()
            fun record() {
                mainClock.advanceTimeByFrame()
                events += selectionState(toolbar)
            }
            node.performTouchInput { down(start) }
            if (emulatedMouse) node.performMouseInput { moveTo(start); press() }
            mainClock.advanceTimeBy(LONG_PRESS_MILLIS)
            record()
            val windows = mutableListOf<List<String>>()
            val moves = mutableListOf<List<String>>()
            for (dx in steps) {
                val moveStart = events.size
                val from = finger
                finger = Offset((finger.x + dx * density.density).coerceIn(0f, 500f * density.density), finger.y)
                for (part in 1..MOVES_PER_STEP) {
                    val target = from + (finger - from) * (part / MOVES_PER_STEP.toFloat())
                    node.performTouchInput { moveTo(target) }
                    record()
                    if (emulatedMouse) {
                        node.performMouseInput { moveTo(target) }
                        record()
                    }
                }
                moves += events.subList(moveStart, events.size).toList()
                // Let the drag's own frames land, then watch a held finger.
                repeat(SETTLE_FRAMES) { mainClock.advanceTimeByFrame() }
                windows += List(WATCH_FRAMES) {
                    mainClock.advanceTimeByFrame()
                    selectionState(toolbar)
                }
            }
            node.performTouchInput { up() }
            if (emulatedMouse) node.performMouseInput { release() }
            repeat(SETTLE_FRAMES) { mainClock.advanceTimeByFrame() }
            result = Trace(windows, events, moves, toolbar.flips, toolbar.calls)
        }
        return result
    }

    /** What a person sees of the selection this frame: the handles' semantics and the bar. */
    private fun ComposeUiTest.selectionState(toolbar: RecordingToolbar): String {
        val handles = onAllHandleNodes().joinToString("|") { node ->
            node.config.joinToString(",") { (key, value) -> "${key.name}=$value" } + "@" + node.boundsInRoot
        }
        return "handles[$handles] bar=${toolbar.inner.shown}"
    }

    /** Handles are drawn in popups, each its own root, so every root is searched. */
    private fun ComposeUiTest.onAllHandleNodes(): List<SemanticsNode> =
        onAllNodes(androidx.compose.ui.test.isRoot(), useUnmergedTree = true).fetchSemanticsNodes().flatMap { root ->
            buildList { collect(root) { node -> node.config.any { (key, _) -> key.name == "SelectionHandleInfo" } } }
        }

    private fun MutableList<SemanticsNode>.collect(node: SemanticsNode, match: (SemanticsNode) -> Boolean) {
        if (match(node)) add(node)
        node.children.forEach { collect(it, match) }
    }

    /** Passes calls through to [inner] and counts each time the bar goes from shown to hidden or back. */
    private class RecordingToolbar(val inner: TouchTextToolbar) : TextToolbar {
        val calls = mutableListOf<String>()
        var flips = 0
            private set
        private var last = TextToolbarStatus.Hidden

        override val status: TextToolbarStatus get() = inner.status

        override fun showMenu(
            rect: Rect,
            onCopyRequested: (() -> Unit)?,
            onPasteRequested: (() -> Unit)?,
            onCutRequested: (() -> Unit)?,
            onSelectAllRequested: (() -> Unit)?,
        ) {
            calls += "show $rect"
            inner.showMenu(rect, onCopyRequested, onPasteRequested, onCutRequested, onSelectAllRequested)
            note()
        }

        override fun hide() {
            calls += "hide"
            inner.hide()
            note()
        }

        private fun note() {
            if (inner.status != last) flips++
            last = inner.status
        }
    }

    private companion object {
        const val TEXT = "selectable"
        const val SAMPLE = "Touch selection should hold still while a finger rests on a handle, " +
            "and the bar over it should not blink while the selection grows across these words."
        const val ITERATIONS = 40
        const val SEED = 7_340_211L
        const val LONG_PRESS_MILLIS = 700L
        const val SETTLE_FRAMES = 6
        const val WATCH_FRAMES = 8
        const val MOVES_PER_STEP = 4
        const val MAX_TOOLBAR_FLIPS = 4
    }
}

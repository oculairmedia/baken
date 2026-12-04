@file:OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class, InternalComposeUiApi::class)

package com.letta.mobile.ui.chat.surface.timeline

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.scene.ComposeScenePointer
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import com.letta.mobile.data.model.UiMessage
import com.letta.mobile.ui.chat.render.ChatUiState
import com.letta.mobile.ui.chat.render.ConversationState
import com.letta.mobile.ui.chat.session.ChatActions
import com.letta.mobile.ui.chat.session.ChatSurfaceCapabilities
import com.letta.mobile.ui.chat.session.ChatSurfaceHost
import com.letta.mobile.ui.chat.surface.ChatSurfaceAppearance
import com.letta.mobile.ui.chat.surface.RecordingChatActions
import com.letta.mobile.ui.input.consumeTouchEcho
import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.bind
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.float
import io.kotest.property.arbitrary.list
import io.kotest.property.checkAll
import kotlinx.collections.immutable.toPersistentList
import kotlinx.coroutines.runBlocking
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.fail

/**
 * One finger dragging the chat only scrolls it, at every window state: never a pinch, never a
 * text-scale change. The desktop host sends a window's contacts as one event, each typed by its
 * device, and on Windows a finger can come with a mouse-typed contact beside it: a second pressed
 * pointer that trails the finger or sits off it once a maximized or full-screen window shifts and
 * scales the two differently. Counted as a finger, it turned a scroll into a pinch-zoom, and
 * a mouse press on a row under it took over the drag.
 * Gestures, window bounds and the echo's offset, scale and lag are generated; events go into the
 * scene the way the host sends them.
 */
class TimelineOneFingerScrollPropertyTest {

    /** A window's client size in pixels and its display scale. */
    private data class WindowBounds(val name: String, val widthPx: Int, val heightPx: Int, val scale: Float)

    /** How Windows' emulated mouse echoes the finger: scaled and shifted from it, maybe one move behind. */
    private data class Echo(val present: Boolean, val scale: Float, val inset: Offset, val lags: Boolean)

    private data class Gesture(val window: WindowBounds, val echo: Echo, val steps: List<Offset>)

    private val windows = listOf(
        WindowBounds("compact", widthPx = 360, heightPx = 760, scale = 1f),
        WindowBounds("floating", widthPx = 1280, heightPx = 800, scale = 1f),
        WindowBounds("floating-125", widthPx = 1600, heightPx = 1000, scale = 1.25f),
        WindowBounds("maximized", widthPx = 1920, heightPx = 1032, scale = 1f),
        WindowBounds("maximized-150", widthPx = 1920, heightPx = 1032, scale = 1.5f),
        WindowBounds("fullscreen", widthPx = 1920, heightPx = 1080, scale = 1f),
        WindowBounds("fullscreen-200", widthPx = 2560, heightPx = 1440, scale = 2f),
    )

    private val echoes = Arb.bind(
        Arb.boolean(),
        Arb.element(1f, 0.8f, 1.25f, 1.5f),
        Arb.float(0f, 12f),
        Arb.float(0f, 40f),
        Arb.boolean(),
    ) { present, scale, insetX, insetY, lags -> Echo(present, scale, Offset(insetX, insetY), lags) }

    /** Each step is a drag in dp: mostly down the screen (towards older messages), a little sideways. */
    private val steps = Arb.list(Arb.bind(Arb.float(-16f, 16f), Arb.float(24f, 140f)) { dx, dy -> Offset(dx, dy) }, 1..5)

    private val gestures = Arb.bind(Arb.element(windows), echoes, steps) { window, echo, steps -> Gesture(window, echo, steps) }

    @Test
    fun oneFingerOnlyScrollsTheChat() = runBlocking<Unit> {
        checkAll(PropTestConfig(iterations = ITERATIONS, seed = SEED), gestures) { gesture ->
            val outcome = run(gesture)
            val where = "$gesture"
            outcome.zoomFrame?.let { fail("$where: a one-finger drag began a pinch ($it)") }
            if (outcome.fontScaleCommits.isNotEmpty()) fail("$where: a one-finger drag set the text scale to ${outcome.fontScaleCommits}")
            if (abs(outcome.scrolledPx) < MIN_SCROLL_PX) fail("$where: the drag did not scroll the chat (moved ${outcome.scrolledPx}px)")
        }
    }

    private class Outcome(val zoomFrame: String?, val fontScaleCommits: List<Float>, val scrolledPx: Float)

    private fun run(gesture: Gesture): Outcome {
        val commits = mutableListOf<Float>()
        var appearance by mutableStateOf(ChatSurfaceAppearance())
        val actions = object : ChatActions by RecordingChatActions() {
            override fun setFontScale(scale: Float) {
                commits += scale
                appearance = appearance.copy(fontScale = scale)
            }
        }
        lateinit var outcome: Outcome
        val window = gesture.window
        runDesktopComposeUiTest(width = window.widthPx, height = window.heightPx) {
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(window.scale, 1f)) {
                    MaterialTheme {
                        // The desktop window's root, as DesktopJewelWindow composes it.
                        Box(Modifier.fillMaxSize().consumeTouchEcho()) {
                            ChatTimeline(
                                state = ChatUiState(
                                    conversationState = ConversationState.Ready("c1"),
                                    isLoadingMessages = false,
                                    messages = messages.toPersistentList(),
                                ),
                                pagedTimeline = null,
                                actions = actions,
                                capabilities = ChatSurfaceCapabilities.Default,
                                host = ChatSurfaceHost(),
                                appearance = appearance,
                            )
                        }
                    }
                }
            }
            waitForIdle()
            outcome = drag(gesture, commits)
        }
        return outcome
    }

    private fun DesktopComposeUiTest.drag(gesture: Gesture, commits: List<Float>): Outcome {
        val list = onNodeWithTag(ChatTimelineTags.LIST)
        val bounds = list.fetchSemanticsNode().boundsInRoot
        val restingWidth = bounds.width
        val startScroll = scrollPosition()
        val echo = gesture.echo
        /** Where the echo lands for [finger], or null when this gesture has no echo. */
        fun echoOf(finger: Offset): Offset? = if (!echo.present) null else Offset(
            (finger.x * echo.scale + echo.inset.x).coerceIn(bounds.left + 1f, bounds.right - 1f),
            (finger.y * echo.scale + echo.inset.y).coerceIn(bounds.top + 1f, bounds.bottom - 1f),
        )
        var clock = 0L
        /** One event carrying every contact, the finger and any echo, as the host sends them. */
        fun send(type: PointerEventType, finger: Offset, down: Boolean, mouse: Offset?) {
            clock += EVENT_MILLIS
            val pointers = listOfNotNull(
                ComposeScenePointer(FINGER, finger, down, PointerType.Touch),
                mouse?.let { ComposeScenePointer(ECHO, it, down, PointerType.Mouse) },
            )
            scene.sendPointerEvent(type, pointers, PointerButtons(isPrimaryPressed = down), timeMillis = clock)
        }
        var zoomFrame: String? = null
        fun check(label: String) {
            waitForIdle()
            if (zoomFrame == null) zoomFrame = zoomSeen(label, restingWidth)
        }

        var finger = Offset(bounds.left + bounds.width * 0.4f, bounds.top + bounds.height * 0.2f)
        send(PointerEventType.Press, finger, down = true, mouse = echoOf(finger))
        check("down")
        gesture.steps.forEachIndexed { index, step ->
            val from = finger
            val to = Offset(
                (from.x + step.x * gesture.window.scale).coerceIn(bounds.left + 1f, bounds.right - 1f),
                (from.y + step.y * gesture.window.scale).coerceIn(bounds.top + 1f, bounds.top + bounds.height * 0.95f),
            )
            var previous = from
            for (part in 1..MOVES_PER_STEP) {
                val target = from + (to - from) * (part / MOVES_PER_STEP.toFloat())
                send(PointerEventType.Move, target, down = true, mouse = echoOf(if (echo.lags) previous else target))
                check("step $index move $part")
                previous = target
            }
            finger = to
        }
        send(PointerEventType.Release, finger, down = false, mouse = echoOf(finger))
        check("up")
        return Outcome(zoomFrame, commits.toList(), scrollPosition() - startScroll)
    }

    /** What [label]'s frame shows of a zoom: the list off its [restingWidth] or the pinch read-out, else null. */
    private fun ComposeUiTest.zoomSeen(label: String, restingWidth: Float): String? {
        val pinching = onAllNodesWithTag(ChatTimelineTags.FONT_SCALE).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        val width = onNodeWithTag(ChatTimelineTags.LIST).fetchSemanticsNode().boundsInRoot.width
        val zoomed = pinching || abs(width - restingWidth) > 0.5f
        return if (zoomed) "$label: list width $width of $restingWidth, read-out shown=$pinching" else null
    }

    private fun ComposeUiTest.scrollPosition(): Float =
        onNodeWithTag(ChatTimelineTags.LIST).fetchSemanticsNode().config
            .getOrNull(SemanticsProperties.VerticalScrollAxisRange)?.value?.invoke()
            ?: fail("the chat list exposes no vertical scroll position")

    private companion object {
        const val ITERATIONS = 30
        const val SEED = 4_210_377L
        const val MOVES_PER_STEP = 4
        const val MIN_SCROLL_PX = 8f
        const val EVENT_MILLIS = 8L
        val FINGER = PointerId(1)
        val ECHO = PointerId(2)

        val messages = (0 until 60).map { i ->
            UiMessage(
                id = "m$i",
                role = if (i % 2 == 0) "user" else "assistant",
                content = "message $i: a line long enough to wrap on a narrow window and give the chat some height",
                timestamp = "2026-09-12T12:%02d:00Z".format(i),
            )
        }
    }
}

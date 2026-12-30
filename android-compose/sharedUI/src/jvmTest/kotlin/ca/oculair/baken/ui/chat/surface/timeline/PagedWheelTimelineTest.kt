package ca.oculair.baken.ui.chat.surface.timeline

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.test.onAllNodesWithText
import ca.oculair.baken.ui.scroll.TouchpadHost
import androidx.compose.ui.test.ExperimentalTestApi
import ca.oculair.baken.ui.chat.render.ChatUiState
import ca.oculair.baken.ui.chat.render.ConversationState
import ca.oculair.baken.ui.chat.session.ChatSurfaceCapabilities
import ca.oculair.baken.ui.chat.session.ChatSurfaceHost
import ca.oculair.baken.ui.chat.surface.ChatSurfaceAppearance
import ca.oculair.baken.ui.chat.surface.RecordingChatActions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

import ca.oculair.baken.data.model.AssistantMessage
import ca.oculair.baken.data.model.UserMessage
import ca.oculair.baken.data.timeline.snapshot.TimelineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.resetMain
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.AfterTest
import kotlin.test.BeforeTest

@OptIn(ExperimentalCoroutinesApi::class, InternalComposeUiApi::class, ExperimentalTestApi::class)
@RunWith(Parameterized::class)
class PagedWheelTimelineTest(private val latency: Long) {
    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "read {0} ms, run {index}")
        fun runs() = List(Integer.getInteger("touchpadRuns", 1)) { 25L } + 3000L
    }

    private val clock = TestCoroutineScheduler()
    private val domain = StandardTestDispatcher(clock)
    private val main = ManualMainDispatcher()
    private lateinit var list: LazyListState
    private val history = (30 downTo 1).flatMap { i ->
        val date = "2026-09-25T03:%02d".format(i)
        listOf(
            AssistantMessage(id = "answer-$i", contentRaw = JsonPrimitive("answer $i"), date = "$date:01.000Z"),
            UserMessage(id = "prompt-$i", contentRaw = JsonPrimitive("prompt $i"), date = "$date:00.000Z", otid = "cm-$i"),
        )
    }

    @BeforeTest
    fun installMain() = Dispatchers.setMain(main)

    @AfterTest
    fun removeMain() = Dispatchers.resetMain()

    private fun reply(text: String) = AssistantMessage(
        id = "live", contentRaw = JsonPrimitive(text), date = "2026-09-25T03:45:01.000Z",
    )

    private fun awaitFrames(frame: () -> Unit, label: String, ready: () -> Boolean) {
        repeat(60) {
            frame()
            if (ready()) return
        }
        error("$label absent after 60 frames; rows=${list.layoutInfo.totalItemsCount}, domainMs=${clock.currentTime}")
    }

    @Test
    fun streamReturnPageAndSend() = runDesktopComposeUiTest(width = 420, height = 640) {
        val rig = runBlocking { TimelineDomainRig.open(TimelineScope("backend", "wheel", "agent"), domain, latency) }
        try {
            runBlocking { rig.openOn(history.take(40)) }
            mainClock.autoAdvance = false
            setContent {
                mount(rig)
            }
            fun frame() {
                clock.advanceUntilIdle()
                main.drain()
                mainClock.advanceTimeByFrame()
            }
            fun swipe(delta: Float, count: Int) = repeat(count) {
                frame()
                runOnUiThread {
                    scene.sendPointerEvent(
                        PointerEventType.Scroll, Offset(200f, 300f), scrollDelta = Offset(0f, delta),
                        type = PointerType.Mouse, timeMillis = mainClock.currentTime,
                    )
                }
            }
            awaitFrames(::frame, "initial page") { list.canScrollForward }
            val stream = runBlocking { rig.beginStream() }
            swipe(-1.25f, 6)
            runBlocking { stream.emit(reply("first")) }
            swipe(-1.25f, 3)
            assertTrue(list.canScrollBackward && list.isScrollInProgress)
            frame()
            runBlocking { stream.emit(reply("first and second")) }
            frame()
            assertTrue(list.canScrollBackward)
            runBlocking { stream.emit(reply("first and second and third")) }
            repeat(5) { frame() }
            assertTrue(list.canScrollBackward && list.isScrollInProgress)
            runBlocking { stream.done() }
            checkOlderPage(rig, ::frame)
            swipe(5.75f, 15)
            repeat(100) { frame() }
            assertTrue(!list.canScrollBackward, "return to newest")
            val incoming = runBlocking { rig.beginStream() }
            runBlocking { incoming.emit(reply("next streamed line").copy(id = "live-next")) }
            awaitFrames(::frame, "new streamed line at newest edge") {
                onAllNodesWithText("next streamed line", substring = true).fetchSemanticsNodes().isNotEmpty() &&
                    !list.canScrollBackward
            }
            runBlocking { incoming.done() }
            swipe(-1.25f, 8)
            repeat(4) { frame() }
            checkSend(rig, ::frame)
        } finally {
            runTest(domain) { rig.close() }
        }
    }

    @androidx.compose.runtime.Composable
    private fun mount(rig: TimelineDomainRig) {
        list = rememberLazyListState()
        TouchpadHost(true) {
            MaterialTheme {
                ChatTimeline(
                    state = ChatUiState(conversationState = ConversationState.Ready("wheel"), isLoadingMessages = false),
                    pagedTimeline = rig.presentation, actions = RecordingChatActions(),
                    capabilities = ChatSurfaceCapabilities.Default, host = ChatSurfaceHost(),
                    appearance = ChatSurfaceAppearance(), listState = list,
                )
            }
        }
    }

    private fun checkOlderPage(rig: TimelineDomainRig, frame: () -> Unit) {
        val index = list.firstVisibleItemIndex
        runBlocking { rig.settle(listOf(reply("first and second and third")) + history) }
        repeat(4) { frame() }
        assertTrue(list.firstVisibleItemIndex in index..index + 4, "older history shifted the viewport")
    }

    private fun checkSend(rig: TimelineDomainRig, frame: () -> Unit) {
        assertTrue(list.canScrollBackward && list.isScrollInProgress)
        runBlocking {
            rig.send(UserMessage(id = "sent", contentRaw = JsonPrimitive("sent"), otid = "new", date = "2026-09-25T03:58:01.000Z"))
        }
        repeat(100) { frame() }
        assertEquals(0, list.firstVisibleItemIndex)
        assertEquals(0, list.firstVisibleItemScrollOffset)
    }
}

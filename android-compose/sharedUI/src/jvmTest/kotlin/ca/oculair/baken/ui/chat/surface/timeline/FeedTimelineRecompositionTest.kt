@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package ca.oculair.baken.ui.chat.surface.timeline

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import ca.oculair.baken.data.chat.projection.ChatRenderItem
import ca.oculair.baken.data.model.UiMessage
import ca.oculair.baken.data.timeline.CanonicalTimelineCoordinator
import ca.oculair.baken.data.timeline.CanonicalTimelinePresentation
import ca.oculair.baken.data.timeline.TimelineTransport
import ca.oculair.baken.data.timeline.TimelineContinuation
import ca.oculair.baken.data.timeline.TimelineMessageId
import ca.oculair.baken.data.timeline.TimelineRemotePageRequest
import ca.oculair.baken.data.timeline.TimelineRemotePageResult
import ca.oculair.baken.data.timeline.snapshot.TimelineScope
import ca.oculair.baken.ui.chat.render.ChatUiState
import ca.oculair.baken.ui.chat.render.ConversationState
import ca.oculair.baken.ui.chat.session.ChatSurfaceCapabilities
import ca.oculair.baken.ui.chat.session.ChatSurfaceHost
import ca.oculair.baken.ui.chat.session.ChatSurfaceMode
import ca.oculair.baken.ui.chat.surface.ChatSurfaceAppearance
import ca.oculair.baken.ui.chat.surface.RecordingChatActions
import ca.oculair.baken.ui.chat.surface.rememberSurfaceMorphLayers
import ca.oculair.baken.ui.common.GroupPosition
import java.lang.reflect.Proxy
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain

/**
 * The real shared list over a feed-backed presentation: when the feed publishes a growing reply (the reply's row is a new
 * value, every other row the very instance it was), Compose recomposes that one row and the list is never replaced. The
 * only permitted archive read is the page before the oldest live row, never a tail reconcile.
 */
class FeedTimelineRecompositionTest {
    private val main = ManualMainDispatcher()

    @BeforeTest fun installMain() = Dispatchers.setMain(main)

    @AfterTest fun removeMain() = Dispatchers.resetMain()

    private fun row(id: String, role: String, text: String, minute: Int) = ChatRenderItem.Single(
        UiMessage(id, role, text, timestamp = "2026-10-28T12:%02d:00Z".format(minute)), GroupPosition.None,
    )

    private val older = listOf(
        row("a-3", "assistant", "Third answer", 5), row("u-3", "user", "Third question", 4),
        row("a-2", "assistant", "Second answer", 3), row("u-2", "user", "Second question", 2),
        row("a-1", "assistant", "First answer", 1), row("u-1", "user", "First question", 0),
    )

    private val tokens = listOf("Growing", "Growing reply", "Growing reply, done")

    @Test
    fun aGrowingReplyRecomposesOnlyItsOwnRowAndNeverReplacesTheList() {
        // The oracle: what the growing row costs per token when it is the only row. Six settled neighbours must add nothing.
        val alone = compositionsPerToken(emptyList())
        val withNeighbours = compositionsPerToken(older)
        assertEquals(tokens.size, alone.size)
        assertTrue(alone.all { it > 0 }, "each token redraws the growing row: $alone")
        assertEquals(alone, withNeighbours, "a token never redraws a neighbour: alone=$alone, six neighbours=$withNeighbours")
    }

    @Test
    fun legacyOpenDoesNotDrawLoaderWithin80Ms() = runComposeUiTest {
        show(null, loading = true)
        assertNoEarlyLoader("legacy phase")
    }

    @Test
    fun missingFeedFrameDoesNotDrawLoaderWithin80Ms() = checkPagedOpening(feedPublished = false)

    @Test
    fun pendingPagingRefreshDoesNotDrawLoaderWithin80Ms() = checkPagedOpening(feedPublished = true)

    @Test
    fun fullScreenConversationSwitchDoesNotMorph() = runComposeUiTest {
        val target = mutableStateOf("first")
        val fractions = mutableListOf<Pair<String, Float>>()
        setContent {
            val id = target.value
            val morph = rememberSurfaceMorphLayers(ChatSurfaceMode.FullScreen).morph
            SideEffect {
                check(!morph.morphing)
                fractions += id to morph.fraction()
            }
        }
        mainClock.autoAdvance = false
        runOnIdle { target.value = "second" }
        mainClock.advanceTimeBy(400)
        runOnIdle { assertEquals(listOf("first" to 1f, "second" to 1f), fractions) }
    }

    @Test
    fun residentFeedPageDrawsOnFirstFrame() = checkPagedOpening(feedPublished = true, resident = true)

    private fun checkPagedOpening(feedPublished: Boolean, resident: Boolean = false) = runComposeUiTest {
        val scope = TimelineScope("feed-backend", "feed-conversation", "agent")
        val ui = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val archive = Proxy.newProxyInstance(
            TimelineTransport::class.java.classLoader, arrayOf(TimelineTransport::class.java),
        ) { _, method, args ->
            val request = args.first() as TimelineRemotePageRequest
            check(method.name == "listConversationMessagePage")
            TimelineRemotePageResult.Page(request.requestId, request.selectionGeneration, emptyList(), null, false, 0)
        } as TimelineTransport
        val coordinator = CanonicalTimelineCoordinator(UiFrameTimelineStore(), archive)
        val feed = MutableStateFlow<List<ChatRenderItem>?>(when {
            resident -> listOf(row("cached", "user", "Third question", 4))
            feedPublished -> emptyList()
            else -> null
        })
        val presentation = runBlocking { CanonicalTimelinePresentation.open(coordinator, coordinator.acquire(scope), ui, feed = { feed }) }
        try {
            if (feedPublished) runBlocking { withTimeout(5_000) { checkNotNull(presentation.feedFrame).filterNotNull().first() } }
            mainClock.autoAdvance = false
            show(presentation)
            if (resident) {
                assertTrue(onAllNodesWithText("Third question").fetchSemanticsNodes().isNotEmpty())
            } else {
                assertNoEarlyLoader(if (feedPublished) "paged refresh" else "feed frame")
            }
        } finally {
            runBlocking { presentation.close() }
            ui.cancel()
        }
    }

    private fun ComposeUiTest.assertNoEarlyLoader(stage: String) {
        mainClock.autoAdvance = false
        val draws = (0..5).map { frame ->
            if (frame > 0) mainClock.advanceTimeByFrame()
            onAllNodesWithTag(ChatTimelineTags.SKELETON).fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(draws.none { it }, "$stage drew a loader inside the first 80 ms: $draws")
    }

    /** Row compositions per token while the feed grows its newest row above [settledRows]. */
    private fun compositionsPerToken(settledRows: List<ChatRenderItem>): List<Int> {
        val perToken = mutableListOf<Int>()
        runComposeUiTest {
            val scope = TimelineScope("feed-backend", "feed-conversation", "agent")
            val ui = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val reads = java.util.concurrent.atomic.AtomicInteger()
            val archive = Proxy.newProxyInstance(
                TimelineTransport::class.java.classLoader, arrayOf(TimelineTransport::class.java),
            ) { _, method, args ->
                assertEquals("listConversationMessagePage", method.name)
                val request = args.first() as TimelineRemotePageRequest
                assertEquals(scope, request.scope)
                val oldest = if (settledRows.isEmpty()) "a-4" else "u-1"
                assertEquals(TimelineContinuation.Before(TimelineMessageId(oldest)), request.continuation)
                assertEquals(1, reads.incrementAndGet())
                TimelineRemotePageResult.Page(request.requestId, request.selectionGeneration, emptyList(), null, false, 0)
            } as TimelineTransport
            val coordinator = CanonicalTimelineCoordinator(UiFrameTimelineStore(), archive)
            val owner = runBlocking { coordinator.acquire(scope) }
            val feed = MutableStateFlow<List<ChatRenderItem>?>(listOf(row("a-4", "assistant", "Grow", 6)) + settledRows)
            val presentation = runBlocking { CanonicalTimelinePresentation.open(coordinator, owner, ui, feed = { feed }) }
            RowCompositionCounter().use { counter ->
                try {
                    show(presentation)
                    awaitText("Grow")
                    settledRows.lastOrNull()?.let { awaitText(it.messagesInOrder().first().content) }
                    counter.takeDelta()
                    tokens.forEach { text ->
                        feed.value = listOf(row("a-4", "assistant", text, 6)) + settledRows
                        awaitText(text)
                        perToken += counter.takeDelta()
                    }
                    assertEquals(settledRows.size + 1, presentation.live.value.size, "the list is the feed's rows, no more")
                    // Live text can draw before the independent paging coroutine reaches the transport.
                    waitUntil(timeoutMillis = 10_000) {
                        main.drain()
                        reads.get() != 0
                    }
                    assertEquals(1, reads.get(), "streaming must not restart the archive")
                } finally {
                    runBlocking { presentation.close() }
                    ui.cancel()
                }
            }
        }
        return perToken
    }

    private fun ComposeUiTest.show(presentation: CanonicalTimelinePresentation?, loading: Boolean = false) {
        setContent {
            MaterialTheme {
                Box(Modifier.size(width = 420.dp, height = 1600.dp)) {
                    ChatTimeline(
                        state = ChatUiState(
                            conversationState = ConversationState.Ready("feed-conversation"), isLoadingMessages = loading,
                        ),
                        pagedTimeline = presentation,
                        actions = RecordingChatActions(),
                        capabilities = ChatSurfaceCapabilities.Default,
                        host = ChatSurfaceHost(),
                        appearance = ChatSurfaceAppearance(),
                    )
                }
            }
        }
    }

    private fun ComposeUiTest.awaitText(text: String) {
        waitUntil(timeoutMillis = 10_000) {
            main.drain()
            onAllNodesWithText(text, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        waitForIdle()
        main.drain()
        waitForIdle()
    }
}

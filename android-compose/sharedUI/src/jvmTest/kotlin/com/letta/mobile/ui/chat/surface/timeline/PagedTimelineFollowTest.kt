@file:OptIn(ExperimentalTestApi::class)

package com.letta.mobile.ui.chat.surface.timeline

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * letta-mobile-bglj6.1: the paged list's follow. Only the reader's scrolling detaches it; the
 * list's own scrolls (the send's glide to the new prompt) never do, even while Paging has not
 * confirmed the newest edge yet, as on a new chat's first send.
 */
class PagedTimelineFollowTest {

    /** Newest first, as the reversed list holds them. */
    private data class Rows(val keys: List<String>, val newestIsPrompt: Boolean)

    private fun history(count: Int) = Rows((0 until count).map { "row-$it" }, newestIsPrompt = false)

    private fun androidx.compose.ui.test.ComposeUiTest.mount(
        rows: () -> Rows,
        newerHistoryComplete: () -> Boolean,
        awaitingApproval: () -> Boolean = { false },
    ): Pair<() -> PagedFollow, () -> LazyListState> {
        lateinit var follow: PagedFollow
        lateinit var listState: LazyListState
        setContent {
            listState = rememberLazyListState()
            val current = rows()
            follow = rememberPagedFollow(
                "conversation",
                PagedFollowInputs(
                    listState = listState,
                    restoring = false,
                    newerHistoryComplete = newerHistoryComplete(),
                    newestKey = current.keys.firstOrNull(),
                    newestIsUserPrompt = current.newestIsPrompt,
                    awaitingApproval = awaitingApproval(),
                ),
            )
            Box(Modifier.size(width = 320.dp, height = 480.dp)) {
                LazyColumn(state = listState, reverseLayout = true, modifier = Modifier.testTag(LIST)) {
                    items(count = current.keys.size, key = { current.keys[it] }) {
                        Box(Modifier.fillMaxWidth().height(ROW_DP.dp))
                    }
                }
            }
        }
        waitForIdle()
        return { follow } to { listState }
    }

    @Test
    fun theSendsOwnGlideKeepsTheFollowWhilePagingIsMidRefresh() = runComposeUiTest {
        var rows by mutableStateOf(history(ROWS))
        val (follow, listState) = mount(rows = { rows }, newerHistoryComplete = { false })
        assertTrue(follow().following, "a list that opens on its newest edge follows it")

        rows = Rows(listOf("prompt") + rows.keys, newestIsPrompt = true)
        waitForIdle()

        assertTrue(follow().following, "the send's own glide detached the follow it had just re-armed")
        assertTrue(listState().isAtNewestEdge(), "the send lands on the newest edge")
    }

    /** The reply lands at the head while the send's glide is still on its way: the list still ends on the edge. */
    @Test
    fun aReplyArrivingMidGlideStillLandsOnTheNewestEdge() = runComposeUiTest {
        var rows by mutableStateOf(history(ROWS))
        val (follow, listState) = mount(rows = { rows }, newerHistoryComplete = { true })
        onNodeWithTag(LIST).performTouchInput {
            down(center)
            repeat(DRAG_STEPS) { moveBy(Offset(0f, DRAG_STEP_PX)) }
            up()
        }
        waitForIdle()
        assertFalse(listState().isAtNewestEdge(), "the reader starts scrolled up")

        mainClock.autoAdvance = false
        rows = Rows(listOf("prompt") + rows.keys, newestIsPrompt = true)
        repeat(MID_GLIDE_FRAMES) { mainClock.advanceTimeByFrame() }
        rows = Rows(listOf("reply") + rows.keys, newestIsPrompt = false)
        mainClock.autoAdvance = true
        waitForIdle()

        assertTrue(follow().following, "the send re-armed the follow")
        assertTrue(listState().isAtNewestEdge(), "ended at ${listState().firstVisibleItemIndex}/${listState().firstVisibleItemScrollOffset}")
    }

    @Test
    fun theReaderScrollingAwayStillDetachesTheFollow()= runComposeUiTest {
        val (follow, _) = mount(rows = { history(ROWS) }, newerHistoryComplete = { true })
        assertTrue(follow().following)

        // Reversed list: dragging down reads older rows.
        onNodeWithTag(LIST).performTouchInput {
            down(center)
            repeat(DRAG_STEPS) { moveBy(Offset(0f, DRAG_STEP_PX)) }
            up()
        }
        waitForIdle()

        assertFalse(follow().following, "the reader left the newest edge")
    }

    /**
     * The positive pin the bounce fix must never break: a reader resting at the newest edge still
     * follows it while the stream runs — rows arriving at the head are followed onto the edge,
     * without the reader touching anything.
     */
    @Test
    fun anIdleReaderAtTheNewestEdgeStillFollowsStreamingRows() = runComposeUiTest {
        var rows by mutableStateOf(history(ROWS))
        val (follow, listState) = mount(rows = { rows }, newerHistoryComplete = { true })
        assertTrue(follow().following, "a list that opens on its newest edge follows it")
        assertTrue(listState().isAtNewestEdge())

        rows = Rows(listOf("reply-1") + rows.keys, newestIsPrompt = false)
        waitForIdle()
        assertTrue(follow().following, "streaming rows must not detach the idle reader's follow")
        assertTrue(listState().isAtNewestEdge(), "a streamed row lands the reader on the newest edge")

        // A tick inside the snap cadence waits out the rest of it before it snaps (coalesced), so
        // drive the clock past the interval the way real stream ticks do.
        rows = Rows(listOf("reply-2") + rows.keys, newestIsPrompt = false)
        mainClock.advanceTimeBy(STREAM_SNAP_INTERVAL_MS * 2)
        waitForIdle()
        assertTrue(follow().following)
        assertTrue(
            listState().isAtNewestEdge(),
            "a second streamed row still lands on the newest edge, at " +
                "${listState().firstVisibleItemIndex}/${listState().firstVisibleItemScrollOffset}",
        )
    }

    /** Inside the approval drain the stream still settles onto the newest edge: the card itself lands. */
    @Test
    fun rowsArrivingInsideTheApprovalDrainStillLandOnTheNewestEdge() = runComposeUiTest {
        var rows by mutableStateOf(history(ROWS))
        var awaiting by mutableStateOf(false)
        val (follow, listState) = mount(rows = { rows }, newerHistoryComplete = { true }, awaitingApproval = { awaiting })

        awaiting = true
        rows = Rows(listOf("approval") + rows.keys, newestIsPrompt = false)
        mainClock.advanceTimeBy(DRAIN_GRACE_MS - STREAM_SNAP_INTERVAL_MS * 2)
        waitForIdle()

        assertTrue(follow().following)
        assertTrue(listState().isAtNewestEdge(), "the approval card lands on the newest edge inside the drain")
    }

    /** After the drain a giant tool result no longer yanks the approval card the reader is reading. */
    @Test
    fun aRowArrivingAfterTheApprovalDrainDoesNotMoveTheView() = runComposeUiTest {
        var rows by mutableStateOf(history(ROWS))
        var awaiting by mutableStateOf(false)
        val (follow, listState) = mount(rows = { rows }, newerHistoryComplete = { true }, awaitingApproval = { awaiting })

        awaiting = true
        waitForIdle()
        mainClock.advanceTimeBy(DRAIN_GRACE_MS + STREAM_SNAP_INTERVAL_MS)
        waitForIdle()
        rows = Rows(listOf("giant-tool-result") + rows.keys, newestIsPrompt = false)
        mainClock.advanceTimeBy(STREAM_SNAP_INTERVAL_MS * 2)
        waitForIdle()

        assertTrue(follow().following, "the drain rests the view; it does not detach the follow")
        assertFalse(listState().isAtNewestEdge(), "the view moved after the drain ended")
    }

    /** Once the approval is answered the follow drains onto the newest edge again. */
    @Test
    fun answeringTheApprovalResumesTheFollow() = runComposeUiTest {
        var rows by mutableStateOf(history(ROWS))
        var awaiting by mutableStateOf(true)
        val (_, listState) = mount(rows = { rows }, newerHistoryComplete = { true }, awaitingApproval = { awaiting })
        mainClock.advanceTimeBy(DRAIN_GRACE_MS + STREAM_SNAP_INTERVAL_MS)
        waitForIdle()
        rows = Rows(listOf("tool-result") + rows.keys, newestIsPrompt = false)
        waitForIdle()

        awaiting = false
        mainClock.advanceTimeBy(STREAM_SNAP_INTERVAL_MS * 2)
        waitForIdle()

        assertTrue(listState().isAtNewestEdge(), "the follow resumed once the wait ended")
    }

    private companion object {
        const val LIST = "follow-list"
        const val ROWS = 40
        const val ROW_DP = 80
        const val DRAG_STEPS = 6
        const val DRAG_STEP_PX = 40f
        const val MID_GLIDE_FRAMES = 3
    }
}

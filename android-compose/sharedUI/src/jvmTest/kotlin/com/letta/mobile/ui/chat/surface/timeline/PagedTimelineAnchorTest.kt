package com.letta.mobile.ui.chat.surface.timeline

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingSource
import androidx.paging.PagingState
import com.letta.mobile.data.chat.projection.ChatRenderItem
import com.letta.mobile.data.model.UiMessage
import com.letta.mobile.data.timeline.CanonicalTimelinePresentation
import com.letta.mobile.data.timeline.TimelineMessageId
import com.letta.mobile.ui.common.GroupPosition
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class PagedTimelineAnchorTest {
    // Deliver Paging state between test frames, never from the desktop fallback UI thread.
    private val main = ManualMainDispatcher()

    @BeforeTest fun installMain() = Dispatchers.setMain(main)
    @AfterTest fun removeMain() = Dispatchers.resetMain()

    @Test
    fun keyedOffsetSurvivesConcurrentLiveInsertAndArchiveAppend() = runComposeUiTest {
        fun item(id: String) = ChatRenderItem.Single(
            UiMessage(id = id, role = "assistant", content = id, timestamp = "2026-10-26T10:00:00Z"),
            GroupPosition.None,
        )
        val append = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val live = mutableStateOf(listOf<ChatRenderItem>(item("live")))
        val pages = Pager(PagingConfig(pageSize = 12, initialLoadSize = 12, prefetchDistance = 12, enablePlaceholders = false)) {
            object : PagingSource<Int, CanonicalTimelinePresentation.Row>() {
                override fun getRefreshKey(state: PagingState<Int, CanonicalTimelinePresentation.Row>): Int? = null
                override suspend fun load(params: LoadParams<Int>): LoadResult<Int, CanonicalTimelinePresentation.Row> {
                    val start = params.key ?: 0
                    if (start != 0) {
                        started.complete(Unit)
                        append.await()
                    }
                    return LoadResult.Page(
                        (start until start + 12).map { index ->
                            CanonicalTimelinePresentation.Row(TimelineMessageId("archive-$index"), 1, item("archive-$index"))
                        },
                        prevKey = null, nextKey = if (start == 0) 12 else null,
                    )
                }
            }
        }.flow
        val state = LazyListState()
        lateinit var settled: PagedTimelineItems<CanonicalTimelinePresentation.Row>
        setContent {
            settled = pages.collectAsPagedTimelineItems()
            val rows = rememberPagedRows(live.value, settled, leading = 0)
            LazyColumn(Modifier.size(240.dp), state = state, reverseLayout = true) {
                items(rows.size, key = rows::key) { index ->
                    PagedSlot(rows, settled, index) { _, _ -> Box(Modifier.size(48.dp)) }
                }
            }
        }
        // The initial live-only layout clamps any preconfigured scroll position to zero.
        waitUntil {
            main.drain()
            settled.itemSnapshotList.size == 12
        }
        runOnIdle { state.requestScrollToItem(5, 17) }
        waitUntil {
            main.drain()
            started.isCompleted && state.firstVisibleItemIndex == 5 && state.firstVisibleItemScrollOffset == 17
        }
        var anchor: Any? = null
        var offset = 0
        runOnIdle {
            anchor = state.layoutInfo.visibleItemsInfo.first { it.index == state.firstVisibleItemIndex }.key
            offset = state.firstVisibleItemScrollOffset
            live.value = listOf(item("new-live")) + live.value
            append.complete(Unit)
        }
        waitUntil {
            main.drain()
            settled.itemSnapshotList.size == 24 && state.layoutInfo.totalItemsCount == 26
        }
        runOnIdle {
            assertEquals(anchor, state.layoutInfo.visibleItemsInfo.first { it.index == state.firstVisibleItemIndex }.key)
            assertEquals(offset, state.firstVisibleItemScrollOffset)
        }
    }
}

package ca.oculair.baken.data.timeline

import ca.oculair.baken.data.timeline.presentation.FeedFrame
import androidx.paging.PagingData
import androidx.paging.cachedIn
import ca.oculair.baken.data.chat.projection.ChatRenderItem
import ca.oculair.baken.data.timeline.presentation.RoutedFeedRows
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map

@OptIn(ExperimentalCoroutinesApi::class)
internal fun <Row : Any> feedFrames(
    rows: StateFlow<List<ChatRenderItem>?>,
    project: (StateFlow<List<ChatRenderItem>?>, (List<ChatRenderItem>) -> Boolean) -> Flow<List<ChatRenderItem>>,
    archive: (List<ChatRenderItem>) -> Flow<PagingData<Row>>,
): Flow<FeedFrame<List<ChatRenderItem>, Row>?> = rows.distinctUntilChanged(::sameFeedWindow).flatMapLatest { window ->
    flow {
        val initial = window?.takeIf(::isReady)
        if (initial == null) {
            emit(null)
        } else {
            coroutineScope {
                val pages = archive(initial).cachedIn(this)
                emitAll(project(rows) { sameFeedWindow(initial, it) }.map { FeedFrame(it, pages) })
            }
        }
    }
}

private fun isReady(rows: List<ChatRenderItem>): Boolean =
    if (rows is RoutedFeedRows<*>) rows.readyRows != null else true

private fun sameFeedWindow(previous: List<ChatRenderItem>?, next: List<ChatRenderItem>?): Boolean {
    if (previous == null || next == null) return previous === next
    val oldRoute = previous as? RoutedFeedRows<*>
    val newRoute = next as? RoutedFeedRows<*>
    return oldRoute?.generation === newRoute?.generation && isReady(previous) == isReady(next)
}

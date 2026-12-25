package ca.oculair.baken.data.feed.client

import ca.oculair.baken.data.chat.projection.ChatRenderItem
import ca.oculair.baken.data.timeline.presentation.FeedRouteGeneration
import ca.oculair.baken.data.timeline.presentation.RoutedFeedRows
import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.attr
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.time.TimeSource

internal class FeedOpening {
    private val started = TimeSource.Monotonic.markNow()
    private var firstRows: Long? = null
    private var logged = false
    private var window = FeedRouteGeneration()

    fun update(target: MutableStateFlow<List<ChatRenderItem>?>, rows: List<ChatRenderItem>, replaced: Boolean) {
        if (replaced) replaceWindow()
        if (target.value != null) publish(target, rows)
    }

    private fun replaceWindow() {
        window = FeedRouteGeneration()
    }

    fun revoke(target: MutableStateFlow<List<ChatRenderItem>?>) {
        replaceWindow()
        // An unready window retires the pager without requesting an unrestricted initial page.
        target.value = RoutedFeedRows<ChatRenderItem>(window, null, null)
    }
    var held = false
    var confirmed = false
    var entries = 0L

    fun publish(target: MutableStateFlow<List<ChatRenderItem>?>, rows: List<ChatRenderItem>) {
        val visible = if (!held || confirmed) rows else rows.filterNot { row ->
            row.messagesInOrder().any { it.approvalRequest != null }
        }
        target.value = RoutedFeedRows(window, null, visible)
        if (visible.isNotEmpty() && firstRows == null) firstRows = started.elapsedNow().inWholeMilliseconds
    }

    fun finish(complete: Boolean, requests: Long) {
        if (logged) return
        logged = true
        Telemetry.event(
            "FeedTimeline", "feed.open", "source" attr if (held) "held" else "network",
            "first_rows_ms" attr (firstRows ?: -1L),
            "caught_up_ms" attr if (complete) started.elapsedNow().inWholeMilliseconds else -1L,
            "requests" attr requests, "entries" attr entries,
        )
    }
}

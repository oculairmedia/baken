package ca.oculair.baken.ui.chat.surface.timeline

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import ca.oculair.baken.ui.chat.surface.collectForChatSurface

/**
 * The canonical paged timeline. Paging owns load hints, retries and page
 * dropping; this never materializes the settled history, so a 28k-message conversation costs the
 * same to open as a 30-message one. Lifted from desktop's DesktopCanonicalMessageList and
 * Android's PagedChatMessageList (live/settled de-duplication through TimelineRowAssembly).
 *
 * A new presentation is a new conversation: list state, follow mode and anchor are not inherited.
 */
@Composable
internal fun PagedTimelineList(params: PagedTimelineParams, modifier: Modifier = Modifier) {
    key(params.presentation) { PagedTimelineContent(params, modifier) }
}

@Composable
private fun PagedTimelineContent(params: PagedTimelineParams, modifier: Modifier) {
    val presentation = params.presentation
    val frames = presentation.feedFrame
    if (frames == null) {
        val live by presentation.live.collectForChatSurface()
        PagedTimelineFrame(params, modifier, live, presentation.settled.collectAsPagedTimelineItems())
        return
    }
    val frame by frames.collectForChatSurface()
    val ready = frame
    if (ready == null) {
        TimelineOpeningPlaceholder(params.state.agentId, modifier.fillMaxSize().padding(top = params.topReserve), loading = true) {}
    } else {
        key(ready.settled) {
            PagedTimelineFrame(params, modifier, ready.live, ready.settled.collectAsPagedTimelineItems())
        }
    }
}

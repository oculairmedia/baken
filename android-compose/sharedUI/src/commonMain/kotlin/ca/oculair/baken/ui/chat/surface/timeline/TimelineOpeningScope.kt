package ca.oculair.baken.ui.chat.surface.timeline

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import ca.oculair.baken.data.timeline.CanonicalTimelinePresentation

import ca.oculair.baken.ui.chat.surface.timeline.opening.TimelineOpening

private val LocalTimelineOpening = staticCompositionLocalOf<TimelineOpening> { error("Missing timeline opening scope") }

/** One timer across the legacy, feed-frame, and Paging opening branches. */
@Composable
internal fun TimelineOpeningScope(
    agentId: String?,
    conversationId: String?,
    presentation: CanonicalTimelinePresentation?,
    content: @Composable () -> Unit,
) {
    val opening = remember(agentId, conversationId, presentation) { TimelineOpening() }
    LaunchedEffect(opening) { opening.run() }
    LaunchedEffect(opening) { opening.hold() }
    CompositionLocalProvider(LocalTimelineOpening provides opening, content = content)
}

@Composable
internal fun TimelineOpeningPlaceholder(
    agentId: String?,
    modifier: Modifier,
    loading: Boolean = false,
    failed: Boolean = false,
    content: @Composable () -> Unit,
) {
    val opening = LocalTimelineOpening.current
    SideEffect { opening.loading = loading && !failed }
    when {
        failed -> content()
        opening.visible && (loading || opening.holding) -> TimelineLoading(agentId, modifier)
        !loading -> content()
    }
}

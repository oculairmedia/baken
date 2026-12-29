package ca.oculair.baken.ui.chat.surface.timeline

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import ca.oculair.baken.data.timeline.CanonicalTimelinePresentation

import ca.oculair.baken.ui.chat.surface.timeline.placeholder.OpeningTimer

private val LocalTimelineOpening = staticCompositionLocalOf<OpeningTimer> { error("Missing timeline opening scope") }

/** One timer across the legacy, feed-frame, and Paging opening branches. */
@Composable
internal fun TimelineOpeningScope(
    agent: String?,
    conversation: String?,
    presentation: CanonicalTimelinePresentation?,
    content: @Composable () -> Unit,
) {
    val opening = remember(agent, conversation, presentation) { OpeningTimer() }
    LaunchedEffect(opening) { opening.run() }
    LaunchedEffect(opening) { opening.hold() }
    CompositionLocalProvider(LocalTimelineOpening provides opening, content = content)
}

@Composable
internal fun TimelineOpeningPlaceholder(
    agent: String?,
    modifier: Modifier,
    loading: Boolean = false,
    failed: Boolean = false,
    content: @Composable () -> Unit,
) {
    val opening = LocalTimelineOpening.current
    SideEffect { opening.loading = loading && !failed }
    when {
        failed -> content()
        opening.visible && (loading || opening.holding) -> TimelineLoading(agent, modifier)
        !loading -> content()
    }
}

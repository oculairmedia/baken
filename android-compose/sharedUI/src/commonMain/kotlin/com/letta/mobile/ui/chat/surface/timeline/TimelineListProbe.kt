package com.letta.mobile.ui.chat.surface.timeline

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import com.letta.mobile.data.timeline.CanonicalTimelinePresentation
import com.letta.mobile.ui.chat.render.ConversationState

/**
 * Hands the chat timeline's scroll state to an unattended driver: the desktop perf harness scrolls
 * a long transcript through it to measure frame times. Null in every normal run, where the page
 * reads it once and does nothing else.
 */
val LocalTimelineListProbe: ProvidableCompositionLocal<((LazyListState) -> Unit)?> =
    staticCompositionLocalOf { null }

/**
 * The timeline's scroll position, one per conversation and paged presentation (so it is kept across
 * mode changes), offered to [LocalTimelineListProbe] whenever a new one is created.
 */
@Composable
internal fun rememberProbedTimelineListState(
    conversation: ConversationState,
    pagedTimeline: CanonicalTimelinePresentation?,
): LazyListState {
    val conversationKey = (conversation as? ConversationState.Ready)?.conversationId
    val listState = remember(conversationKey, pagedTimeline) { LazyListState() }
    TimelineListProbeEffect(listState)
    return listState
}

/** Offers [listState] to [LocalTimelineListProbe], whenever the page creates a new one. */
@Composable
internal fun TimelineListProbeEffect(listState: LazyListState) {
    val probe = LocalTimelineListProbe.current ?: return
    DisposableEffect(probe, listState) {
        probe(listState)
        onDispose { }
    }
}

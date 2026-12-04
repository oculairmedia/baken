package com.letta.mobile.ui.chat.surface.timeline

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.staticCompositionLocalOf

/**
 * Hands the chat timeline's scroll state to an unattended driver: the desktop perf harness scrolls
 * a long transcript through it to measure frame times. Null in every normal run, where the page
 * reads it once and does nothing else.
 */
val LocalTimelineListProbe: ProvidableCompositionLocal<((LazyListState) -> Unit)?> =
    staticCompositionLocalOf { null }

/** Offers [listState] to [LocalTimelineListProbe], whenever the page creates a new one. */
@Composable
internal fun TimelineListProbeEffect(listState: LazyListState) {
    val probe = LocalTimelineListProbe.current ?: return
    DisposableEffect(probe, listState) {
        probe(listState)
        onDispose { }
    }
}

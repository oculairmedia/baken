package com.letta.mobile.feature.chat.screen

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.letta.mobile.ui.haptics.HapticEffects
import com.letta.mobile.ui.theme.chatBubbleSender
import com.letta.mobile.data.timeline.TimelineSemanticWindowResult
import com.letta.mobile.ui.icons.LettaIconSizing
import com.letta.mobile.ui.icons.LettaIcons
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Reads a body too large to decode inline, one bounded page at a time.
 *
 * Each read returns a page of text and the offset the next one starts at, and only one page is
 * ever held: a page replaces its predecessor rather than appending, which is what keeps the read
 * bounded. Nothing is read until asked for.
 */
private class DeferredPageReader(
    private val scope: CoroutineScope,
    private val read: suspend (Long) -> TimelineSemanticWindowResult,
) {
    var text by mutableStateOf<String?>(null)
        private set
    var failure by mutableStateOf<String?>(null)
        private set
    var busy by mutableStateOf(false)
        private set

    /**
     * Derived from how many offsets are behind this one, never counted alongside them, so the
     * number shown cannot drift out of step with the page it describes.
     */
    var page by mutableStateOf(0)
        private set

    private var next by mutableStateOf<Long?>(null)
    private var offset = 0L
    private val history = ArrayDeque<Long>()
    private var job: Job? = null

    val started: Boolean get() = page > 0
    val canGoBack: Boolean get() = !busy && page > 1
    val canGoForward: Boolean get() = !busy && next != null

    fun first() = load(0L, 1)

    fun retry() = load(offset, page)

    fun back() {
        if (history.isEmpty()) return
        load(history.removeLast(), page - 1)
    }

    fun forward() {
        val ahead = next ?: return
        history.addLast(offset)
        if (history.size > 128) history.removeFirst()
        load(ahead, page + 1)
    }

    fun cancel() = job?.cancel()

    private fun load(at: Long, atPage: Int) {
        job?.cancel()
        job = scope.launch {
            busy = true
            text = null
            failure = null
            next = null
            offset = at
            page = atPage
            try {
                when (val result = read(at)) {
                    is TimelineSemanticWindowResult.Text -> {
                        text = result.value
                        next = result.nextScalarOffset
                    }
                    // Not a failure to retry: this body's shape is one the reader cannot page.
                    is TimelineSemanticWindowResult.Deferred ->
                        text = "Content cannot be shown here (${result.reason})."
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (thrown: Exception) {
                failure = thrown.message ?: "Could not load this page."
            } finally {
                busy = false
            }
        }
    }
}

@Composable
internal fun DeferredWindowControls(
    rowKey: String,
    encodedBytes: Long?,
    read: suspend (Long) -> TimelineSemanticWindowResult,
) {
    val scope = rememberCoroutineScope()
    val reader = remember(rowKey) { DeferredPageReader(scope, read) }
    val haptic = LocalHapticFeedback.current
    val view = LocalView.current
    var expanded by remember(rowKey) { mutableStateOf(false) }
    DisposableEffect(rowKey) { onDispose { reader.cancel() } }

    // Shaped like a tool call on purpose: a stored body IS an output you open, and it used to
    // render as loose text with a bare "View content" button floating over the conversation.
    Column(modifier = Modifier.padding(vertical = 8.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable {
                    HapticEffects.segmentTick(haptic, view)
                    expanded = !expanded
                    // Opening IS the request: a second tap to fetch was a step with no meaning,
                    // since nothing else can be done with a closed card.
                    if (expanded && !reader.started && !reader.busy) reader.first()
                },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = if (expanded) LettaIcons.ChevronDown else LettaIcons.ChevronRight,
                contentDescription = if (expanded) "Collapse stored content" else "Expand stored content",
                modifier = Modifier.size(LettaIconSizing.Inline),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = "Stored content",
                style = MaterialTheme.typography.chatBubbleSender,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            encodedBytes?.let { bytes ->
                Text(
                    text = formatStoredSize(bytes),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.width(6.dp))
            }
        }
        if (!expanded) return@Column

        if (reader.busy) Text("Loading…", style = MaterialTheme.typography.bodySmall)
        reader.failure?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
        // Pages, not a scroll box. A page is sized to land inside the tool-output height
        // (DeferredPageBudget), so the whole chunk is on screen at once and moving through the
        // body is a page turn rather than a scroll inside a row that is itself inside a scroll.
        reader.text?.let { text ->
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier
                    .fillMaxWidth()
                    // Swipe the page like a page: left goes forward, right goes back, and the
                    // arrows below do the same thing for anyone who would rather tap.
                    .pointerInput(reader) {
                        detectHorizontalDragGestures { _, drag ->
                            if (drag < -SwipeSlopPx) reader.forward()
                            if (drag > SwipeSlopPx) reader.back()
                        }
                    },
            )
        }
        // Outside the scroll box, so paging never scrolls out of reach.
        when {
            reader.failure != null && !reader.busy -> TextButton(onClick = reader::retry) { Text("Retry") }
            reader.started -> DeferredPageBar(reader)
        }
    }
}

@Composable
private fun DeferredPageBar(reader: DeferredPageReader) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        IconButton(enabled = reader.canGoBack, onClick = reader::back) {
            Icon(LettaIcons.ChevronLeft, contentDescription = "Previous page")
        }
        Text("Page ${reader.page}", style = MaterialTheme.typography.bodySmall)
        IconButton(enabled = reader.canGoForward, onClick = reader::forward) {
            Icon(LettaIcons.ChevronRight, contentDescription = "Next page")
        }
    }
}

/** Size of the stored body, in the unit a reader can judge at a glance. */
internal fun formatStoredSize(bytes: Long): String = when {
    bytes >= 1024L * 1024L -> "${"%.1f".format(bytes / (1024.0 * 1024.0))} MB"
    bytes >= 1024L -> "${"%.1f".format(bytes / 1024.0)} KB"
    else -> "$bytes B"
}

/**
 * How far a horizontal drag must travel before it counts as a page turn. Small enough to feel
 * like a swipe, large enough that the vertical scroll of the conversation does not trip it.
 */
private const val SwipeSlopPx = 24f

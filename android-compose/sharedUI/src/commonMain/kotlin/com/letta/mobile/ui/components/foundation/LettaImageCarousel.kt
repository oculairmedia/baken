package com.letta.mobile.ui.components.foundation

import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import com.letta.mobile.sharedui.resources.Res
import com.letta.mobile.sharedui.resources.rows_image_counter
import com.letta.mobile.sharedui.resources.rows_image_next
import com.letta.mobile.sharedui.resources.rows_image_previous
import com.letta.mobile.ui.theme.tokens.LettaSpaceTokens
import com.letta.mobile.ui.theme.tokens.LocalLettaReducedMotion
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

/** Tag of the scrolling row inside an [LettaImageCarousel], for tests that scroll it. */
internal const val LETTA_IMAGE_CAROUSEL_LIST_TAG: String = "image-carousel-list"

/**
 * One horizontal strip of [count] fixed-size cells, every one of them reachable: a snapping row you
 * swipe or drag, with, once the cells overflow, a "2 / 5" position pill and (when [showArrows], the
 * pointer idiom) previous/next buttons over its edges. Both the message timeline and the composer's
 * staged attachments draw their images through it, so several images read the same everywhere.
 *
 * Each cell is [itemWidth] x [itemHeight]; [item] draws cell `index` and owns its own tap handling.
 * [key] gives a cell a stable identity across removals (the index when null). A strip whose cells all
 * fit shows no controls: there is nothing to page.
 */
@Composable
internal fun LettaImageCarousel(
    count: Int,
    itemWidth: Dp,
    itemHeight: Dp,
    modifier: Modifier = Modifier,
    showArrows: Boolean = false,
    key: ((index: Int) -> Any)? = null,
    item: @Composable (index: Int) -> Unit,
) {
    if (count <= 0) return
    val state = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val reduced = LocalLettaReducedMotion.current
    val overflows = state.canScrollBackward || state.canScrollForward
    // The leading cell, or the last one once the strip has run out: "5 / 5" must be reachable.
    val current by remember(count) {
        derivedStateOf { if (state.canScrollForward) state.firstVisibleItemIndex else count - 1 }
    }
    val step = { delta: Int ->
        val target = (state.firstVisibleItemIndex + delta).coerceIn(0, count - 1)
        scope.launch { if (reduced) state.scrollToItem(target) else state.animateScrollToItem(target) }
        Unit
    }
    Box(modifier) {
        LazyRow(
            state = state,
            modifier = Modifier.fillMaxWidth().testTag(LETTA_IMAGE_CAROUSEL_LIST_TAG),
            flingBehavior = rememberSnapFlingBehavior(state),
            horizontalArrangement = Arrangement.spacedBy(LettaSpaceTokens.sm),
        ) {
            items(count, key = key) { index -> Box(Modifier.size(itemWidth, itemHeight)) { item(index) } }
        }
        if (overflows && showArrows && state.canScrollBackward) {
            CarouselControl(Modifier.align(Alignment.CenterStart).padding(LettaSpaceTokens.xs)) {
                LettaPreviousButton({ step(-1) }, stringResource(Res.string.rows_image_previous))
            }
        }
        if (overflows && showArrows && state.canScrollForward) {
            CarouselControl(Modifier.align(Alignment.CenterEnd).padding(LettaSpaceTokens.xs)) {
                LettaNextButton({ step(1) }, stringResource(Res.string.rows_image_next))
            }
        }
        if (overflows) {
            CarouselControl(Modifier.align(Alignment.BottomEnd).padding(LettaSpaceTokens.xs)) {
                Text(
                    text = stringResource(Res.string.rows_image_counter, current + 1, count),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = LettaSpaceTokens.sm, vertical = LettaSpaceTokens.hair),
                )
            }
        }
    }
}

/** A quiet tonal chip the carousel's arrows and position pill sit on, so they read over any image. */
@Composable
private fun CarouselControl(modifier: Modifier, content: @Composable () -> Unit) {
    Surface(
        modifier = modifier,
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = CONTROL_ALPHA),
        content = content,
    )
}

/** How opaque the chips are: enough to read over an image, tonal rather than a hard badge. */
private const val CONTROL_ALPHA: Float = 0.9f

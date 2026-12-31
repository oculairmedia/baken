package ca.oculair.baken.ui.scroll

import androidx.compose.foundation.OverscrollEffect
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.horizontalScroll as foundationHorizontal
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberOverscrollEffect
import androidx.compose.foundation.verticalScroll as foundationVertical
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.unit.dp

internal val LocalWheel = staticCompositionLocalOf<WheelBurst?> { null }

internal fun Modifier.verticalScroll(state: ScrollState): Modifier = composed {
    wheelTarget(state).foundationVertical(state)
}

internal fun Modifier.horizontalScroll(state: ScrollState): Modifier = composed {
    wheelTarget(state, horizontal = true).foundationHorizontal(state)
}

@Composable
internal fun WheelColumn(
    modifier: Modifier = Modifier,
    state: LazyListState = rememberLazyListState(),
    contentPadding: PaddingValues = PaddingValues(0.dp),
    reverseLayout: Boolean = false,
    horizontalAlignment: Alignment.Horizontal = Alignment.Start,
    verticalArrangement: Arrangement.Vertical = if (reverseLayout) Arrangement.Bottom else Arrangement.Top,
    overscrollEffect: OverscrollEffect? = rememberOverscrollEffect(),
    content: LazyListScope.() -> Unit,
) = LazyColumn(
    modifier = modifier.wheelTarget(state, reverseLayout, effect = overscrollEffect), state = state, contentPadding = contentPadding,
    horizontalAlignment = horizontalAlignment, reverseLayout = reverseLayout,
    verticalArrangement = verticalArrangement, overscrollEffect = overscrollEffect,
    content = content,
)

@Composable
internal fun WheelRow(
    modifier: Modifier = Modifier,
    state: LazyListState = rememberLazyListState(),
    contentPadding: PaddingValues = PaddingValues(0.dp),
    horizontalArrangement: Arrangement.Horizontal = Arrangement.Start,
    verticalAlignment: Alignment.Vertical = Alignment.Top,
    content: LazyListScope.() -> Unit,
) = LazyRow(
    modifier = modifier.wheelTarget(state, horizontal = true), state = state, contentPadding = contentPadding,
    horizontalArrangement = horizontalArrangement, verticalAlignment = verticalAlignment, content = content,
)

package com.letta.mobile.ui.shell.pages.home.cast

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.layout.onGloballyPositioned

/**
 * What the mascots must never cover, in root pixels: content anywhere on the page registers itself
 * with [castGuard], and the stage reads the ones that reach into its container.
 */
@Stable
internal class CastGuards {
    val rects = mutableStateMapOf<String, Rect>()
}

/** The page's guards; outside a page that provides one, guards go nowhere. */
internal val LocalCastGuards = compositionLocalOf<CastGuards?> { null }

/** Unclipped root bounds keep stage and guards in the same space even beyond the window edge. */
internal fun LayoutCoordinates.castBoundsInRoot(): Rect =
    Rect(positionInRoot(), Size(size.width.toFloat(), size.height.toFloat()))

/** Keeps this element's root bounds in the page's [CastGuards] under [key] while it is shown. */
internal fun Modifier.castGuard(key: String): Modifier = composed {
    val guards = LocalCastGuards.current ?: return@composed Modifier
    DisposableEffect(guards, key) { onDispose { guards.rects.remove(key) } }
    onGloballyPositioned { coordinates ->
        val bounds = coordinates.castBoundsInRoot()
        if (guards.rects[key] != bounds) guards.rects[key] = bounds
    }
}

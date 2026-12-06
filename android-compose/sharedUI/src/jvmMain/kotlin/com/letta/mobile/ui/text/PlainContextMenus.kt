package com.letta.mobile.ui.text

import androidx.compose.foundation.DefaultContextMenuRepresentation
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalContextMenuRepresentation
import androidx.compose.foundation.text.LocalTextContextMenu
import androidx.compose.foundation.text.TextContextMenu
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import dev.nucleusframework.application.contextmenu.LocalNativeContextMenu
import dev.nucleusframework.application.contextmenu.isNativeContextMenuSupported

/**
 * Puts Compose's own right-click and text menus back under [content] when [enabled], drawn in the
 * shared menu colours (the default container's `surfaceContainerHigh`, `onSurface` labels).
 *
 * The desktop host replaces both menus with its own native-styled ones on every window. On Windows
 * those draw their Cut, Copy, Paste and Select-all icons as Segoe Fluent Icons glyphs, which the
 * native image's menu popup shows as solid squares, although the same glyphs draw correctly
 * offscreen. Compose's menus have no icons, so they render correctly there.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun PlainContextMenus(enabled: Boolean, content: @Composable () -> Unit) {
    if (!enabled) return content()
    val colors = MaterialTheme.colorScheme
    val representation = remember(colors.surfaceContainerHigh, colors.onSurface, colors.surfaceContainerHighest) {
        DefaultContextMenuRepresentation(
            backgroundColor = colors.surfaceContainerHigh,
            textColor = colors.onSurface,
            itemHoverColor = colors.surfaceContainerHighest,
        )
    }
    CompositionLocalProvider(
        LocalContextMenuRepresentation provides representation,
        LocalTextContextMenu provides TextContextMenu.Default,
        content = content,
    )
}

/** Whether this window can draw its row and text menus through the native renderer. */
@Composable
fun nativeContextMenusActive(): Boolean = LocalNativeContextMenu.current && isNativeContextMenuSupported

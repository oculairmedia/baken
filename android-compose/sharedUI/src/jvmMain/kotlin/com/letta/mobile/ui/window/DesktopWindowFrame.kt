package com.letta.mobile.ui.window

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.nucleusframework.window.styling.DecoratedWindowColors
import dev.nucleusframework.window.styling.DecoratedWindowMetrics
import dev.nucleusframework.window.styling.DecoratedWindowStyle
import dev.nucleusframework.window.tao.v2.WindowBoundsProvider
import dev.nucleusframework.window.tao.v2.WindowPositionProvider
import dev.nucleusframework.window.tao.v2.WindowScreenProvider
import dev.nucleusframework.window.tao.v2.WindowSizeProvider
import dev.nucleusframework.window.tao.v2.WindowState
import dev.nucleusframework.window.tao.v2.rememberWindowState

/** Centers the requested initial bounds on the primary screen where the compositor permits it. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun rememberDesktopWindowState(width: Dp, height: Dp): WindowState = rememberWindowState(
    initialScreenProvider = WindowScreenProvider.Primary,
    initialBoundsProvider = WindowBoundsProvider(
        sizeProvider = WindowSizeProvider.Fixed(width, height),
        positionProvider = WindowPositionProvider.CenteredInScreenBounds,
    ),
)

/** Styles the native window frame from the current shared Material colors. */
@Composable
fun rememberDesktopDecoratedWindowStyle(): DecoratedWindowStyle {
    val colors = MaterialTheme.colorScheme
    return remember(colors) {
        DecoratedWindowStyle(
            colors = DecoratedWindowColors(
                border = colors.outlineVariant,
                borderInactive = colors.outlineVariant,
                background = colors.surfaceContainerLow,
            ),
            metrics = DecoratedWindowMetrics(borderWidth = 1.dp),
        )
    }
}

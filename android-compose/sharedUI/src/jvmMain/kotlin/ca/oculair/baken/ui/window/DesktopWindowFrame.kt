package ca.oculair.baken.ui.window

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.unit.takeOrElse
import ca.oculair.baken.ui.theme.tokens.desktop.DesktopWindowTokens
import dev.nucleusframework.application.DecoratedDialog
import dev.nucleusframework.application.NucleusWindow
import dev.nucleusframework.window.windowDragArea
import dev.nucleusframework.window.tao.TaoMonitor
import dev.nucleusframework.window.tao.TaoMonitors
import dev.nucleusframework.window.styling.DecoratedWindowColors
import dev.nucleusframework.window.styling.DecoratedWindowMetrics
import dev.nucleusframework.window.styling.DecoratedWindowStyle
import dev.nucleusframework.window.tao.v2.WindowBoundsProvider
import dev.nucleusframework.window.tao.v2.WindowGeometryProviderScope
import dev.nucleusframework.window.tao.v2.WindowPositionProvider
import dev.nucleusframework.window.tao.v2.WindowScreenProvider
import dev.nucleusframework.window.tao.v2.WindowSizeProvider
import dev.nucleusframework.window.tao.v2.WindowState
import dev.nucleusframework.window.tao.v2.rememberDialogState
import dev.nucleusframework.window.tao.v2.rememberWindowState

/** Only descendants of a mounted workspace have an initiating window. */
internal val LocalDesktopWindowOwner = staticCompositionLocalOf<NucleusWindow?> { null }

/** Resolve once per opening. ById falls back to the default screen if that display disappears. */
@Composable
private fun rememberInitialScreen(): WindowScreenProvider {
    val owner = LocalDesktopWindowOwner.current
    return remember(owner) {
        val window = owner?.unsafe?.taoWindow
        desktopScreen(window?.let { TaoMonitors.forWindow(it) })
    }
}

internal fun desktopScreen(owner: TaoMonitor?): WindowScreenProvider =
    if (owner == null) WindowScreenProvider.Primary else WindowScreenProvider.ById(owner.id)

/**
 * Centers the requested initial bounds on the initiating screen where the compositor permits it. A side
 * given as [Dp.Unspecified] is sized to the window's content (an alert window passes only a width).
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun rememberDesktopWindowState(width: Dp, height: Dp): WindowState = rememberWindowState(
    initialScreenProvider = rememberInitialScreen(),
    initialBoundsProvider = desktopBounds(width, height),
)

private fun desktopBounds(width: Dp, height: Dp) = WindowBoundsProvider(
    sizeProvider = desktopWindowSize(width, height),
    positionProvider = CenteredBeforeMeasure(ContentSizedPlacement),
)

/** Keep a blocking alert above its owner while respecting the pane's existing dismissal policy. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun OwnedDesktopAlert(spec: SecondaryWindowSpec, onCloseRequest: () -> Unit, content: @Composable (Modifier) -> Unit) {
    val state = rememberDialogState(
        initialScreenProvider = rememberInitialScreen(),
        initialBoundsProvider = desktopBounds(spec.size.width, spec.size.height),
    )
    DecoratedDialog(onCloseRequest = onCloseRequest, state = state, title = spec.title, resizable = false) {
        content(Modifier.windowDragArea())
    }
}

/**
 * What a content-sized window is centred for before its content is measured: an alert's width and
 * a typical alert's height. Only the unmeasured sides fall back to it.
 */
private val ContentSizedPlacement = DpSize(DesktopWindowTokens.alertPlacementWidth, DesktopWindowTokens.alertPlacementHeight)

/**
 * Centres the window on its screen, like Nucleus' `CenteredInScreenBounds`, but a side that is still
 * to be measured from the content is centred as [fallback]'s side. Nucleus places a window while it
 * resolves the initial bounds, before the content is measured, so a preferred side reaches the
 * position provider unspecified (NaN), and centring it threw "Cannot round NaN value".
 */
internal class CenteredBeforeMeasure(private val fallback: DpSize) : WindowPositionProvider {
    override fun WindowGeometryProviderScope.getPosition(size: DpSize): DpOffset =
        with(WindowPositionProvider.CenteredInScreenBounds) { getPosition(placementSize(size, fallback)) }
}

/** [size] with each unspecified side replaced by [fallback]'s, so it can be centred. */
internal fun placementSize(size: DpSize, fallback: DpSize): DpSize {
    if (size == DpSize.Unspecified) return fallback
    return DpSize(size.width.takeOrElse { fallback.width }, size.height.takeOrElse { fallback.height })
}

/**
 * Nucleus' Fixed size needs both sides finite; an unspecified side falls back to the content's size.
 * Nucleus names a preferred provider after the side it fits to the content: `PreferredHeight` takes
 * the fixed width and measures the height; `PreferredWidth` takes the fixed height and measures the
 * width.
 */
internal fun desktopWindowSize(width: Dp, height: Dp): WindowSizeProvider = when {
    width.isSpecified && height.isSpecified -> WindowSizeProvider.Fixed(width, height)
    width.isSpecified -> WindowSizeProvider.PreferredHeight(width = width)
    height.isSpecified -> WindowSizeProvider.PreferredWidth(height = height)
    else -> WindowSizeProvider.Unconstrained
}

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

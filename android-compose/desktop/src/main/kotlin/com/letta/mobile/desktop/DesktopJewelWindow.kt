package com.letta.mobile.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import dev.nucleusframework.window.tao.v2.WindowState
import dev.nucleusframework.window.tao.v2.WindowScreenProvider
import dev.nucleusframework.window.tao.v2.WindowBoundsProvider
import dev.nucleusframework.window.tao.v2.WindowPositionProvider
import dev.nucleusframework.window.tao.v2.WindowSizeProvider
import dev.nucleusframework.window.tao.v2.rememberWindowState
import dev.nucleusframework.window.macOSLargeCornerRadius
import dev.nucleusframework.window.newFullscreenControls
import com.letta.mobile.desktop.touch.recordTouchOrigin
import com.letta.mobile.ui.components.foundation.LocalMenuActionScope
import com.letta.mobile.ui.host.LettaHost
import com.letta.mobile.ui.icons.BakenAppIcon
import com.letta.mobile.ui.input.consumeTouchEcho
import com.letta.mobile.ui.host.LocalLettaHost
import com.letta.mobile.ui.host.desktopPointer
import com.letta.mobile.ui.shell.workspace.ShellWorkspaceHeader
import com.letta.mobile.ui.shell.workspace.ShellWorkspaceHeaderState
import com.letta.mobile.ui.shell.workspace.barHeight
import com.letta.mobile.ui.theme.LettaDimens
import com.letta.mobile.ui.theme.rememberHostDark
import dev.nucleusframework.application.DecoratedWindow
import dev.nucleusframework.application.NucleusDecoratedWindowScope
import dev.nucleusframework.darkmodedetector.isSystemInDarkMode
import dev.nucleusframework.window.BasicTitleBar
import dev.nucleusframework.window.NucleusDecoratedWindowTheme
import dev.nucleusframework.window.TitleBarLayoutPolicy
import dev.nucleusframework.window.styling.DecoratedWindowColors
import dev.nucleusframework.window.styling.DecoratedWindowMetrics
import dev.nucleusframework.window.styling.DecoratedWindowStyle
import dev.nucleusframework.window.styling.TitleBarColors
import dev.nucleusframework.window.styling.TitleBarMetrics
import dev.nucleusframework.window.styling.TitleBarStyle
/** Title-bar height: taller than a stock 32-44dp caption bar to comfortably
 * fit the two-line agent identity block (title over agent name). */
private val TitleBarHeight = com.letta.mobile.ui.theme.tokens.desktop.DesktopWindowTokens.titleBarHeight
/** Text-selection handles at twice the mouse-sized default, so a fingertip can take hold of them. */
private const val TOUCH_HANDLE_SCALE = 2f
/** Phone-narrow: below the wide breakpoint the shell folds into its compact layout, as on a phone. */
private val MinimumWindowSize = DpSize(360.dp, 560.dp)
/**
 * Native desktop frame with the shared header in Nucleus's title bar. Nucleus supplies window
 * controls, snapping and native dragging; Main binds close-to-tray through [onCloseRequest].
 * [header] stays a state holder here so a title-only update cannot restart window content. Files dropped on the window and pasted images go to the chat that
 * registered for them ([DesktopImageIngressRouter]).
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun DesktopJewelWindow(
    title: String,
    state: WindowState,
    visible: Boolean,
    onCloseRequest: () -> Unit,
    header: State<ShellWorkspaceHeaderState?>,
    content: @Composable NucleusDecoratedWindowScope.() -> Unit,
) {
    DesktopJewelTheme {
        val dark = rememberHostDark(LocalDesktopHostAppearance.current, isSystemInDarkMode())
        val windowIcon = remember { BakenAppIcon.painter() }
        val ingress = remember { DesktopImageIngressRouter() }
        DesktopMaterialTheme {
            val colorScheme = MaterialTheme.colorScheme
            val titleBarStyle = rememberDesktopTitleBarStyle(header)
            val windowStyle = remember(colorScheme) { decoratedWindowStyle(colorScheme) }
            NucleusDecoratedWindowTheme(isDark = dark, windowStyle = windowStyle, titleBarStyle = titleBarStyle) {
                DecoratedWindow(
                    onCloseRequest = onCloseRequest,
                    state = state,
                    title = title,
                    icon = windowIcon,
                    minSize = MinimumWindowSize,
                    visible = visible,
                    nativePopupLayers = true,
                    onPreviewKeyEvent = ingress::onPreviewKeyEvent,
                    nativeContextMenu = true,
                ) {
                    // letta-mobile-ckmub.3.1: panes, tooltips and row menus as a pointer window draws them.
                    // The title bar gets the host too, so the header search's pane opens as a pointer popover.
                    val lettaHost = remember { LettaHost.desktopPointer(::hoverTimeLabel) }
                    BasicTitleBar(
                        modifier = Modifier.newFullscreenControls().macOSLargeCornerRadius(),
                        style = titleBarStyle,
                        layoutPolicy = TitleBarLayoutPolicy.FillCenter,
                    ) {
                        CompositionLocalProvider(LocalLettaHost provides lettaHost) {
                            DesktopTitleBarHeader(
                                title = title,
                                header = header,
                                modifier = Modifier.fillMaxWidth().padding(start = LettaDimens.Space.sm),
                            )
                        }
                    }
                    // The window's own scope runs what a menu item chose: a popup is dismissed by
                    // being removed, so the action cannot belong to the popup.
                    val windowScope = rememberCoroutineScope()
                    // Text selected by touch gets finger-sized handles and a Copy / Quote bar;
                    // the mouse keeps its own, and the bar only shows just after a finger.
                    val touchToolbar = remember {
                        com.letta.mobile.ui.text.TouchTextToolbar {
                            com.letta.mobile.desktop.touch.DesktopTouchOrigin.wasTouch(System.currentTimeMillis())
                        }
                    }
                    val quoteSink = remember { com.letta.mobile.ui.text.QuoteSink() }
                    // Image paste reads this window's clipboard: on the Linux native image only Tao's (GTK) answers.
                    val windowClipboard = androidx.compose.ui.platform.LocalClipboard.current
                    androidx.compose.runtime.SideEffect {
                        ingress.clipboard = com.letta.mobile.ui.clipboard.ClipboardTransfers.forWindow(windowClipboard)
                    }
                    CompositionLocalProvider(
                        com.letta.mobile.ui.text.LocalSelectionHandleScale provides TOUCH_HANDLE_SCALE,
                        androidx.compose.ui.platform.LocalTextToolbar provides touchToolbar,
                        com.letta.mobile.ui.text.LocalQuoteSink provides quoteSink,
                        LocalMenuActionScope provides windowScope,
                        LocalLettaHost provides lettaHost,
                        LocalDesktopImageIngress provides ingress,
                    ) {
                        val dropZone = Modifier.dragAndDropTarget(
                            shouldStartDragAndDrop = { ingress.accepts() }, target = ingress.dropTarget,
                        )
                        // A finger's mouse echo is swallowed here, before any mouse handler can take a finger's drag.
                        Box(Modifier.fillMaxSize().recordTouchOrigin().consumeTouchEcho().then(dropZone)) { content() }
                        com.letta.mobile.ui.text.TouchTextToolbarHost(touchToolbar, quoteSink)
                    }
                }
            }
        }
    }
}
/** Always leaves an unobstructed title-bar lane for native window dragging. */
private val MinimumTitleBarDragWidth = com.letta.mobile.ui.theme.tokens.desktop.DesktopWindowTokens.titleBarMinDragWidth
/**
 * The shared workspace header in the title bar (letta-mobile-ckmub.17.4): the workspace hoists it
 * here because the title bar composes as a sibling of the content. The free width the header leaves
 * stays the native drag lane; with tabs the strip reserves that lane itself ([MinimumTitleBarDragWidth]).
 */
@Composable
internal fun DesktopTitleBarHeader(title: String, header: State<ShellWorkspaceHeaderState?>, modifier: Modifier) {
    ShellWorkspaceHeader(
        state = header.value ?: ShellWorkspaceHeaderState(title = title),
        modifier = modifier,
        dragLaneWidth = MinimumTitleBarDragWidth,
    )
}
/** Only geometry changes escape the title bar's observation scope. */
@Composable
internal fun rememberDesktopTitleBarStyle(header: State<ShellWorkspaceHeaderState?>): TitleBarStyle {
    val colors = MaterialTheme.colorScheme
    val geometry by remember(header) {
        derivedStateOf(structuralEqualityPolicy()) {
            val current = header.value
            // Tabs join the page without a hairline; compact windows use the shared phone height.
            (current?.tabs?.tabs?.isNotEmpty() == true) to (current?.barHeight(TitleBarHeight) ?: TitleBarHeight)
        }
    }
    return remember(colors, geometry) { titleBarStyle(colors, geometry.first, geometry.second) }
}
private fun titleBarStyle(colorScheme: ColorScheme, tabbed: Boolean, height: Dp) = TitleBarStyle(
    colors = TitleBarColors(
        background = colorScheme.surfaceContainerLow,
        inactiveBackground = colorScheme.surfaceContainerLow,
        content = colorScheme.onSurface,
        border = if (tabbed) Color.Transparent else colorScheme.outlineVariant,
    ),
    metrics = TitleBarMetrics(height = height),
)
private fun decoratedWindowStyle(colorScheme: ColorScheme) = DecoratedWindowStyle(
    colors = DecoratedWindowColors(
        border = colorScheme.outlineVariant,
        borderInactive = colorScheme.outlineVariant,
        background = colorScheme.surfaceContainerLow,
    ),
    metrics = DecoratedWindowMetrics(borderWidth = 1.dp),
)

/** The v2 bridge delegates placement to the compositor on native Wayland. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun rememberDesktopWindowState(width: Dp, height: Dp): WindowState = rememberWindowState(
    initialScreenProvider = WindowScreenProvider.Primary,
    initialBoundsProvider = WindowBoundsProvider(
        sizeProvider = WindowSizeProvider.Fixed(width, height),
        positionProvider = WindowPositionProvider.CenteredInScreenBounds,
    ),
)

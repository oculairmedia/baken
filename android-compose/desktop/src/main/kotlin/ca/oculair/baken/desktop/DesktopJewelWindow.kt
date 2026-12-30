package ca.oculair.baken.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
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
import dev.nucleusframework.core.runtime.Platform
import dev.nucleusframework.window.tao.v2.WindowState
import dev.nucleusframework.window.macOSLargeCornerRadius
import dev.nucleusframework.window.newFullscreenControls
import ca.oculair.baken.desktop.touch.recordTouchOrigin
import ca.oculair.baken.ui.components.foundation.LocalMenuActionScope
import ca.oculair.baken.ui.host.LettaHost
import ca.oculair.baken.ui.icons.BakenAppIcon
import ca.oculair.baken.ui.input.consumeTouchEcho
import ca.oculair.baken.ui.host.LocalLettaHost
import ca.oculair.baken.ui.host.desktopPointer
import ca.oculair.baken.ui.shell.workspace.ShellWorkspaceHeader
import ca.oculair.baken.ui.shell.workspace.ShellWorkspaceHeaderState
import ca.oculair.baken.ui.shell.workspace.barHeight
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.theme.rememberHostDark
import ca.oculair.baken.ui.window.rememberDesktopDecoratedWindowStyle
import dev.nucleusframework.application.DecoratedWindow
import dev.nucleusframework.application.NucleusDecoratedWindowScope
import dev.nucleusframework.darkmodedetector.isSystemInDarkMode
import dev.nucleusframework.window.BasicTitleBar
import dev.nucleusframework.window.NucleusDecoratedWindowTheme
import dev.nucleusframework.window.TitleBarLayoutPolicy
import dev.nucleusframework.window.styling.TitleBarColors
import dev.nucleusframework.window.styling.TitleBarMetrics
import dev.nucleusframework.window.styling.TitleBarStyle
/** Title-bar height: taller than a stock 32-44dp caption bar to comfortably
 * fit the two-line agent identity block (title over agent name). */
private val TitleBarHeight = ca.oculair.baken.ui.theme.tokens.desktop.DesktopWindowTokens.titleBarHeight
/** Text-selection handles at twice the mouse-sized default, so a fingertip can take hold of them. */
private const val TOUCH_HANDLE_SCALE = 2f
/** Phone-narrow: below the wide breakpoint the shell folds into its compact layout, as on a phone. */
private val MinimumWindowSize = DpSize(360.dp, 560.dp)

// Nucleus 3.0.2 attaches native sheets to a roleless Wayland surface. Draw in the mapped parent instead.
internal fun useNativePopupLayers(
    os: String = System.getProperty("os.name"),
    display: String? = System.getenv("WAYLAND_DISPLAY"),
    backend: String? = System.getenv("GDK_BACKEND"),
): Boolean = !os.equals("Linux", ignoreCase = true) || backend == "x11" ||
    (display.isNullOrBlank() && backend != "wayland")

/**
 * Native desktop frame with the shared header in Nucleus's title bar. Nucleus supplies window
 * controls, snapping and native dragging; Main binds close-to-tray through [onCloseRequest].
 * [header] isolates title-only updates. [DesktopImageIngressRouter] routes drops and pastes to the registered chat.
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
            val titleBarStyle = rememberDesktopTitleBarStyle(header)
            val windowStyle = rememberDesktopDecoratedWindowStyle()
            NucleusDecoratedWindowTheme(isDark = dark, windowStyle = windowStyle, titleBarStyle = titleBarStyle) {
                DecoratedWindow(
                    onCloseRequest = onCloseRequest,
                    state = state,
                    title = title,
                    icon = windowIcon,
                    minSize = MinimumWindowSize,
                    visible = visible,
                    nativePopupLayers = remember { useNativePopupLayers() },
                    onPreviewKeyEvent = ingress::onPreviewKeyEvent,
                    nativeContextMenu = true,
                ) {
                    // The title bar shares the pointer host so header search opens as a popover.
                    val lettaHost = remember { LettaHost.desktopPointer(::hoverTimeLabel) }
                    BasicTitleBar(
                        modifier = Modifier.newFullscreenControls().macOSLargeCornerRadius(),
                        style = titleBarStyle,
                        layoutPolicy = TitleBarLayoutPolicy.FillCenter,
                    ) {
                        DesktopHostedTitleBarHeader(title, header, lettaHost)
                    }
                    // Menu actions outlive the dismissed popup.
                    val windowScope = rememberCoroutineScope()
                    // Only touch selection gets finger-sized handles and a Copy / Quote bar.
                    val touchToolbar = remember {
                        ca.oculair.baken.ui.text.TouchTextToolbar {
                            ca.oculair.baken.desktop.touch.DesktopTouchOrigin.wasTouch(System.currentTimeMillis())
                        }
                    }
                    val quoteSink = remember { ca.oculair.baken.ui.text.QuoteSink() }
                    // Image paste reads this window's clipboard: on the Linux native image only Tao's (GTK) answers.
                    val windowClipboard = androidx.compose.ui.platform.LocalClipboard.current
                    androidx.compose.runtime.SideEffect {
                        ingress.clipboard = ca.oculair.baken.ui.clipboard.ClipboardTransfers.forWindow(windowClipboard)
                    }
                    CompositionLocalProvider(
                        ca.oculair.baken.ui.theme.LocalDecorationActive provides decorationActive(visible),
                        ca.oculair.baken.ui.text.LocalSelectionHandleScale provides TOUCH_HANDLE_SCALE,
                        androidx.compose.ui.platform.LocalTextToolbar provides touchToolbar,
                        ca.oculair.baken.ui.text.LocalQuoteSink provides quoteSink,
                        LocalMenuActionScope provides windowScope,
                        LocalLettaHost provides lettaHost,
                        LocalDesktopImageIngress provides ingress,
                    ) {
                        val dropZone = Modifier.dragAndDropTarget(
                            shouldStartDragAndDrop = { ingress.accepts() }, target = ingress.dropTarget,
                        )
                        DesktopWindowInput(dropZone) { content() }
                        ca.oculair.baken.ui.text.TouchTextToolbarHost(touchToolbar, quoteSink)
                    }
                }
            }
        }
    }
}
@Composable
private fun DesktopHostedTitleBarHeader(title: String, header: State<ShellWorkspaceHeaderState?>, host: LettaHost) {
    CompositionLocalProvider(LocalLettaHost provides host) {
        DesktopTitleBarHeader(title, header, Modifier.fillMaxWidth().padding(start = LettaDimens.Space.sm))
    }
}
/** Always leaves an unobstructed title-bar lane for native window dragging. */
private val MinimumTitleBarDragWidth = ca.oculair.baken.ui.theme.tokens.desktop.DesktopWindowTokens.titleBarMinDragWidth
/** Sibling of content; tabs reserve their own drag lane, otherwise leftover width is draggable. */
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

@Composable
private fun NucleusDecoratedWindowScope.decorationActive(visible: Boolean): Boolean =
    visible && !nucleusWindow.minimizedFlow.collectAsState().value && nucleusWindow.focusFlow.collectAsState().value

/** Compose inside the window: the application composition accepts no nodes. */
@Composable
private fun DesktopWindowInput(dropZone: Modifier, content: @Composable () -> Unit) {
    ca.oculair.baken.ui.scroll.TouchpadHost(Platform.Current == Platform.Linux) {
        // A finger's mouse echo is swallowed here, before any mouse handler can take a finger's drag.
        Box(Modifier.fillMaxSize().recordTouchOrigin().consumeTouchEcho().then(dropZone)) { content() }
    }
}

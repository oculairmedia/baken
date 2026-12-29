package ca.oculair.baken.ui.shell.workspace


import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.background
import androidx.compose.ui.unit.dp
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.semantics.clearAndSetSemantics
import ca.oculair.baken.ui.chat.surface.LocalChatCanvasOnBoard
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.Dp
import ca.oculair.baken.data.shell.layout.ModuleSlot
import ca.oculair.baken.data.shell.layout.ShellLanes
import ca.oculair.baken.data.shell.layout.ShellLayoutConfig
import ca.oculair.baken.data.shell.layout.ShellViews
import ca.oculair.baken.ui.browser.LocalShellAppPageSource
import ca.oculair.baken.ui.chat.render.AppSelectionState
import ca.oculair.baken.ui.chat.session.ChatSurfaceIntent
import ca.oculair.baken.ui.chat.session.ChatSurfaceMode
import ca.oculair.baken.ui.chat.session.ChatSurfacePresentation
import ca.oculair.baken.ui.components.foundation.LettaInlineNotice
import ca.oculair.baken.ui.components.foundation.LettaNotice
import ca.oculair.baken.ui.icons.LettaIcons

internal val LocalShellAppSlot = staticCompositionLocalOf<ModuleSlot?> { null }

internal fun ShellLayoutConfig.appSlot(): ModuleSlot? =
    (lane(ShellLanes.MAIN) + lane(ShellLanes.SIDE)).firstOrNull { it.view == ShellViews.APP }

internal fun ShellLayoutConfig.withoutApps(): ShellLayoutConfig =
    copy(lanes = lanes.mapValues { (_, slots) -> slots.filterNot { it.view == ShellViews.APP } })

class ShellApp internal constructor(val url: String?, val close: () -> Unit) {
    val selection = AppSelectionState()
    val presentation = ShellChatPresentation(ChatSurfacePresentation.CanvasFirst)

    fun back() {
        if (presentation.value.mode == ChatSurfaceMode.FullScreen) {
            presentation.onIntent(ChatSurfaceIntent.Collapse)
        } else {
            close()
        }
    }

    fun escape(event: KeyEvent): Boolean {
        if (event.key != Key.Escape || event.type != KeyEventType.KeyDown) return false
        back()
        return true
    }
}

/** How the page shows its chat: an open app has a presentation of its own and leaves the [board]'s alone. */
fun ShellApp?.presentationOr(board: ChatSurfacePresentation): ChatSurfacePresentation {
    if (this == null) return board
    return presentation.value
}

/** Who takes the page's intents, see [presentationOr]. */
fun ShellApp?.intentsOr(board: (ChatSurfaceIntent) -> Unit): (ChatSurfaceIntent) -> Unit {
    if (this == null) return board
    return presentation::onIntent
}

@Composable
fun rememberShellApp(): ShellApp? {
    val slot = LocalShellAppSlot.current ?: return null
    val close = browserCloseAction(slot) ?: return null
    val source = LocalShellAppPageSource.current
    val currentClose = androidx.compose.runtime.rememberUpdatedState(close)
    return remember(slot, source) { ShellApp(slot.objectRef?.let(source::pageUrl)) { currentClose.value() } }
}

@Composable
fun ShellAppCanvas(app: ShellApp, topInset: Dp) {
    BoxWithConstraints(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        val url = app.url
        if (url != null && LocalBrowserSupport.current()) {
            if (constraints.maxHeight > 0 && constraints.maxWidth > 0) {
                CompositionLocalProvider(LocalAppMessage provides app.selection::receive) {
                    LocalBrowserPane.current(url, Modifier.fillMaxSize(), null)
                }
            }
        } else {
            LettaInlineNotice(notice = LettaNotice("Browser unavailable"), modifier = Modifier.padding(top = topInset))
        }
        FilledTonalIconButton(
            onClick = app.close,
            modifier = Modifier.align(Alignment.TopEnd).windowInsetsPadding(WindowInsets.statusBars)
                .padding(top = topInset, end = 8.dp),
        ) {
            Icon(LettaIcons.Close, contentDescription = "Close app")
        }
    }
}

/** Keep the conversation board mounted while the app covers it. */
@Composable
fun ShellAppOverBoard(app: ShellApp?, topInset: Dp, board: @Composable () -> Unit) {
    val boardVisible = app == null && LocalChatCanvasOnBoard.current
    Box(Modifier.fillMaxSize()) {
        val boardModifier = if (app == null) Modifier else Modifier.alpha(0f).clearAndSetSemantics {}
        Box(Modifier.fillMaxSize().then(boardModifier)) {
            CompositionLocalProvider(LocalChatCanvasOnBoard provides boardVisible, content = board)
        }
        if (app != null) ShellAppCanvas(app, topInset)
    }
}

package ca.oculair.baken.ui.chat.surface

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.material3.IconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import ca.oculair.baken.ui.icons.LettaIcons
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.withFrameNanos
import ca.oculair.baken.ui.chat.surface.composer.ComposerFocusHandoff
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import ca.oculair.baken.ui.chat.render.AppSelectionState
import ca.oculair.baken.ui.chat.session.ChatActions
import ca.oculair.baken.ui.chat.session.ChatDockGeometry
import ca.oculair.baken.ui.theme.LettaDimens

@Composable
internal fun rememberSurfaceDock(
    appDock: Boolean,
    geometry: ChatDockGeometry?,
    onChange: (ChatDockGeometry) -> Unit,
): ChatDockState {
    if (appDock) return rememberChatDockState(ChatDockGeometry(anchorX = 1f, widthDp = LettaDimens.Pane.sidePanelWidth.value)) {}
    return rememberChatDockState(geometry ?: ChatDockGeometry.Default, onChange)
}

@Composable
internal fun PointerCanvasFrame(frame: ChatSurfaceFrame, content: @Composable (Modifier) -> Unit) {
    val app = frame.appSelection != null
    val dock = frame.dock
    val cardOpen = app && frame.mode == ca.oculair.baken.ui.chat.session.ChatSurfaceMode.Docked
    val closeCard = Modifier.onKeyEvent { event ->
        if (cardOpen && dock?.geometry?.collapsed == false &&
            event.key == Key.Escape && event.type == KeyEventType.KeyDown
        ) {
            dock.toggleCollapsed()
            true
        } else false
    }
    BoxWithConstraints(Modifier.fillMaxSize().then(closeCard)) {
        val dockWidth = LettaDimens.Pane.sidePanelWidth
        val split = app && maxWidth >= dockWidth * 2
        val canvasBounds = if (split) Modifier.fillMaxSize().padding(end = dockWidth) else Modifier.fillMaxSize()
        content(canvasBounds)
    }
}

@Composable
internal fun AppContextChip(state: AppSelectionState?, recovered: String = "", discard: () -> Unit = {}) {
    val title = state?.selection?.title ?: recovered.takeIf { it.isNotEmpty() }?.let { "App selection" } ?: return
    Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.secondaryContainer) {
        Row(Modifier.padding(start = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(title, modifier = Modifier.weight(1f, fill = false), maxLines = 1)
            IconButton(onClick = { state?.clear(); discard() }, modifier = Modifier.size(32.dp)) {
                Icon(LettaIcons.Close, contentDescription = "Don't include ${title}", modifier = Modifier.size(14.dp))
            }
        }
    }
}

@Composable
internal fun appComposerActions(actions: ChatActions, state: AppSelectionState?): ChatActions {
    if (state == null) return actions
    return remember(actions, state) { actions.withAppSelection(state) }
}

/** These actions, sending what is selected in the open app along; the [selection] goes once a message took it. */
private fun ChatActions.withAppSelection(selection: AppSelectionState): ChatActions {
    val actions = this
    return object : ChatActions by actions {
        override fun send(appContext: String): Boolean {
            val taken = selection.selection
            val context = if (taken == null) appContext else selection.markedContext()
            return actions.send(context).also { if (it && selection.selection === taken) selection.clear() }
        }
    }
}

internal fun Modifier.foldAppCardOnEscape(app: Boolean, bubble: CanvasBubbleState?): Modifier {
    if (!app || bubble == null) return this
    return onKeyEvent { event ->
        val folds = bubble.expanded && event.key == Key.Escape && event.type == KeyEventType.KeyDown
        if (folds) bubble.back()
        folds
    }
}

@Composable
internal fun RestoreComposerAfterApp(appOpen: Boolean, focus: ComposerFocusHandoff) {
    val restore = remember(focus) { booleanArrayOf(false, false) }
    SideEffect {
        if (!appOpen && !restore[0]) restore[1] = focus.focused
        if (appOpen) restore[0] = true
    }
    LaunchedEffect(appOpen, focus) {
        if (!appOpen && restore[0]) {
            if (restore[1]) {
                withFrameNanos { }
                focus.requestFocus()
            }
            restore[0] = false
        }
    }
}

internal fun visibleQueuedPrompts(state: ca.oculair.baken.ui.chat.render.ChatUiState): ca.oculair.baken.ui.chat.render.ChatUiState {
    val queue = state.sendQueue
    if (queue.items.none { it.text.startsWith("<system-reminder>") }) return state
    return state.copy(sendQueue = queue.copy(items = queue.items.map {
        it.copy(text = ca.oculair.baken.ui.chat.render.visibleAppPrompt(it.text))
    }))
}

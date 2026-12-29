package ca.oculair.baken.ui.chat.surface

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.InputChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
): ChatDockState = if (appDock) {
    rememberChatDockState(ChatDockGeometry(anchorX = 1f, widthDp = LettaDimens.Pane.sidePanelWidth.value)) {}
} else {
    rememberChatDockState(geometry ?: ChatDockGeometry.Default, onChange)
}

@Composable
internal fun PointerCanvasFrame(app: Boolean, content: @Composable (Modifier) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val dockWidth = LettaDimens.Pane.sidePanelWidth
        val split = app && maxWidth >= dockWidth * 2
        val canvasBounds = if (split) Modifier.fillMaxSize().padding(end = dockWidth) else Modifier.fillMaxSize()
        content(canvasBounds)
    }
}

@Composable
internal fun AppContextChip(state: AppSelectionState?) {
    val selection = state?.selection ?: return
    InputChip(selected = false, onClick = state::clear, label = { Text("Remove app context: ${selection.title}") })
}

@Composable
internal fun appComposerActions(actions: ChatActions, state: AppSelectionState?): ChatActions = remember(actions, state) {
    if (state == null) actions else object : ChatActions by actions {
        override fun send() {
            if (state.selection == null) actions.send()
            else if (actions.sendWithAppContext(state.markedContext())) state.clear()
        }
    }
}

internal fun Modifier.foldAppCardOnEscape(app: Boolean, bubble: CanvasBubbleState?): Modifier =
    if (!app || bubble == null) this else onKeyEvent { event ->
        if (bubble.expanded && event.key == Key.Escape && event.type == KeyEventType.KeyDown) {
            bubble.back()
            true
        } else {
            false
        }
    }

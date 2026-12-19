package ca.oculair.baken.ui.shell.pages

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import ca.oculair.baken.ui.shell.sidebar.ShellRenameChatDialog

/** Shows the shared rename dialog for the selected conversation, or closes it if that conversation disappeared. */
@Composable
fun RenameChatOverlay(visible: Boolean, title: String?, onDismiss: () -> Unit, onRename: (String) -> Unit) {
    LaunchedEffect(visible, title) {
        if (visible && title == null) onDismiss()
    }
    if (visible && title != null) ShellRenameChatDialog(title = title, onRename = onRename, onDismiss = onDismiss)
}

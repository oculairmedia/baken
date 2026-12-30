package ca.oculair.baken.ui.shell.workspace

import ca.oculair.baken.ui.browser.BrowserPaneControls

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

internal actual fun browserPaneSupported(): Boolean = false

@Composable
internal actual fun BrowserPane(
    url: String,
    modifier: Modifier,
    onClose: (() -> Unit)?,
    controls: BrowserPaneControls,
    appMessage: ((String) -> Unit)?,
) = Unit

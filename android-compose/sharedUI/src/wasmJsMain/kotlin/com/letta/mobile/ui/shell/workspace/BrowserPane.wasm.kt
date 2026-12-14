package com.letta.mobile.ui.shell.workspace

import com.letta.mobile.ui.browser.BrowserPaneControls

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

internal actual fun browserPaneSupported(): Boolean = false

@Composable
internal actual fun BrowserPane(
    url: String,
    modifier: Modifier,
    onClose: (() -> Unit)?,
    controls: BrowserPaneControls,
) = Unit

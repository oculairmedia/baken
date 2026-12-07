package com.letta.mobile.ui.shell.workspace

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

internal actual fun browserPaneSupported(): Boolean = false

@Composable
internal actual fun BrowserPane(url: String, modifier: Modifier, onClose: (() -> Unit)?) = Unit

@Composable
internal actual fun rememberBrowserShare(): ((String) -> Unit)? = null

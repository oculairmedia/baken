package com.letta.mobile.ui.shell.workspace

import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.staticCompositionLocalOf
import com.letta.mobile.ui.icons.LettaIcons

internal val LocalCompactBrowser = staticCompositionLocalOf { false }
internal val LocalBrowserAddress = staticCompositionLocalOf<BrowserAddress?> { null }

internal class BrowserAddress(initial: String?) {
    private val current = mutableStateOf(initial?.takeIf(::isBrowserUrl))
    val url: String? get() = current.value

    fun navigated(url: String?) { current.value = url?.takeIf(::isBrowserUrl) }
}

@Composable
internal expect fun rememberBrowserShare(): ((String) -> Unit)?

@Composable
internal fun CompactBrowserActions(address: BrowserAddress, open: (String) -> Unit, share: ((String) -> Unit)?) {
    val enabled = address.url != null
    Row {
        IconButton(enabled = enabled, onClick = { address.url?.let(open) }) {
            Icon(LettaIcons.ExternalLink, contentDescription = "Open externally")
        }
        if (share != null) IconButton(enabled = enabled, onClick = { address.url?.let(share) }) {
            Icon(LettaIcons.Share, contentDescription = "Share link")
        }
    }
}

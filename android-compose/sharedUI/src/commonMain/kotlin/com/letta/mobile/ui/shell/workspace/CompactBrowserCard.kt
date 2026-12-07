package com.letta.mobile.ui.shell.workspace

import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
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
internal fun CompactBrowserCard(content: @Composable (Modifier) -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        Surface(
            modifier = Modifier.fillMaxWidth().fillMaxHeight(0.82f),
            shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
            shadowElevation = 8.dp,
        ) {
            CompositionLocalProvider(LocalCompactBrowser provides true) { content(Modifier.fillMaxSize()) }
        }
    }
}

@Composable
internal fun BrowserDismissHandle(close: () -> Unit) {
    val latestClose = rememberUpdatedState(close)
    Box(
        Modifier.fillMaxWidth().height(36.dp).testTag("browser-dismiss-handle").pointerInput(Unit) {
            val threshold = 56.dp.toPx()
            var dragged = 0f
            detectVerticalDragGestures(
                onDragStart = { dragged = 0f },
                onDragEnd = { if (dragged >= threshold) latestClose.value() },
            ) { change, amount ->
                change.consume()
                dragged += amount
            }
        },
        contentAlignment = Alignment.Center,
    ) {
        Surface(Modifier.width(32.dp).height(4.dp), shape = RoundedCornerShape(2.dp), tonalElevation = 12.dp) {}
    }
}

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

package com.letta.mobile.ui.shell.workspace

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import com.letta.mobile.data.shell.layout.ModuleSlot
import com.letta.mobile.data.shell.layout.ShellLanes
import com.letta.mobile.data.shell.layout.ShellLayoutConfigStore
import com.letta.mobile.data.shell.layout.ShellViews
import com.letta.mobile.data.shell.layout.edit.ShellLayoutEditResult
import com.letta.mobile.data.shell.layout.edit.ShellLayoutEdits
import com.letta.mobile.data.shell.layout.edit.ShellLayoutOp
import com.letta.mobile.ui.markdown.LocalBrowserUriHandler

internal val LocalBrowserLayout = staticCompositionLocalOf<ShellLayoutConfigStore?> { null }

internal expect fun browserPaneSupported(): Boolean

@Composable
internal expect fun BrowserPane(url: String, modifier: Modifier)

internal fun isBrowserUrl(url: String): Boolean =
    Regex("https?://[^/@?#\\s\\\\]+(?:[/?#][^\\s\\\\]*)?", RegexOption.IGNORE_CASE).matches(url)

internal fun ShellLayoutConfigStore.editBrowser(op: ShellLayoutOp): Boolean {
    val before = config.value
    val result = ShellLayoutEdits.apply(before, listOf(op)) as? ShellLayoutEditResult.Applied ?: return false
    return result.after == before || commit(result.after, expected = before) != null
}

@Composable
internal fun ProvideShellBrowserLinks(content: @Composable () -> Unit) {
    val store = LocalBrowserLayout.current
    val external = LocalUriHandler.current
    if (store == null || !browserPaneSupported()) {
        content()
        return
    }
    val handler = object : UriHandler {
        override fun openUri(uri: String) {
            val slot = ModuleSlot(ShellViews.BROWSER, uri)
            val layout = store.config.value
            if (isBrowserUrl(uri)) {
                if (slot in layout.sideLane() || slot in layout.mainLane()) return
                if (store.editBrowser(ShellLayoutOp.Add(ShellLanes.SIDE, slot))) return
            }
            external.openUri(uri)
        }
    }
    CompositionLocalProvider(LocalBrowserUriHandler provides handler, content = content)
}

@Composable
internal fun ShellBrowserModule(slot: ModuleSlot, modifier: Modifier) {
    val store = LocalBrowserLayout.current
    val url = slot.objectRef?.takeIf(::isBrowserUrl)
    val external = LocalUriHandler.current
    Column(modifier) {
        val lane = if (slot in store?.config?.value?.mainLane().orEmpty()) ShellLanes.MAIN else ShellLanes.SIDE
        FlowRow(Modifier.fillMaxWidth()) {
            if (url != null) TextButton(onClick = { external.openUri(url) }) { Text("Open externally") }
            if (store != null) {
                val otherLane = if (lane == ShellLanes.MAIN) ShellLanes.SIDE else ShellLanes.MAIN
                TextButton(onClick = { store.editBrowser(ShellLayoutOp.Move(lane, slot, otherLane)) }) { Text("Move") }
                TextButton(onClick = { store.editBrowser(ShellLayoutOp.Remove(lane, slot)) }) { Text("Close") }
            }
        }
        if (url != null && browserPaneSupported()) BrowserPane(url, Modifier.fillMaxWidth().weight(1f))
        else Text("Browser unavailable")
    }
}

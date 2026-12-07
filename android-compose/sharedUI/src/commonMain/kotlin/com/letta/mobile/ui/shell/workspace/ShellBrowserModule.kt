package com.letta.mobile.ui.shell.workspace

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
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
import com.letta.mobile.ui.host.InspectorSheet
import com.letta.mobile.ui.host.LocalSheetHandlesOwnBack
import com.letta.mobile.ui.markdown.LocalBrowserUriHandler
import com.letta.mobile.ui.markdown.LocalBackgroundLink

internal val LocalBrowserLayout = staticCompositionLocalOf<ShellLayoutConfigStore?> { null }

internal class ShellPlacementTabs {
    private val visibility = mutableStateMapOf<ModuleSlot, Boolean>()
    fun add(slot: ModuleSlot) { if (slot !in visibility) visibility[slot] = false }
    private val selection = mutableStateOf<ModuleSlot?>(null)

    fun reveal(slot: ModuleSlot) {
        if (slot in visibility) visibility[slot] = true
        selection.value = slot
    }

    fun forget(slot: ModuleSlot) {
        visibility.remove(slot)
        if (selection.value == slot) selection.value = null
    }

    fun selected(slots: List<ModuleSlot>): ModuleSlot? = selection.value?.takeIf { it in slots }

    fun hidden(slot: ModuleSlot): Boolean = visibility[slot] == false
}

internal val LocalPlacementTabs = staticCompositionLocalOf<ShellPlacementTabs?> { null }

@Composable
internal fun rememberPlacementTabs(store: ShellLayoutConfigStore?): ShellPlacementTabs =
    remember(store) { ShellPlacementTabs() }

internal expect fun browserPaneSupported(): Boolean

internal val LocalBrowserSupport = staticCompositionLocalOf<() -> Boolean> { ::browserPaneSupported }

@Composable
internal expect fun BrowserPane(url: String, modifier: Modifier, onClose: (() -> Unit)?)

// Keeps the native webview out of shell placement tests.
internal val LocalBrowserPane = staticCompositionLocalOf<@Composable (String, Modifier, (() -> Unit)?) -> Unit> {
    { url, modifier, close -> BrowserPane(url, modifier, close) }
}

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
    val tabs = LocalPlacementTabs.current
    val supported = LocalBrowserSupport.current()
    val handler = object : UriHandler {
        override fun openUri(uri: String) {
            if (!isBrowserUrl(uri)) return external.openUri(uri)
            if (store == null || !supported) {
                println("ShellBrowser external: ${if (store == null) "missing_layout" else "unsupported_provider"}")
                return external.openUri(uri)
            }
            val slot = ModuleSlot(ShellViews.BROWSER, uri)
            val layout = store.config.value
            val existing = slot in layout.sideLane() || slot in layout.mainLane()
            if (existing || store.editBrowser(ShellLayoutOp.Add(ShellLanes.SIDE, slot))) {
                tabs?.reveal(slot)
                return
            }
            println("ShellBrowser external: placement_rejected")
            external.openUri(uri)
        }
    }
    val background: ((String) -> Unit)? = tabs?.takeIf { supported && store != null }?.let { placement ->
        { uri ->
            val slot = ModuleSlot(ShellViews.BROWSER, uri)
            if (isBrowserUrl(uri) && store?.editBrowser(ShellLayoutOp.Add(ShellLanes.SIDE, slot)) == true) placement.add(slot)
        }
    }
    CompositionLocalProvider(
        LocalBrowserUriHandler provides handler,
        LocalBackgroundLink provides background,
        content = content,
    )
}

@Composable
internal fun ShellBrowserModule(slot: ModuleSlot, modifier: Modifier) {
    val store = LocalBrowserLayout.current
    val tabs = LocalPlacementTabs.current
    val url = slot.objectRef?.takeIf(::isBrowserUrl)
    val external = LocalUriHandler.current
    val compact = LocalCompactBrowser.current
    val address = remember(url) { BrowserAddress(url) }
    val share = rememberBrowserShare()
    val lane = if (slot in store?.config?.value?.mainLane().orEmpty()) ShellLanes.MAIN else ShellLanes.SIDE
    val close: (() -> Unit)? = store?.let {
        { if (it.editBrowser(ShellLayoutOp.Remove(lane, slot))) tabs?.forget(slot) }
    }
    val move: (() -> Unit)? = store?.let {
        val otherLane = if (lane == ShellLanes.MAIN) ShellLanes.SIDE else ShellLanes.MAIN
        val moveSlot: () -> Unit = { it.editBrowser(ShellLayoutOp.Move(lane, slot, otherLane)) }
        moveSlot
    }
    if (compact && close != null) {
        CompositionLocalProvider(LocalSheetHandlesOwnBack provides (share != null && url != null && browserPaneSupported())) {
            InspectorSheet("Browser", close, testTag = "browser-inspector-sheet", actions = {
                CompactBrowserActions(address, external::openUri, share)
                if (move != null) TextButton(onClick = move) { Text("Move") }
            }) {
                BrowserModuleContent(url, address, close, Modifier.fillMaxSize())
            }
        }
        return
    }
    Column(modifier) {
        FlowRow(Modifier.fillMaxWidth()) {
            if (url != null) TextButton(onClick = { external.openUri(url) }) { Text("Open externally") }
            if (move != null) TextButton(onClick = move) { Text("Move") }
            if (close != null) TextButton(onClick = close) { Text("Close") }
        }
        BrowserModuleContent(url, address, close, Modifier.fillMaxWidth().weight(1f))
    }
}

@Composable
private fun BrowserModuleContent(url: String?, address: BrowserAddress, close: (() -> Unit)?, modifier: Modifier) {
    if (url != null && browserPaneSupported()) {
        CompositionLocalProvider(LocalBrowserAddress provides address) {
            LocalBrowserPane.current(url, modifier, close)
        }
    } else Text("Browser unavailable")
}

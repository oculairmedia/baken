package com.letta.mobile.ui.shell.workspace

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import com.letta.mobile.ui.browser.BrowserPaneControls
import com.letta.mobile.ui.browser.BrowserToolbar
import com.letta.mobile.ui.browser.BrowserToolbarActions
import com.letta.mobile.ui.browser.BrowserToolbarState
import com.letta.mobile.ui.browser.isBrowserUrl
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
import com.letta.mobile.ui.components.foundation.LettaInlineNotice
import com.letta.mobile.ui.components.foundation.LettaNotice
import com.letta.mobile.ui.components.foundation.LettaNoticeAction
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

/** A history event updates navigation without starting a load or clearing a main-frame failure. */
internal fun BrowserToolbarState.withBrowserHistory(
    url: String?,
    canGoBack: Boolean,
    canGoForward: Boolean,
): BrowserToolbarState = copy(
    currentUrl = url?.takeIf(::isBrowserUrl) ?: currentUrl,
    canGoBack = canGoBack,
    canGoForward = canGoForward,
)

private const val COMPLETE_PROGRESS = 100

/** Only a new page start can enter the loading state. Late progress must not undo Stop or a main-frame error. */
internal fun BrowserToolbarState.withBrowserProgress(progress: Int, stopped: Boolean = false): BrowserToolbarState =
    if (isLoading && (stopped || progress >= COMPLETE_PROGRESS)) copy(isLoading = false) else this

internal expect fun browserPaneSupported(): Boolean

internal val LocalBrowserSupport = staticCompositionLocalOf<() -> Boolean> { ::browserPaneSupported }

@Composable
internal expect fun BrowserPane(
    url: String,
    modifier: Modifier,
    onClose: (() -> Unit)?,
    controls: BrowserPaneControls,
)

private val LocalBrowserControls = staticCompositionLocalOf { BrowserPaneControls() }

@Composable
internal fun BrowserPane(url: String, modifier: Modifier, onClose: (() -> Unit)?) {
    BrowserPane(url, modifier, onClose, LocalBrowserControls.current)
}

// Keeps the native webview out of shell placement tests.
internal val LocalBrowserPane = staticCompositionLocalOf<@Composable (String, Modifier, (() -> Unit)?) -> Unit> {
    { url, modifier, close -> BrowserPane(url, modifier, close) }
}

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
    Column(modifier) {
        val lane = if (slot in store?.config?.value?.mainLane().orEmpty()) ShellLanes.MAIN else ShellLanes.SIDE
        val close: (() -> Unit)? = store?.let {
            { if (it.editBrowser(ShellLayoutOp.Remove(lane, slot))) tabs?.forget(slot) }
        }
        if (store != null) {
            Row { BrowserPlacementActions(store, lane, slot, close) }
        }
        if (url != null && LocalBrowserSupport.current()) {
            BrowserPaneWithToolbar(url, external, Modifier.fillMaxWidth().weight(1f), close)
        } else {
            LettaInlineNotice(
                notice = LettaNotice("Browser unavailable"),
                action = url?.let { saved ->
                    LettaNoticeAction("Open externally", onClick = { external.openUri(saved) })
                },
            )
        }
    }
}

@Composable
private fun BrowserPaneWithToolbar(
    url: String,
    external: UriHandler,
    modifier: Modifier,
    close: (() -> Unit)?,
) {
    val controls = remember(url) { BrowserPaneControls() }
    val pane = LocalBrowserPane.current
    Column(modifier) {
        BrowserToolbar(
            initialUrl = url,
            state = controls.state,
            actions = BrowserToolbarActions(
                back = controls::back,
                forward = controls::forward,
                reload = controls::reload,
                stop = controls::stop,
                navigate = controls::navigate,
                openExternal = { if (isBrowserUrl(it)) external.openUri(it) },
            ),
        )
        CompositionLocalProvider(LocalBrowserControls provides controls) {
            pane(url, Modifier.fillMaxWidth().weight(1f), close)
        }
    }
}

@Composable
private fun BrowserPlacementActions(
    store: ShellLayoutConfigStore,
    lane: String,
    slot: ModuleSlot,
    close: (() -> Unit)?,
) {
    val otherLane = if (lane == ShellLanes.MAIN) ShellLanes.SIDE else ShellLanes.MAIN
    TextButton(onClick = { store.editBrowser(ShellLayoutOp.Move(lane, slot, otherLane)) }) { Text("Move") }
    if (close != null) TextButton(onClick = close) { Text("Close") }
}

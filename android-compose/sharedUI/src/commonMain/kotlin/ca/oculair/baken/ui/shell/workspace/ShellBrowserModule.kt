package ca.oculair.baken.ui.shell.workspace

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import ca.oculair.baken.ui.browser.BrowserPaneControls
import ca.oculair.baken.ui.browser.BrowserToolbar
import ca.oculair.baken.ui.browser.BrowserToolbarActions
import ca.oculair.baken.ui.browser.BrowserToolbarState
import ca.oculair.baken.ui.browser.isBrowserUrl
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalClipboard
import ca.oculair.baken.ui.share.LinkShareLauncher
import ca.oculair.baken.ui.share.NucleusShareSheet
import ca.oculair.baken.ui.share.OutgoingShareSheet
import ca.oculair.baken.ui.text.writePlainText
import kotlinx.coroutines.launch
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import ca.oculair.baken.data.shell.layout.ModuleSlot
import ca.oculair.baken.data.shell.layout.ShellLanes
import ca.oculair.baken.data.shell.layout.ShellLayoutConfigStore
import ca.oculair.baken.data.shell.layout.ShellViews
import ca.oculair.baken.data.shell.layout.edit.ShellLayoutEditResult
import ca.oculair.baken.data.shell.layout.edit.ShellLayoutEdits
import ca.oculair.baken.data.shell.layout.edit.ShellLayoutOp
import ca.oculair.baken.ui.components.foundation.LettaInlineNotice
import ca.oculair.baken.ui.components.foundation.LettaNotice
import ca.oculair.baken.ui.components.foundation.LettaNoticeAction
import ca.oculair.baken.ui.markdown.LocalBrowserUriHandler
import ca.oculair.baken.ui.markdown.LocalBackgroundLink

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
    appMessage: ((String) -> Unit)? = null,
)

internal val LocalAppMessage = staticCompositionLocalOf<((String) -> Unit)?> { null }

private val LocalBrowserControls = staticCompositionLocalOf { BrowserPaneControls() }

@Composable
internal fun BrowserPane(url: String, modifier: Modifier, onClose: (() -> Unit)?) {
    BrowserPane(url, modifier, onClose, LocalBrowserControls.current, LocalAppMessage.current)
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
internal fun ProvideShellBrowserLinks(enabled: Boolean = true, content: @Composable () -> Unit) {
    // Keep one composition path for the page even when navigation changes link handling.
    CompositionLocalProvider(
        LocalBrowserUriHandler provides if (enabled) shellBrowserHandler() else LocalBrowserUriHandler.current,
        LocalBackgroundLink provides if (enabled) shellBackgroundLink() else LocalBackgroundLink.current,
        content = content,
    )
}

@Composable
private fun shellBrowserHandler(): UriHandler {
    val store = LocalBrowserLayout.current
    val external = LocalUriHandler.current
    val tabs = LocalPlacementTabs.current
    val supported = LocalBrowserSupport.current()
    return object : UriHandler {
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
}

@Composable
private fun shellBackgroundLink(): ((String) -> Unit)? {
    val store = LocalBrowserLayout.current
    val tabs = LocalPlacementTabs.current
    val supported = LocalBrowserSupport.current()
    return tabs?.takeIf { supported && store != null }?.let { placement ->
        { uri ->
            val slot = ModuleSlot(ShellViews.BROWSER, uri)
            if (isBrowserUrl(uri) && store?.editBrowser(ShellLayoutOp.Add(ShellLanes.SIDE, slot)) == true) placement.add(slot)
        }
    }
}

@Composable
internal fun browserCloseAction(slot: ModuleSlot): (() -> Unit)? {
    val store = LocalBrowserLayout.current
    val tabs = LocalPlacementTabs.current
    return store?.let {
        {
            val lane = if (slot in store.config.value.mainLane()) ShellLanes.MAIN else ShellLanes.SIDE
            if (store.editBrowser(ShellLayoutOp.Remove(lane, slot))) tabs?.forget(slot)
        }
    }
}

@Composable
internal fun ShellBrowserModule(slot: ModuleSlot, modifier: Modifier) {
    val store = LocalBrowserLayout.current
    val close = browserCloseAction(slot)
    val url = slot.objectRef?.takeIf(::isBrowserUrl)
    val supportedUrl = if (LocalBrowserSupport.current()) url else null
    val controls = remember(url) { BrowserPaneControls() }
    val external = LocalUriHandler.current
    Column(modifier) {
        if (store != null) {
            val lane = if (slot in store.config.value.mainLane()) ShellLanes.MAIN else ShellLanes.SIDE
            Row {
                BrowserPlacementActions(store, lane, slot, close)
                if (supportedUrl != null) BrowserShareButton(controls, supportedUrl)
            }
        }
        if (supportedUrl != null) {
            BrowserPaneWithToolbar(supportedUrl, controls, Modifier.fillMaxWidth().weight(1f), close)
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

internal val LocalBrowserShareSheet = staticCompositionLocalOf<OutgoingShareSheet> { NucleusShareSheet() }

@Composable
private fun BrowserShareButton(controls: BrowserPaneControls, initialUrl: String) {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboard.current
    val sheet = LocalBrowserShareSheet.current
    val launcher = remember(scope, sheet, clipboard) {
        LinkShareLauncher(sheet, scope, "Share link") { link ->
            scope.launch { clipboard.writePlainText(link) }
        }
    }
    TextButton(onClick = {
        launcher.share(controls.state.currentUrl.takeIf(::isBrowserUrl) ?: initialUrl)
    }) { Text("Share") }
}

@Composable
private fun BrowserPaneWithToolbar(
    url: String,
    controls: BrowserPaneControls,
    modifier: Modifier,
    close: (() -> Unit)?,
) {
    val external = LocalUriHandler.current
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

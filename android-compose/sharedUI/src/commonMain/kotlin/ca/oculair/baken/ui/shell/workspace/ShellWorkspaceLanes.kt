package ca.oculair.baken.ui.shell.workspace

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.VerticalDivider
import ca.oculair.baken.ui.chat.surface.LocalChatLane
import ca.oculair.baken.ui.chat.surface.LocalChatModuleContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import ca.oculair.baken.data.model.CanvasId
import ca.oculair.baken.data.model.view.RuntimeViewId
import ca.oculair.baken.data.repository.api.SubagentParentScope
import ca.oculair.baken.data.shell.ShellDestination
import ca.oculair.baken.data.shell.layout.ModuleSlot
import ca.oculair.baken.data.shell.layout.ShellLanes
import ca.oculair.baken.data.shell.layout.edit.ShellLayoutOp
import ca.oculair.baken.data.shell.layout.ShellLayoutConfig
import ca.oculair.baken.data.shell.layout.ShellViews
import ca.oculair.baken.data.shell.layout.edit.overCompactPageView
import ca.oculair.baken.ui.shell.belowFloatingChrome
import ca.oculair.baken.ui.shell.execution.ShellExecutionModule
import ca.oculair.baken.ui.host.InspectorFrame
import ca.oculair.baken.ui.host.LettaResizableSheet
import ca.oculair.baken.ui.components.LettaSidePane
import ca.oculair.baken.ui.secrets.SecretRequestModule
import ca.oculair.baken.ui.secrets.SecretRequestMount
import ca.oculair.baken.ui.host.InspectorHost
import ca.oculair.baken.ui.shell.modules.ShellModuleSlot
import ca.oculair.baken.ui.mailbox.LocalMailboxModule
import ca.oculair.baken.ui.mailbox.LocalMailboxModuleActions
import ca.oculair.baken.ui.mailbox.MailboxModule
import ca.oculair.baken.ui.shell.modules.ShellModuleView
import ca.oculair.baken.ui.shell.modules.ShellModules
import ca.oculair.baken.ui.theme.LettaDimens

/**
 * Views added for the lanes to draw. What the lanes hold comes from the workspace state's layout;
 * this only supplies views (tests add theirs here), and the shell's own views always win.
 */
internal val LocalShellModules = staticCompositionLocalOf { ShellModules() }

/**
 * The shell's lanes beside the navigation, drawn from the layout in [state]: the main lane inside
 * the inspector frame, then the side lane. With the default config that is the page followed by
 * the host's side pane. A tasks module lists the background tasks of the conversation the
 * navigation has open. While a secret request is pending, the shell's own secret request card sits
 * above the main lane, outside every layout ([ShellViews.HostOwned]).
 *
 * A window shows as many main modules side by side as it has room for and a compact one shows one;
 * side modules other than the host's own pane are left out of a compact window, except the
 * browser sheet and shared-notes view, which a compact window draws over the page from either lane (the page stays
 * mounted beneath, so the main agent's chat keeps its state) and which closes the navigation drawer
 * as it appears.
 */
@Composable
internal fun RowScope.ShellWorkspaceLanes(
    host: LettaShellWorkspaceHost,
    state: LettaShellWorkspaceState,
    inspectors: InspectorHost,
    compact: Boolean,
) {
    val config = state.layout.lanes.withoutApps()
    val modules = LocalShellModules.current
    val openConversation by rememberUpdatedState(state.navigation.openConversation)
    val chatPage by rememberUpdatedState(state.navigation.page is ShellDestination.Chat)
    val views = remember(host, modules) { host.moduleViews(modules, { chatPage }) { openConversation } }
    val chat = remember(config) { config.chatLane() }
    val chatLane = remember(chat) { chat.map { it.view to it.objectRef } }
    val chatContent: @Composable (Int, Modifier) -> Unit = remember(chat, views) {
        { index, modifier -> ShellModuleSlot(chat[index], views, modifier) }
    }
    val tabs = LocalPlacementTabs.current
    // The compact frame owns placement for its overlay as well as the chat links beneath it.
    val laneTabs = if (compact && tabs == null) rememberPlacementTabs(LocalBrowserLayout.current) else tabs
    InspectorFrame(Modifier.weight(1f).fillMaxHeight(), host = inspectors) {
        Column(Modifier.fillMaxSize()) {
            // Reserved for the shell: no layout holds this view, so no edit can move, remove or cover it.
            SecretRequestMount { modifier -> ShellModuleSlot(SecretRequestSlot, views, modifier) }
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val room = if (compact) 1 else (maxWidth / LettaDimens.Pane.sidePanelWidth).toInt()
                CompositionLocalProvider(
                    LocalPlacementTabs provides laneTabs,
                    LocalShellAppSlot provides state.layout.lanes.appSlot(),
                    LocalChatLane provides chatLane,
                    LocalChatModuleContent provides chatContent,
                ) {
                    MainLane(config.mainLane(room), views)
                    if (compact) CompactDocumentLayer(host, config, views)
                }
            }
        }
    }
    config.sideLane().forEach { slot ->
        // Keyed by slot so a module keeps its state when the lane is reordered.
        key(slot) {
            when {
                // The host's pane keeps the size and the dividers it draws for itself.
                slot.view == ShellViews.SIDE_PANE -> ShellModuleSlot(slot, views)
                !compact && tabs?.hidden(slot) == true -> PlacementTab(slot, tabs)
                !compact -> WideSideModule(slot, views)
            }
        }
    }
}

@Composable
private fun WideSideModule(slot: ModuleSlot, views: Map<RuntimeViewId, ShellModuleView>) {
    if (slot.view == ShellViews.BROWSER) {
        LettaSidePane(
            title = "Browser",
            onClose = browserCloseAction(slot) ?: {},
            initialWidth = LettaDimens.Pane.sidePanelWidth,
            showHeader = false,
        ) { ShellModuleSlot(slot, views, Modifier.fillMaxSize()) }
    } else {
        VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        ShellModuleSlot(slot, views, Modifier.width(LettaDimens.Pane.sidePanelWidth).fillMaxHeight())
    }
}

/** The pending secret request card's slot: mounted by the shell above the main lane, never by a layout. */
private val SecretRequestSlot = ModuleSlot(ShellViews.SECRET_REQUEST)

/**
 * A compact window's shared-notes view: over the page, below the floating header, while either lane
 * holds it (the compact main lane draws only the page). Showing it closes the drawer the person
 * toggled it from, so it is seen at once.
 */
@Composable
private fun CompactDocumentLayer(
    host: LettaShellWorkspaceHost,
    config: ShellLayoutConfig,
    views: Map<RuntimeViewId, ShellModuleView>,
) {
    val tabs = LocalPlacementTabs.current
    val browsers = (config.mainLane() + config.sideLane()).filter {
        it.view == ShellViews.BROWSER && tabs?.hidden(it) != true
    }
    val browser = tabs?.selected(browsers) ?: browsers.lastOrNull()
    val slot = browser ?: config.overCompactPageView()
    // Keyed by the slot, so a view that replaces another over the page closes the drawer again.
    LaunchedEffect(slot) { if (slot != null) host.drawer.open = false }
    if (slot == null) return
    key(slot) {
        if (browser != null) {
            LettaResizableSheet("Resize browser", browserCloseAction(slot) ?: {}, Modifier.belowFloatingChrome()) {
                ShellModuleSlot(slot, views, Modifier.fillMaxSize())
            }
        } else {
            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainerLow)) {
                ShellModuleSlot(slot, views, Modifier.fillMaxSize().belowFloatingChrome())
            }
        }
    }
}

/** The main lane's modules sharing its width; one module takes all of it. */
@Composable
private fun MainLane(slots: List<ModuleSlot>, views: Map<RuntimeViewId, ShellModuleView>) {
    Row(Modifier.fillMaxSize()) {
        slots.forEachIndexed { index, slot ->
            if (index > 0) VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            key(slot) { ShellModuleSlot(slot, views, Modifier.weight(1f).fillMaxHeight()) }
        }
    }
}

/**
 * The added views with the shell's own bound over them: the page, the side pane, a canvas board,
 * the tasks of the [openConversation], the shared notes, membership, execution, pairing and the pending
 * secret request card are never replaced.
 */
private fun LettaShellWorkspaceHost.moduleViews(
    modules: ShellModules,
    chatPage: () -> Boolean,
    openConversation: () -> SubagentParentScope?,
): Map<RuntimeViewId, ShellModuleView> = modules.views + mapOf(
    ShellViews.PAGE to { _, modifier ->
        ProvideShellBrowserLinks(enabled = chatPage()) { slots.main(modifier) }
    },
    ShellViews.SIDE_PANE to { _, _ -> slots.sidePane() },
    ShellViews.CANVAS to { slot, modifier -> ShellCanvasModule(slot.objectRef?.takeIf { it.isNotBlank() }?.let(::CanvasId), modifier) },
    ShellViews.BROWSER to { slot, modifier -> ShellBrowserModule(slot, modifier) },
    ShellViews.NOTE to { slot, modifier -> ShellNoteModule(slot.objectRef?.takeIf { it.isNotBlank() }?.let(::CanvasId), modifier) },
    ShellViews.TASKS to { _, modifier -> ShellTasksModule(openConversation(), modifier) },
    ShellViews.MAILBOX to { _, modifier ->
        LocalMailboxModule.current?.let { mailbox ->
            MailboxModule(mailbox, LocalMailboxModuleActions.current, modifier)
        } ?: ca.oculair.baken.ui.shell.modules.UnavailableModule(modifier)
    },
    ShellViews.PAIRING to { _, modifier -> ShellPairingModule(modifier) },
    ShellViews.DOCUMENT to { _, modifier -> ShellDocumentModule(modifier) },
    ShellViews.MEMBERS to { _, modifier -> ShellMembersModule(modifier, onOpenAgent = actions.rail.onAgentSelected) },
    ShellViews.EXECUTION to { _, modifier -> ShellExecutionModule(modifier) },
    ShellViews.SECRET_REQUEST to { _, modifier -> SecretRequestModule(modifier) },
)

@Composable
private fun PlacementTab(slot: ModuleSlot, tabs: ShellPlacementTabs) {
    val store = LocalBrowserLayout.current
    Column(Modifier.width(LettaDimens.Pane.sidePanelWidth)) {
        androidx.compose.material3.TextButton(onClick = { tabs.reveal(slot) }) {
            androidx.compose.material3.Text(slot.objectRef.orEmpty(), maxLines = 1)
        }
        androidx.compose.material3.TextButton(onClick = {
            if (store?.editBrowser(ShellLayoutOp.Remove(ShellLanes.SIDE, slot)) == true) {
                tabs.forget(slot)
            }
        }) { androidx.compose.material3.Text("Close") }
    }
}

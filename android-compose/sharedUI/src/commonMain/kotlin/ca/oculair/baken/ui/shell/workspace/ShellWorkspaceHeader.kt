package ca.oculair.baken.ui.shell.workspace

import ca.oculair.baken.brand.Brand
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import ca.oculair.baken.data.lens.LensDestination
import ca.oculair.baken.data.lens.WorkPlayMode
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.shell_new_conversation_tab
import ca.oculair.baken.sharedui.resources.shell_sidebar_hide
import ca.oculair.baken.sharedui.resources.shell_sidebar_show
import ca.oculair.baken.ui.components.foundation.LettaMenuItem
import ca.oculair.baken.ui.components.tabs.LettaTab
import ca.oculair.baken.ui.components.tabs.LettaTabStrip
import ca.oculair.baken.ui.components.tabs.LettaTabStripActions
import ca.oculair.baken.ui.host.LocalLettaHost
import ca.oculair.baken.ui.icons.LettaIcons
import ca.oculair.baken.ui.shell.header.HeaderAction
import ca.oculair.baken.ui.shell.header.HeaderControls
import ca.oculair.baken.ui.shell.header.HeaderNav
import ca.oculair.baken.ui.shell.header.HeaderTitle
import ca.oculair.baken.ui.shell.header.SearchSlot
import ca.oculair.baken.ui.shell.header.ShellHeader
import ca.oculair.baken.ui.shell.header.ShellHeaderWithPersistentControls
import ca.oculair.baken.ui.shell.header.ShellHeaderDefaults
import ca.oculair.baken.ui.shell.nowactive.NowActiveBarActions
import ca.oculair.baken.ui.shell.nowactive.NowActiveBarState
import ca.oculair.baken.ui.shell.nowactive.NowActiveIdentity
import ca.oculair.baken.ui.shell.nowactive.NowActiveRunControls
import ca.oculair.baken.ui.shell.placement.ShellAgentReplication
import ca.oculair.baken.ui.shell.placement.ShellHeaderHostChip
import ca.oculair.baken.ui.theme.LettaDimens
import org.jetbrains.compose.resources.stringResource

/** The collapsed sidebar's overflow: its sections stay one click away. */
@Immutable
data class ShellSidebarOverflow(
    val mode: WorkPlayMode,
    val onNewChat: () -> Unit,
    val onDestination: (LensDestination) -> Unit,
    val onSettings: () -> Unit,
)

/**
 * The header's sidebar control: the one control that survives collapse, so it also
 * anchors focus when the sidebar closes ([focusRequester]). A compact window has none: its minimal
 * header ([ShellMinimalHeader]) opens the drawer instead.
 */
@Immutable
data class ShellSidebarControl(
    val collapsed: Boolean,
    val onToggle: () -> Unit,
    val focusRequester: FocusRequester? = null,
    val overflow: ShellSidebarOverflow? = null,
)

/** The conversation tabs and the strip's "+" (a new chat with the focused agent). */
@Immutable
data class ShellConversationTabs(
    val tabs: List<LettaTab> = emptyList(),
    val activeKey: String? = null,
    val actions: LettaTabStripActions = LettaTabStripActions(),
)

/**
 * What the workspace header draws (lifted from the desktop title bar): the
 * sidebar control, the tab strip, else the now-active identity, else [title]; the search; and the
 * run controls. The desktop draws it in its title bar, the browser at the top of the page.
 */
@Immutable
data class ShellWorkspaceHeaderState(
    /** The window's title when there are no tabs and no identity; null is the app's name. */
    val title: String? = null,
    val identity: NowActiveBarState? = null,
    val identityActions: NowActiveBarActions = NowActiveBarActions.None,
    val sidebar: ShellSidebarControl? = null,
    val search: SearchSlot? = null,
    val tabs: ShellConversationTabs = ShellConversationTabs(),
    /**
     * The compact window's header in place of the sidebar control, tabs and identity block: the
     * agent pill, the search and the drawer's menu. The workspace sets it whenever it lays out compact.
     */
    val minimal: ShellMinimalHeader? = null,
    val history: ShellHistoryControls = ShellHistoryControls(),
    /**
     * Where the agent in view runs and whether this device's copy is current (replication-v1 R-10), drawn as a quiet
     * chip after the identity; null draws nothing. The workspace fills it, so a hoisted header (the desktop's title bar)
     * draws it too.
     */
    val replication: ShellAgentReplication? = null,
)

object ShellWorkspaceHeaderTags {
    const val SIDEBAR_TOGGLE = "shell-sidebar-toggle"
    const val HISTORY_BACK = "shell-history-back"
    const val HISTORY_FORWARD = "shell-history-forward"
    /** The minimal header's drawer menu, on its right. */
    const val MENU_BUTTON = "shell-header-menu"
}

/**
 * The shared [ShellHeader] with the workspace's pieces, or with [ShellWorkspaceHeaderState.minimal]
 * the compact window's minimal header. [dragLaneWidth] is the blank lane the tab
 * strip leaves for a window that drags by its title bar; the browser leaves none.
 */
@Composable
fun ShellWorkspaceHeader(state: ShellWorkspaceHeaderState, modifier: Modifier = Modifier, dragLaneWidth: Dp = 0.dp) {
    val minimal = state.minimal
    if (minimal != null) {
        ShellMinimalWorkspaceHeader(state, minimal, modifier)
        return
    }
    ShellHeaderWithPersistentControls(
        leading = {
            ShellHistoryButtons(state.history)
            state.sidebar?.let { ShellSidebarToggleButton(it) }
        },
        title = headerTitle(state.labelled(), dragLaneWidth),
        modifier = modifier,
        search = state.search,
        controls = HeaderControls(
            nav = state.sidebar?.takeIf { it.collapsed }?.overflow
                ?.let { overflow -> HeaderNav.Custom { ShellSidebarOverflowMenu(overflow) } }
                ?: HeaderNav.None,
            actions = headerActions(state),
        ),
    )
}

/** The wide header's trailing controls: the confirmed-host chip, then the run controls while an identity shows. */
private fun headerActions(state: ShellWorkspaceHeaderState): List<HeaderAction> = listOfNotNull(
    state.replication?.takeIf { it.confirmedHostName != null }?.let { shown -> HeaderAction.Custom { ShellHeaderHostChip(shown) } },
    state.identity?.let { identity -> HeaderAction.Custom { NowActiveRunControls(state = identity, actions = state.identityActions) } },
)

/**
 * The header shows the page's own name as plain text, so the page should not title itself again: a
 * host title (the desktop's page label) with nothing in its place. Compact, that is the minimal
 * header without an agent pill; wide, the bar without tabs or an identity block ([headerTitle]).
 * A null title is the app's name, which names no page (Android, the browser).
 */
internal fun ShellWorkspaceHeaderState.namesPage(): Boolean {
    if (title == null) return false
    val shown = minimal
    return if (shown != null) shown.identity == null else tabs.tabs.isEmpty() && identity == null
}

/**
 * The height a bar gives this header: the phone app bar's for the minimal header (room for the agent
 * pill), browser-thin with tabs (one line per tab), else [plain] (room for the identity block).
 */
fun ShellWorkspaceHeaderState.barHeight(plain: Dp): Dp = when {
    minimal != null -> ShellHeaderDefaults.TouchMinHeight
    tabs.tabs.isNotEmpty() -> LettaDimens.Control.actionButton
    else -> plain
}

/** The header's own words: the app's name as the fallback title, and the strip's "+" label. */
@Composable
private fun ShellWorkspaceHeaderState.labelled(): ShellWorkspaceHeaderState = copy(
    title = title ?: Brand.NAME,
    tabs = tabs.copy(actions = tabs.actions.copy(newLabel = stringResource(Res.string.shell_new_conversation_tab))),
)

/** The tab strip when tabs are open, else the agent identity block, else the window title. */
private fun headerTitle(state: ShellWorkspaceHeaderState, dragLaneWidth: Dp): HeaderTitle {
    val identity = state.identity
    val tabs = state.tabs
    return when {
        tabs.tabs.isNotEmpty() -> HeaderTitle.Custom(fill = true) {
            LettaTabStrip(
                tabs = tabs.tabs,
                activeKey = tabs.activeKey,
                actions = tabs.actions,
                pinEnabled = true,
                dragLaneWidth = dragLaneWidth,
                modifier = Modifier.fillMaxHeight(),
                tabMenu = { tab, content ->
                    val label = if (tab.isTransient) "Pin tab" else "Unpin tab"
                    LocalLettaHost.current.rowMenu(listOf(LettaMenuItem(label, onClick = {
                        if (tab.isTransient) tabs.actions.onPin(tab.key) else tabs.actions.onUnpin(tab.key)
                    })), content)
                },
            )
        }
        identity != null -> HeaderTitle.Custom {
            // A fixed max width, not a weight: the free width stays the window's drag lane.
            NowActiveIdentity(
                state = identity,
                actions = state.identityActions,
                modifier = Modifier.widthIn(max = LettaDimens.Pane.headerIdentityMaxWidth),
            )
        }
        else -> HeaderTitle.Text(state.title.orEmpty())
    }
}

/** The sidebar toggle (a panel glyph, not a hamburger). */
@Composable
fun ShellSidebarToggleButton(control: ShellSidebarControl, modifier: Modifier = Modifier) {
    val label = stringResource(if (control.collapsed) Res.string.shell_sidebar_show else Res.string.shell_sidebar_hide)
    val icon = if (control.collapsed) LettaIcons.PanelLeftOpen else LettaIcons.PanelLeftClose
    LocalLettaHost.current.tooltip(label) {
        IconButton(
            onClick = control.onToggle,
            modifier = modifier
                .let { m -> control.focusRequester?.let { m.focusRequester(it) } ?: m }
                .testTag(ShellWorkspaceHeaderTags.SIDEBAR_TOGGLE)
                .semantics { contentDescription = label },
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(LettaDimens.Control.icon),
            )
        }
    }
}

package ca.oculair.baken.ui.shell.workspace

import ca.oculair.baken.brand.Brand
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import ca.oculair.baken.ui.components.foundation.LettaIcon
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.shell_open_navigation
import ca.oculair.baken.ui.chat.AgentIdentity
import ca.oculair.baken.ui.chat.AgentIdentityPill
import ca.oculair.baken.ui.host.LocalLettaHost
import ca.oculair.baken.ui.host.LocalPaneWindowClass
import ca.oculair.baken.ui.host.PaneWindowClass
import ca.oculair.baken.ui.host.ProvideLettaIdiom
import ca.oculair.baken.ui.icons.LettaIcons
import ca.oculair.baken.ui.shell.header.HeaderAction
import ca.oculair.baken.ui.shell.header.HeaderControls
import ca.oculair.baken.ui.shell.header.HeaderTitle
import ca.oculair.baken.ui.shell.header.ShellHeaderWithPersistentControls
import ca.oculair.baken.ui.shell.placement.ShellHeaderHostChip
import ca.oculair.baken.ui.shell.rail.ShellAgentRailActions
import org.jetbrains.compose.resources.stringResource

/**
 * The compact window's header (the phone's, and a small desktop or browser window's): the focused
 * agent's identity pill as the title, the search, and on the right the black menu button that
 * opens the navigation drawer. No tab strip and no sidebar control.
 */
@Immutable
data class ShellMinimalHeader(
    /** The focused agent; null (no agent focused) titles the header with the window's title. */
    val identity: AgentIdentity?,
    val onOpenNavigation: () -> Unit,
)

@Composable
internal fun ShellMinimalWorkspaceHeader(
    state: ShellWorkspaceHeaderState,
    minimal: ShellMinimalHeader,
    modifier: Modifier = Modifier,
) {
    // The minimal header is the compact window's: hoisted into a desktop title bar it sits outside
    // the workspace's idiom and window class, so it resolves the same rules itself (ckmub.17.36), and
    // its title takes the compact page's gutter even over a wide window's phone preview.
    CompositionLocalProvider(LocalPaneWindowClass provides PaneWindowClass.Compact) {
        ProvideLettaIdiom(compact = true) {
            ShellHeaderWithPersistentControls(
                title = minimal.identity
                    ?.let { identity -> HeaderTitle.Custom { AgentIdentityPill(identity) } }
                    ?: HeaderTitle.Text(state.title ?: Brand.NAME),
                modifier = modifier,
                search = state.search,
                controls = HeaderControls(
                    actions = listOfNotNull(
                        state.replication?.takeIf { it.confirmedHostName != null }?.let { shown ->
                            HeaderAction.Custom {
                                Box(Modifier.widthIn(max = MAX_COMPACT_CHIP_WIDTH)) { ShellHeaderHostChip(shown) }
                            }
                        },
                        HeaderAction.Custom { ShellDrawerMenuButton(minimal.onOpenNavigation) },
                    ),
                ),
            )
        }
    }
}

private val MAX_COMPACT_CHIP_WIDTH = 160.dp

/** The phone header's drawer opener: a black round button with a white menu glyph. */
@Composable
private fun ShellDrawerMenuButton(onClick: () -> Unit) {
    val label = stringResource(Res.string.shell_open_navigation)
    LocalLettaHost.current.tooltip(label) {
        IconButton(
            onClick = onClick,
            modifier = Modifier
                .testTag(ShellWorkspaceHeaderTags.MENU_BUTTON)
                .semantics { contentDescription = label },
            colors = IconButtonDefaults.iconButtonColors(containerColor = Color.Black, contentColor = Color.White),
        ) {
            LettaIcon(LettaIcons.Menu, contentDescription = null)
        }
    }
}

/**
 * The focused agent's pill: its name from the rail's roster (else the panel's), its pin from the
 * rail's focus. A tap opens [onSwitch] (the drawer, whose rail is the agent switcher); a long press
 * pins or unpins it through the rail's pin action, where the host has one.
 */
internal fun ShellWorkspaceNavigation.focusedIdentity(
    @Suppress("UNUSED_PARAMETER") actions: ShellAgentRailActions,
    onSwitch: () -> Unit,
    verbs: ca.oculair.baken.ui.components.ObjectVerbMenus? = null,
): AgentIdentity? {
    val agentId = rail.focus.selectedAgentId ?: return null
    val name = rail.agents.firstOrNull { (id, _) -> id == agentId }?.second
        ?: panel.agent.name.takeIf { panel.agent.agentId == agentId && it.isNotBlank() }
        ?: agentId
    val pinned = agentId in rail.focus.pinnedAgentIds
    val pin = verbs?.invoke(ca.oculair.baken.data.objectverbs.ObjectRef("agent", agentId), "rail", null)?.singleOrNull()
    return AgentIdentity(
        agentId = agentId,
        name = name,
        isFavorite = false,
        isPinned = pinned,
        onClick = onSwitch,
        onLongClick = { pin?.onClick?.invoke() },
    )
}

package ca.oculair.baken.web

import ca.oculair.baken.data.desktopshell.ShellLayoutEvent
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.ui.shell.shortcuts.ShellShortcutBinding
import ca.oculair.baken.ui.shell.shortcuts.ShellShortcutId
import ca.oculair.baken.ui.shell.shortcuts.ShortcutActions
import ca.oculair.baken.ui.shell.shortcuts.ShortcutLists
import ca.oculair.baken.ui.shell.shortcuts.ShortcutPlatform
import ca.oculair.baken.ui.shell.shortcuts.ShortcutStepping
import ca.oculair.baken.ui.shell.shortcuts.WorkspaceShortcuts
import ca.oculair.baken.ui.shell.shortcuts.handleShortcut

/** Web binding of the shared keymap (letta-mobile-k5nbq.4). The browser shell draws no rename dialog. */
internal fun webShortcuts(shell: WebShell): ShellShortcutBinding {
    val actions = ShortcutActions(
        overlays = shell.workspace.overlays,
        navigate = shell.workspace::navigate,
        toggleSidebar = { shell.layout.dispatch(ShellLayoutEvent.ToggleSidebar) },
        lists = ShortcutLists(
            conversations = ShortcutStepping(
                ids = { shell.chat.conversations().map { it.id.value } },
                current = { shell.workspace.selectedConversationId?.value },
                open = { shell.navigator.openConversation(ConversationId(it)) },
            ),
            agents = ShortcutStepping(
                ids = { shell.backend.roster.map { it.first } },
                current = { shell.workspace.focusedAgentId?.value },
                open = { shell.navigator.openAgent(AgentId(it)) },
            ),
        ),
    )
    return ShellShortcutBinding(ShortcutPlatform.Web, WorkspaceShortcuts - ShellShortcutId.Rename) { id ->
        handleShortcut(id, actions)
    }
}

package ca.oculair.baken.ui.shell.sidebar

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import ca.oculair.baken.ui.components.LettaEmptyHint
import ca.oculair.baken.ui.components.row.LettaListRowSpec
import ca.oculair.baken.ui.components.list.RosterList
import ca.oculair.baken.ui.components.list.RosterListRow
import ca.oculair.baken.ui.components.list.RosterListTag
import ca.oculair.baken.ui.components.list.RosterOptions
import ca.oculair.baken.ui.components.list.RosterRowSlots
import ca.oculair.baken.ui.components.list.RosterSection
import ca.oculair.baken.ui.components.list.RosterSelection
import ca.oculair.baken.ui.components.list.RosterSpec
import ca.oculair.baken.ui.host.LettaAlertPane
import ca.oculair.baken.ui.host.LettaAlertSpec
import ca.oculair.baken.ui.host.LettaPaneButton
import ca.oculair.baken.ui.host.LettaPaneButtons
import ca.oculair.baken.ui.host.LettaPaneKind

/**
 *  (G37): every archived chat in one place, whatever the panel's filter, each
 * with Restore (unarchive on the server) and a tap to open it: a [RosterList] in a dialog pane, so
 * a restored chat leaves and the rows below glide up instead of jumping.
 */
@Composable
internal fun ShellArchivedChatsDialog(
    rows: List<ShellConversationRowModel>,
    onRestore: (String) -> Unit,
    onOpen: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val spec = LettaAlertSpec(
        title = "Archived chats",
        buttons = LettaPaneButtons(confirm = LettaPaneButton("Close", onDismiss)),
        kind = LettaPaneKind.Dialog,
        testTag = ShellChatOptionsTags.ARCHIVED,
    )
    LettaAlertPane(spec, onDismiss) {
        val sections = remember(rows) { listOf(RosterSection(key = "archived", items = rows)) }
        RosterList(
            RosterSpec(
                sections = sections,
                key = ShellConversationRowModel::id,
                selection = RosterSelection(onSelect = { onOpen(it.id) }),
                options = RosterOptions(testTag = RosterListTag(ARCHIVED_LIST_TAG)),
                empty = { LettaEmptyHint("No archived chats") },
            ),
        ) { chat, row ->
            RosterListRow(
                spec = LettaListRowSpec(title = listOfNotNull(chat.marker, chat.title).joinToString(" "), trailing = chat.timeLabel),
                row = row,
                slots = RosterRowSlots(
                    end = {
                        TextButton(
                            onClick = { onRestore(chat.id) },
                            enabled = !chat.deleting,
                            modifier = Modifier.testTag(ShellChatOptionsTags.restore(chat.id)),
                        ) { Text("Restore") }
                    },
                ),
            )
        }
    }
}

private const val ARCHIVED_LIST_TAG = "shell-archived-chats-list"

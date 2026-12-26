package ca.oculair.baken.ui.mailbox

import ca.oculair.baken.data.model.MessageId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.AgentId
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Tab
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import ca.oculair.baken.ui.components.foundation.lettaClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import ca.oculair.baken.data.mailbox.client.AdminRpcMailboxClient
import ca.oculair.baken.data.mailbox.client.MailboxFolder as RpcMailboxFolder
import ca.oculair.baken.data.mailbox.MailItem
import ca.oculair.baken.ui.theme.LettaDimens

/** The mailbox folders defined by the mailbox v1 contract. */
internal enum class MailboxFolder(val label: String) { Inbox("Inbox"), Sent("Sent"), Awaiting("Awaiting") }

/** A context may be opened only when the host has already authorized it. */
@Immutable
private data class MailboxContextLink(val conversationId: String, val label: String = conversationId)

/** Mailbox records and the context links the host has authorized for this viewer. */
@Immutable
internal data class MailboxModuleState(
    val agentId: String,
    val items: List<MailItem>,
    val authorizedContexts: Set<String> = emptySet(),
)

/** Host callbacks. The shared UI never grants access or creates a conversation. */
@Immutable
data class MailboxModuleActions(
    val onOpenConversation: (String) -> Unit = {},
)

internal object MailboxModuleTags {
    const val MODULE = "shell-mailbox-module"
    const val FOLDER_PREFIX = "mailbox-folder-"
    const val ITEM_PREFIX = "mailbox-item-"
    const val THREAD = "mailbox-thread"
    const val CONTEXT_PREFIX = "mailbox-context-"
    fun folder(folder: MailboxFolder) = FOLDER_PREFIX + folder.name.lowercase()
    fun item(msgId: MessageId) = ITEM_PREFIX + msgId.value
    fun context(conversationId: ConversationId) = CONTEXT_PREFIX + conversationId.value
}

/**
 * The mailbox's mountable shared shell module. Items are isolated to [MailboxModuleState.agentId]
 * before folder or thread selection, so an aggregate host cannot expose another agent's mail.
 */
@Composable
internal fun MailboxModule(state: MailboxModuleState, actions: MailboxModuleActions, modifier: Modifier = Modifier) {
    var folder by remember(state.agentId) { mutableStateOf(MailboxFolder.Inbox) }
    var selected by remember(state.agentId) { mutableStateOf<MailItem?>(null) }
    val agentItems = remember(state.agentId, state.items) { state.items.filter { it.involves(AgentId(state.agentId)) } }
    val items = remember(state.agentId, agentItems, folder) {
        val answered = agentItems.mapNotNull { item -> item.replyTo?.let { item.fromAgentId to it } }.toSet()
        agentItems.filter { item ->
            when (folder) {
                MailboxFolder.Inbox -> item.toAgentId == state.agentId
                MailboxFolder.Sent -> item.fromAgentId == state.agentId
                MailboxFolder.Awaiting ->
                    item.fromAgentId == state.agentId &&
                        (item.toAgentId to item.msgId) !in answered
            }
        }.sortedByDescending(MailItem::seq)
    }
    val thread = selected?.let { agentItems.threadWith(it) }?.takeIf { it.isNotEmpty() }
    Column(modifier.fillMaxSize().testTag(MailboxModuleTags.MODULE)) {
        if (thread == null) {
            FolderBar(folder) { folder = it; selected = null }
            LocalMailboxRefresh.current?.let { refresh ->
                TextButton(onClick = refresh) { Text(if (LocalMailboxLoadFailed.current) "Retry mail" else "Refresh mail") }
            }
            MailboxList(items) { selected = it }
        } else {
            ThreadExchange(thread, state.authorizedContexts, actions, onBack = { selected = null })
        }
    }
}

private fun MailItem.involves(agentId: AgentId): Boolean =
    fromAgentId == agentId.value || toAgentId == agentId.value

/** A thread is only its two participants' records, never an unrelated reused thread id. */
private fun List<MailItem>.threadWith(selected: MailItem): List<MailItem> = filter {
    it.threadId == selected.threadId &&
        setOf(it.fromAgentId, it.toAgentId) == setOf(selected.fromAgentId, selected.toAgentId)
}

@Composable
private fun FolderBar(selected: MailboxFolder, onSelect: (MailboxFolder) -> Unit) {
    Row(
        Modifier.fillMaxWidth().selectableGroup().padding(LettaDimens.Space.sm),
        horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.xs),
    ) {
        MailboxFolder.entries.forEach { folder ->
            Tab(
                selected = folder == selected,
                onClick = { if (folder != selected) onSelect(folder) },
                modifier = Modifier.weight(1f).testTag(MailboxModuleTags.folder(folder)),
                selectedContentColor = MaterialTheme.colorScheme.primary,
                unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                text = { Text(folder.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            )
        }
    }
}

@Composable
private fun MailboxList(items: List<MailItem>, onOpenThread: (MailItem) -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(horizontal = LettaDimens.Space.md),
    ) {
        if (items.isEmpty()) Text("No messages", color = MaterialTheme.colorScheme.onSurfaceVariant)
        items.groupBy { it.threadId to setOf(it.fromAgentId, it.toAgentId) }.values.forEach { messages ->
            val item = messages.maxBy(MailItem::seq)
            Column(
                Modifier.fillMaxWidth()
                    .lettaClickable(Role.Button, "Open thread", shape = MaterialTheme.shapes.medium) { onOpenThread(item) }
                    .padding(vertical = LettaDimens.Space.sm)
                    .testTag(MailboxModuleTags.item(MessageId(item.msgId))),
            ) {
                val participants = if (item.fromAgentId == item.toAgentId) {
                    item.fromAgentId
                } else {
                    "${item.fromAgentId} -> ${item.toAgentId}"
                }
                Text(participants, style = MaterialTheme.typography.titleSmall)
                Text(item.body, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                Text(
                    item.state,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun ThreadExchange(
    items: List<MailItem>,
    authorizedContexts: Set<String>,
    actions: MailboxModuleActions,
    onBack: () -> Unit,
) {
    Column(Modifier.fillMaxSize().testTag(MailboxModuleTags.THREAD)) {
        TextButton(onClick = onBack) { Text("Back") }
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState())
                .padding(horizontal = LettaDimens.Space.md),
        ) {
            items.sortedBy(MailItem::seq).forEach { item ->
                Column(Modifier.fillMaxWidth().padding(vertical = LettaDimens.Space.sm)) {
                    Text("${item.fromAgentId} -> ${item.toAgentId}", style = MaterialTheme.typography.labelMedium)
                    Text(item.body)
                    ContextLinks(item, authorizedContexts, actions)
                }
            }
        }
    }
}

@Composable
private fun ContextLinks(item: MailItem, authorizedContexts: Set<String>, actions: MailboxModuleActions) {
    listOfNotNull(item.originConversationId, item.handlingConversationId)
        .distinct()
        .filter { it in authorizedContexts }
        .forEach { conversationId ->
            TextButton(
                onClick = { actions.onOpenConversation(conversationId) },
                modifier = Modifier.testTag(MailboxModuleTags.context(ConversationId(conversationId))),
            ) {
                Text("Open context")
            }
        }
}

/** A host provides the mailbox module wherever its workspace layout places [ShellViews.MAILBOX]. */
internal val LocalMailboxModule = staticCompositionLocalOf<MailboxModuleState?> { null }
internal val LocalMailboxModuleActions = staticCompositionLocalOf { MailboxModuleActions() }
private val LocalMailboxRefresh = staticCompositionLocalOf<(() -> Unit)?> { null }
private val LocalMailboxLoadFailed = staticCompositionLocalOf { false }

@Composable
private fun ProvideMailboxModule(
    state: MailboxModuleState?,
    actions: MailboxModuleActions = MailboxModuleActions(),
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(
        LocalMailboxModule provides state,
        LocalMailboxModuleActions provides actions,
        content = content,
    )
}

/**
 * Loads exactly the selected agent's bounded mailbox folders from the host RPC. The host remains
 * the authorization boundary; failures retain no prior agent's records and expose no local cache.
 */
@Composable
internal fun ProvideAdminRpcMailboxModule(
    agentId: AgentId?,
    client: AdminRpcMailboxClient?,
    authorizedContexts: Set<String> = emptySet(),
    actions: MailboxModuleActions = MailboxModuleActions(),
    content: @Composable () -> Unit,
) {
    var state by remember(agentId, client, authorizedContexts) {
        mutableStateOf<MailboxModuleState?>(null)
    }
    var revision by remember(agentId, client, authorizedContexts) { mutableStateOf(0) }
    var failed by remember(agentId, client, authorizedContexts) { mutableStateOf(false) }
    LaunchedEffect(agentId, client, authorizedContexts, revision) {
        if (agentId == null || client == null) return@LaunchedEffect
        try {
            val items = MailboxFolder.entries.flatMap { folder ->
                client.list(agentId, folder.toRpcFolder(), limit = 100)
            }.distinctBy { item ->
                listOf(item.seq, item.msgId, item.fromAgentId, item.toAgentId)
            }
            state = MailboxModuleState(agentId.value, items, authorizedContexts)
            failed = false
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
            if (state == null) state = MailboxModuleState(agentId.value, emptyList(), authorizedContexts)
        }
    }
    CompositionLocalProvider(LocalMailboxRefresh provides { revision++ }, LocalMailboxLoadFailed provides failed) {
        ProvideMailboxModule(state, actions, content)
    }
}

private fun MailboxFolder.toRpcFolder(): RpcMailboxFolder = when (this) {
    MailboxFolder.Inbox -> RpcMailboxFolder.INBOX
    MailboxFolder.Sent -> RpcMailboxFolder.SENT
    MailboxFolder.Awaiting -> RpcMailboxFolder.AWAITING
}

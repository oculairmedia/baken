package ca.oculair.baken.desktop.commands

import ca.oculair.baken.data.chat.runtime.ChatConversationSummary
import ca.oculair.baken.data.session.SessionRepositoryGraph
import ca.oculair.baken.data.transport.appserver.AppServerSlashCommandApi
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.data.chat.routing.SlashCommandBinding

/** The current desktop graph and focused conversation, captured again for each command. */
internal class DesktopSlashCommandBinding(
    private val graph: () -> SessionRepositoryGraph,
    private val conversation: () -> ChatConversationSummary?,
    private val isCurrent: () -> Boolean,
) : SlashCommandBinding {
    override fun capture(): Pair<AppServerSlashCommandApi, AppServerRuntimeScope>? {
        if (!isCurrent()) return null
        val chat = conversation() ?: return null
        val api = graph().slashCommands
        val agent = chat.agentId
        return if (api != null && agent != null) api to AppServerRuntimeScope(agent, chat.id) else null
    }
}

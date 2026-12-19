package ca.oculair.baken.web.data

import ca.oculair.baken.data.chat.branch.ConversationForkGateway
import ca.oculair.baken.data.chat.recompile.ConversationRecompileGateway
import ca.oculair.baken.data.chat.runtime.ChatConversationStore
import ca.oculair.baken.data.chat.runtime.ChatGateway
import ca.oculair.baken.data.chat.runtime.ChatGatewayExtras
import ca.oculair.baken.data.chat.runtime.ConversationSummaryGateway
import ca.oculair.baken.data.repository.appserver.AppServerConversationAdmin
import ca.oculair.baken.data.repository.appserver.AppServerLocalAdminGateway
import ca.oculair.baken.data.repository.conversationChanges
import ca.oculair.baken.data.timeline.TimelineTransport
import ca.oculair.baken.data.model.process.ProcessId
import ca.oculair.baken.data.transport.appserver.AgentTaskResolver
import ca.oculair.baken.data.transport.appserver.stopBackgroundProcess
import ca.oculair.baken.data.transport.api.IChannelTransport

/**
 * A ws:// session as a [ChatGateway] for the shared conversation owner: its timeline, and the
 * shared App Server conversation commands ([AppServerConversationAdmin], the ones desktop's App
 * Server gateway answers with). The session graph's channel supplies conversation pushes to the
 * shared list owner. Over Iroh the session's shared Iroh chat gateway serves instead.
 */
internal class SessionChatGateway(
    admin: AppServerLocalAdminGateway,
    timeline: TimelineTransport,
    channel: IChannelTransport,
    client: ca.oculair.baken.data.transport.appserver.AppServerClient,
    /** Names an agent-task row's child agent, so its stop reaches `subagent_stop`; null fails such a stop clearly. */
    agentTaskResolver: AgentTaskResolver? = null,
) :
    ChatGateway,
    TimelineTransport by timeline,
    ChatConversationStore by AppServerConversationAdmin(admin),
    ChatGatewayExtras by AppServerConversationAdmin(admin),
    ConversationSummaryGateway by AppServerConversationAdmin(admin),
    ConversationForkGateway by AppServerConversationAdmin(admin),
    ConversationRecompileGateway by AppServerConversationAdmin(admin) {
    override val deviceStatuses = channel.deviceStatuses
    override val stopBackgroundProcess: suspend (ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope, String) -> Unit =
        { runtime, id ->
            client.stopBackgroundProcess(
                runtime, ProcessId(id), channel.deviceStatuses.value, agentTaskResolver,
            )
        }
    override val conversationChanges = channel.conversationChanges()
}

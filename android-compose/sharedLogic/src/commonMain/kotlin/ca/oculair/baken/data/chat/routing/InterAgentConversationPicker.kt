package ca.oculair.baken.data.chat.routing

import ca.oculair.baken.data.lanes.ConversationLane
import ca.oculair.baken.data.lanes.ConversationPurpose
import ca.oculair.baken.data.messaging.IrohAgentMessageRouter
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.repository.api.IConversationRepository

/**
 * Finds the default inbox using the same lane lookup as the receiver.
 * The repository supplies a windowed list, so an inbox outside that window is not seen.
 */
suspend fun pickOtherAgentConversation(
    repo: IConversationRepository,
    agentId: AgentId,
): String? {
    return runCatching {
        IrohAgentMessageRouter.pickLane(
            repo.listConversationsForAgent(agentId), "inbox",
        )?.takeIf { it.agentId == agentId && ConversationLane.fromTags(it.tags).purpose == ConversationPurpose.INBOX }?.id?.value
    }.getOrNull()
}

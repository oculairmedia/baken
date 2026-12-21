package ca.oculair.baken.data.chat.runtime

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.Conversation
import ca.oculair.baken.util.runCatchingCancellable

/** A superseded request cannot create, publish, or reject another agent's conversation. */
suspend fun createFocusedConversation(
    agent: AgentId,
    isCurrent: () -> Boolean,
    create: suspend () -> Conversation,
    wrongOwner: () -> Nothing,
): Conversation? {
    if (!isCurrent()) return null
    val created = create()
    if (!isCurrent()) return null
    if (created.agentId != agent) wrongOwner()
    return created
}

/**
 * Replace an unsent chat on its original gateway. Cleanup is best effort, but can suspend:
 * revalidate the owner before creating and before publishing the conversation.
 */
suspend fun <T> T.replaceUnsentChat(
    agent: AgentId,
    isCurrent: () -> Boolean,
    takeUnsent: () -> String?,
    publish: (Conversation) -> Unit,
): Throwable? where T : ChatGateway, T : ChatGatewayExtras = runCatchingCancellable {
    if (isCurrent()) {
        takeUnsent()?.let { runCatchingCancellable { deleteConversation(it) } }
        createFocusedConversation(
            agent, isCurrent, { createConversation(agent.value) },
            wrongOwner = { error("Created conversation belongs to another agent") },
        )?.let(publish)
    }
}.exceptionOrNull()

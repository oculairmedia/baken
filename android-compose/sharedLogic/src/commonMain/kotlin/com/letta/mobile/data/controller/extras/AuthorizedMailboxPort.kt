package com.letta.mobile.data.controller.extras

import com.letta.mobile.data.mailbox.MailItem

/**
 * Authorized host boundary for an agent's mailbox. Implementations must reject
 * cross-agent access; the external tool never receives unrestricted store access.
 */
interface AuthorizedMailboxPort {
    suspend fun list(agentId: String, folder: String, beforeSeq: Long?, limit: Int): List<MailItem>
    suspend fun read(agentId: String, msgId: String, fromAgentId: String): MailItem?
    suspend fun claim(agentId: String, msgId: String, fromAgentId: String, handlingConversationId: String): Boolean
}

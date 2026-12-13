package com.letta.mobile.data.controller.extras

import com.letta.mobile.data.mailbox.MailItem

/**
 * Authorized host boundary for an agent's mailbox. Implementations must reject
 * cross-agent access; the external tool never receives unrestricted store access.
 */
interface AuthorizedMailboxPort {
    /** Lists [agentId]'s `inbox`, `sent` or `awaiting` folder newest first, below [beforeSeq] when set. */
    suspend fun list(agentId: String, folder: String, beforeSeq: Long?, limit: Int): List<MailItem>

    /** Reads one message [agentId] sent or received, or null when it is not a participant. */
    suspend fun read(agentId: String, msgId: String, fromAgentId: String): MailItem?

    /** Claims an inbox message for [handlingConversationId]; true when that conversation now holds it. */
    suspend fun claim(agentId: String, msgId: String, fromAgentId: String, handlingConversationId: String): Boolean
}

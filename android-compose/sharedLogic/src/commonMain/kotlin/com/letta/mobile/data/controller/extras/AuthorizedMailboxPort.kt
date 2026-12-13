package com.letta.mobile.data.controller.extras

import com.letta.mobile.data.mailbox.MailboxParticipant
import com.letta.mobile.data.mailbox.MailboxMessageId
import com.letta.mobile.data.mailbox.MailboxContextId
import com.letta.mobile.data.mailbox.MailItem

/**
 * Authorized host boundary for an agent's mailbox. Implementations must reject
 * cross-agent access; the external tool never receives unrestricted store access.
 */
interface AuthorizedMailboxPort {
    /** Lists a bounded page of the caller's folder, excluding the cursor item. */
    suspend fun list(agentId: MailboxParticipant, folder: String, beforeSeq: Long?, limit: Int): List<MailItem>

    /** Reads a sender-scoped message if the caller participates in the exchange. */
    suspend fun read(agentId: MailboxParticipant, msgId: MailboxMessageId, fromAgentId: MailboxParticipant): MailItem?

    /** Reserves the recipient's message for one authorized handling conversation. */
    suspend fun claim(
        agentId: MailboxParticipant,
        msgId: MailboxMessageId,
        fromAgentId: MailboxParticipant,
        handlingConversationId: MailboxContextId,
    ): Boolean
}

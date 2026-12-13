package com.letta.mobile.cli.commands.a2a

import com.letta.mobile.data.mailbox.MailboxDispatchPolicy
import com.letta.mobile.data.mailbox.MailboxInboundMessage
import com.letta.mobile.data.mailbox.MailboxMessageKey
import com.letta.mobile.data.mailbox.MailboxWakePort
import com.letta.mobile.data.transport.iroh.IrohAgentMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal fun MailboxMessageKey.notice(timestamp: Long) = IrohAgentMessage(
    fromAgentId = senderAgentId,
    toAgentId = recipientAgentId,
    body = "You have unread mailbox messages. Use agent_mailbox to check your inbox when convenient.",
    msgId = msgId,
    ts = timestamp,
)

/**
 * Host-side mailbox dispatch entrypoint. A host-provided [wakePort] owns explicit authorization and
 * an atomic non-interrupting wake claim; without that capability, stored mail remains pending.
 */
internal class MailboxWakeCoordinator(
    private val scope: CoroutineScope,
    wakePort: MailboxWakePort,
) {
    private val policy = MailboxDispatchPolicy(wakePort)

    fun onMailboxStored(message: MailboxInboundMessage) {
        scope.launch { policy.onStored(message.key()) }
    }

    fun onSafeBoundary(message: MailboxInboundMessage) {
        scope.launch { policy.onSafeBoundary(message.key()) }
    }

    private fun MailboxInboundMessage.key() = MailboxMessageKey(toAgentId, fromAgentId, msgId)
}

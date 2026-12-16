package com.letta.mobile.cli.commands

import com.letta.mobile.data.mailbox.MailboxDispatchPolicy
import com.letta.mobile.data.mailbox.MailboxInboundMessage
import com.letta.mobile.data.mailbox.MailboxMessageKey
import com.letta.mobile.data.mailbox.MailboxWakePort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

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

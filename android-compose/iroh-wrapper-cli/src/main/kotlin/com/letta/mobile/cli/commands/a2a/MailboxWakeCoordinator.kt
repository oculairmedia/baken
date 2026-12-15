package com.letta.mobile.cli.commands.a2a

import com.letta.mobile.data.controller.extras.AuthorizedMailboxPort
import com.letta.mobile.data.mailbox.MailboxContextId
import com.letta.mobile.data.mailbox.MailboxDispatchPolicy
import com.letta.mobile.data.mailbox.MailboxInboundMessage
import com.letta.mobile.data.mailbox.MailboxMessageId
import com.letta.mobile.data.mailbox.MailboxMessageKey
import com.letta.mobile.data.mailbox.MailboxParticipant
import com.letta.mobile.data.mailbox.MailboxWakePort
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.AgentIdNamespace
import com.letta.mobile.data.node.placement.AgentPlacementGate
import com.letta.mobile.data.node.placement.InputAdmission
import com.letta.mobile.data.transport.iroh.IrohAgentMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

internal fun MailboxMessageKey.notice(timestamp: Long) = IrohAgentMessage(
    fromAgentId = senderAgentId,
    toAgentId = recipientAgentId,
    body = "You have unread mailbox messages. Use agent_mailbox to check your inbox when convenient.",
    msgId = msgId,
    ts = timestamp,
)

/** Check the live writer again at asynchronous boundaries after the mailbox receipt. */
internal class MailboxWakePlacement {
    @Volatile
    var gate: AgentPlacementGate = AgentPlacementGate.Open

    /** Claims mutate the recipient's mailbox. Reads stay on the original authorized port. */
    fun guardClaims(port: AuthorizedMailboxPort): AuthorizedMailboxPort = object : AuthorizedMailboxPort by port {
        override suspend fun claim(
            agentId: MailboxParticipant,
            msgId: MailboxMessageId,
            fromAgentId: MailboxParticipant,
            handlingConversationId: MailboxContextId,
        ): Boolean {
            val key = MailboxMessageKey(agentId.value, fromAgentId.value, msgId.value)
            if (!permits(key)) return false
            currentCoroutineContext().ensureActive()
            return port.claim(agentId, msgId, fromAgentId, handlingConversationId)
        }
    }

    suspend fun permits(key: MailboxMessageKey): Boolean = try {
        gate.admission(AgentId(AgentIdNamespace.normalizeToBareId(key.recipientAgentId))) == InputAdmission.Admit
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }
}

/**
 * Host-side mailbox dispatch entrypoint. A host-provided [wakePort] owns explicit authorization and
 * an atomic non-interrupting wake claim; without that capability, stored mail remains pending.
 */
internal class MailboxWakeCoordinator(
    private val scope: CoroutineScope,
    wakePort: MailboxWakePort,
    private val placement: MailboxWakePlacement = MailboxWakePlacement(),
) {
    private val policy = MailboxDispatchPolicy(wakePort)

    fun onMailboxStored(message: MailboxInboundMessage) {
        val key = message.key()
        scope.launch { if (placement.permits(key)) policy.onStored(key) }
    }

    fun onSafeBoundary(message: MailboxInboundMessage) {
        val key = message.key()
        scope.launch { if (placement.permits(key)) policy.onSafeBoundary(key) }
    }

    private fun MailboxInboundMessage.key() = MailboxMessageKey(toAgentId, fromAgentId, msgId)
}

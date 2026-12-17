package com.letta.mobile.cli.commands.a2a

import com.letta.mobile.data.controller.AppServerController
import com.letta.mobile.data.controller.extras.AuthorizedMailboxPort
import com.letta.mobile.data.mailbox.MailboxContextId
import com.letta.mobile.data.mailbox.MailboxDispatchPolicy
import com.letta.mobile.data.mailbox.MailboxInboundMessage
import com.letta.mobile.data.mailbox.MailboxMessageId
import com.letta.mobile.data.mailbox.MailboxMessageKey
import com.letta.mobile.data.mailbox.MailboxParticipant
import com.letta.mobile.data.mailbox.MailboxWakePort
import com.letta.mobile.data.messaging.AgentMessageClientId
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.AgentIdNamespace
import com.letta.mobile.data.node.placement.AgentPlacementGate
import com.letta.mobile.data.node.placement.InputAdmission
import com.letta.mobile.data.runtime.TurnInputAcknowledgementListener
import com.letta.mobile.data.transport.iroh.IrohAgentMessage
import com.letta.mobile.runtime.BackendId
import com.letta.mobile.runtime.ConversationId
import com.letta.mobile.runtime.RuntimeId
import com.letta.mobile.runtime.TurnCommand
import com.letta.mobile.runtime.TurnInput
import com.letta.mobile.util.Telemetry
import com.letta.mobile.util.attr
import com.letta.mobile.util.runCatchingCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

internal fun MailboxMessageKey.notice(timestamp: Long) = IrohAgentMessage(
    fromAgentId = senderAgentId,
    toAgentId = recipientAgentId,
    body = "You have unread mailbox messages. Use agent_mailbox to check your inbox when convenient.",
    msgId = msgId,
    ts = timestamp,
)

/** The engine command that carries [notice] into [conversation]; the client id keeps its a2a provenance. */
internal fun noticeTurnCommand(notice: IrohAgentMessage, conversation: String) = TurnCommand(
    backendId = BackendId(NOTICE_BACKEND),
    runtimeId = RuntimeId("$NOTICE_BACKEND:${notice.toAgentId}:$conversation"),
    agentId = AgentId(notice.toAgentId),
    conversationId = ConversationId(conversation),
    input = TurnInput.UserMessage(
        localMessageId = AgentMessageClientId.encode(notice.msgId, notice.fromAgentId, notice.toAgentId),
        text = notice.body,
    ),
)

/**
 * Runs [notice] as one turn of [controller]'s engine, so the notification holds a lease, passes the
 * engine's placement check and stays in the host's turn ledger until the App Server settles it.
 * The runtime is started first and [permits] is asked again once it is ready, because placement can
 * move while the runtime starts; the engine then finds the runtime cached and sends the input.
 * Returns whether the App Server accepted the input; the turn itself keeps running in [scope]. A
 * refused, failed or busy turn returns false and leaves the stored mail pending.
 */
internal suspend fun runNoticeTurn(
    scope: CoroutineScope,
    controller: AppServerController,
    notice: IrohAgentMessage,
    conversation: String,
    permits: suspend () -> Boolean,
): Boolean {
    if (!noticeRuntimeReady(controller, notice, conversation) || !permits()) return false
    val accepted = CompletableDeferred<Boolean>()
    val turn = scope.launch(TurnInputAcknowledgementListener { ack -> accepted.complete(ack.accepted) }) {
        runCatchingCancellable { controller.runTurn(noticeTurnCommand(notice, conversation)).collect() }
            .onFailure { failure ->
                Telemetry.event(
                    "A2aHost", "a2a.notice_turn_failed",
                    "msgId" attr notice.msgId,
                    "error" attr (failure::class.simpleName ?: "Throwable"),
                    level = Telemetry.Level.WARN,
                )
            }
    }
    // A turn that ends, fails or never runs without an acknowledgement delivered nothing.
    turn.invokeOnCompletion { accepted.complete(false) }
    return accepted.await()
}

/** Starts the notice's runtime and checks that the App Server bound the exact agent and conversation. */
private suspend fun noticeRuntimeReady(
    controller: AppServerController,
    notice: IrohAgentMessage,
    conversation: String,
): Boolean = runCatchingCancellable {
    controller.startRuntime(
        AgentId(notice.toAgentId), ConversationId(conversation),
        recoverApprovals = false, forceDeviceStatus = false,
    ).scope.let { it.agentId == notice.toAgentId && it.conversationId == conversation }
}.getOrDefault(false)

private const val NOTICE_BACKEND = "mailbox-notice"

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

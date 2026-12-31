package ca.oculair.baken.data.controller.node.iroh.voice.v2.turn

import ca.oculair.baken.data.controller.node.iroh.voice.v2.core.VoiceV2Refusal
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.transport.appserver.AppServerClient
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerInputMessage
import ca.oculair.baken.data.transport.appserver.AppServerInputPayload
import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.data.voice.host.HostVoiceErrorCode
import ca.oculair.baken.data.voice.host.v2.base.VoiceTurnId
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** One thing a voice turn's agent said while it ran. */
internal sealed interface VoiceReply {
    /** More of the agent's reply text, in order. The person's conversation: never log or keep it. */
    class Text(val text: String, val reset: Boolean = false) : VoiceReply {
        override fun toString(): String = "Text(chars=${text.length})"
    }

    /** The turn ended; [failed] says whether the agent's run ended in an error. */
    class Finished(val failed: Boolean) : VoiceReply {
        override fun toString(): String = "Finished(failed=$failed)"
    }
}

/**
 * Starts a turn in an agent's conversation on the host and streams the agent's reply back. This is the canonical path:
 * the input goes to the App Server like any client's, so the turn is the conversation's own (journaled, fanned out to
 * every viewer, visible in the chat) and nothing about a voice turn lives in a store of its own.
 */
internal fun interface VoiceTurns {
    /**
     * Sends [text] as the next user message of [conversation] (an agent's) under the turn [id], and emits the agent's reply
     * as it streams, ending with [VoiceReply.Finished]. The flow is cold: collecting sends the input; cancelling the
     * collector stops listening (the turn itself stays the conversation's and runs on). Refused with
     * `voice.busy` when the App Server will not take the input, `voice.upstream_unreachable` when it cannot be asked.
     */
    fun submit(agent: AgentId, conversation: ConversationId, id: VoiceTurnId, text: String): Flow<VoiceReply>
}

/**
 * [VoiceTurns] over the App Server client and the host's raw runtime frames ([frames], the controller's
 * `observeRuntimeFrames`). Frames are subscribed before the input is sent, so no early reply is missed, and only this
 * turn's own frames count ([OwnTurn]): another turn of the same conversation (a finished call's journal entry, still running
 * when a redialled call delegates, or the person typing) neither answers nor ends it.
 */
internal class AppServerVoiceTurns(
    private val client: AppServerClient,
    private val frames: Flow<AppServerReceivedFrame>,
    private val requestId: () -> String = { "voice-${UUID.randomUUID()}" },
) : VoiceTurns {
    override fun submit(agent: AgentId, conversation: ConversationId, id: VoiceTurnId, text: String): Flow<VoiceReply> = flow {
        val runtime = AppServerRuntimeScope(agentId = agent.value, conversationId = conversation.value)
        val request = requestId()
        val steering = kotlin.coroutines.coroutineContext[VoiceSteering]
        val chain = VoiceTurnChain(OwnTurn(request, id.value))
        coroutineScope {
            // Keep listening for a late queue item during bounded cancellation cleanup.
            val listening = launch(NonCancellable, start = CoroutineStart.UNDISPATCHED) {
                frames.filter { it.frame.runtime?.isSameConversation(runtime) == true }.collect { received ->
                    if (chain.receive(received.frame, ::read)) steering?.start { update -> steer(runtime, chain, update) }
                }
            }
            var withdrawing = false
            try {
                send(runtime, request, id, text)
                for (reply in chain.replies) {
                    emit(reply)
                    if (reply is VoiceReply.Finished) break
                }
            } catch (cancelled: CancellationException) {
                steering?.completedBeforeAck = chain.hasAnswer()
                withdrawing = true
                launch(NonCancellable, start = CoroutineStart.UNDISPATCHED) {
                    try {
                        withdraw(runtime, chain, steering?.explicitStop == true)
                    } finally {
                        listening.cancel()
                    }
                }
                throw cancelled
            } finally {
                steering?.close()
                if (!withdrawing) listening.cancel()
            }
        }
    }

    private suspend fun steer(runtime: AppServerRuntimeScope, chain: VoiceTurnChain, text: String): Boolean {
        val request = requestId()
        val message = VoiceTurnId("voice-update-${UUID.randomUUID()}")
        if (!chain.expect(request, message.value)) return false
        try {
            send(runtime, request, message, text)
            return true
        } catch (failure: VoiceV2Refusal) {
            if (currentCoroutineContext().isActive) chain.failed(request)
            throw failure
        }
    }

    private suspend fun withdraw(runtime: AppServerRuntimeScope, chain: VoiceTurnChain, explicit: Boolean) {
        val handled = mutableSetOf<OwnTurn>()
        withTimeoutOrNull(60_000) {
            do {
                chain.stops(explicit).filter { handled.add(it) }.forEach { own ->
                    launch(start = CoroutineStart.UNDISPATCHED) { runCatching { stop(runtime, own) } }
                }
                if (!chain.withdrawing()) break
                chain.changes.receive()
            } while (true)
        }
    }

    private suspend fun send(runtime: AppServerRuntimeScope, request: String, id: VoiceTurnId, text: String) {
        val command = AppServerCommand.Input(
            requestId = request,
            runtime = runtime,
            payload = AppServerInputPayload.CreateMessage(
                messages = listOf(AppServerInputMessage.userText(text, clientMessageId = id.value)),
            ),
        )
        val accepted = runCatching { client.inputAwaitingAcceptance(command).accepted }
        // A cancellation passes through; any other failure is an App Server that could not be asked.
        accepted.exceptionOrNull()?.let { failure -> if (failure is CancellationException) throw failure }
        val refusal = when (accepted.getOrNull()) {
            true -> null
            false -> HostVoiceErrorCode.BUSY
            null -> HostVoiceErrorCode.UPSTREAM_UNREACHABLE
        }
        refusal?.let { throw VoiceV2Refusal(it) }
    }

    /**
     * Stops [own] and nothing else: its run when it is running, its queue item while it still waits behind another turn (the
     * journal's, say), which keeps running.
     */
    private suspend fun stop(runtime: AppServerRuntimeScope, own: OwnTurn) {
        val item = own.queueItem
        when {
            own.started && own.runId != null -> client.abort(AppServerCommand.AbortMessage(runtime, requestId(), own.runId))
            item != null -> client.removeQueueItem(AppServerCommand.RemoveQueueItem(requestId(), runtime, item))
        }
    }

    private fun AppServerRuntimeScope.isSameConversation(other: AppServerRuntimeScope): Boolean =
        agentId == other.agentId && conversationId == other.conversationId

    /** The reply a frame carries: assistant text, the turn's end, or null for anything else. */
    private fun read(frame: AppServerInboundFrame): VoiceReply? = when (frame) {
        is AppServerInboundFrame.StreamDelta ->
            if (frame.subagentId == null) assistantText(frame.delta)?.let { VoiceReply.Text(it) } else null
        is AppServerInboundFrame.TurnFinished -> VoiceReply.Finished(failed = frame.error != null)
        else -> null
    }

    private fun assistantText(delta: JsonElement): String? {
        val body = delta as? JsonObject ?: return null
        if ((body["message_type"] as? JsonPrimitive)?.contentOrNull != ASSISTANT_MESSAGE) return null
        return textOf(body["content"]) ?: textOf(body["text"])
    }

    private fun textOf(element: JsonElement?): String? = when (element) {
        is JsonPrimitive -> element.contentOrNull
        is JsonArray -> element.joinToString("") { part -> textPart(part).orEmpty() }.takeIf { it.isNotEmpty() }
        else -> null
    }

    /** The text of one content part of type `text`, or null. */
    private fun textPart(part: JsonElement): String? {
        val body = (part as? JsonObject)?.takeIf { (it["type"] as? JsonPrimitive)?.contentOrNull == "text" } ?: return null
        return (body["text"] as? JsonPrimitive)?.contentOrNull
    }

    private companion object {
        const val ASSISTANT_MESSAGE = "assistant_message"
    }
}

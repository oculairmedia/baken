package com.letta.mobile.data.controller.node.iroh.voice.v2.turn

import com.letta.mobile.data.controller.node.iroh.voice.v2.core.VoiceV2Refusal
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.transport.appserver.AppServerClient
import com.letta.mobile.data.transport.appserver.AppServerCommand
import com.letta.mobile.data.transport.appserver.AppServerInboundFrame
import com.letta.mobile.data.transport.appserver.AppServerInputMessage
import com.letta.mobile.data.transport.appserver.AppServerInputPayload
import com.letta.mobile.data.transport.appserver.AppServerReceivedFrame
import com.letta.mobile.data.transport.appserver.AppServerRuntimeScope
import com.letta.mobile.data.transport.appserver.AppServerStopReason
import com.letta.mobile.data.transport.appserver.AppServerTurnBoundary
import com.letta.mobile.data.controller.node.iroh.voice.v2.core.VoiceV2Failure
import com.letta.mobile.data.voice.host.v2.base.VoiceTurnId
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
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
    class Text(val text: String) : VoiceReply {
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
internal interface VoiceTurns {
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
 * `observeRuntimeFrames`). Frames are subscribed before the input is sent, so no early reply is missed.
 *
 * The reply is the voice turn's OWN run, never whatever the conversation says next (letta-mobile-jmi80.9): the input
 * carries the client message id `voice-<turn id>`, and the App Server's `update_loop_status` reports which run consumed
 * which client message ids (`client_message_ids_by_run_id`). Only stream deltas and `turn_finished` of a run bound to
 * this input are followed; a run bound only to other ids (a person typing into the same conversation, a queued turn
 * ahead of this one) is foreign and skipped. Frames of a run not yet bound are held until the binding arrives (the App
 * Server sends it before the run's first delta, but order across lanes is not guaranteed), then replayed or dropped. A
 * run bound to this input that pauses for an approval and continues as a new run (one client message id, several runs)
 * keeps streaming: every run the input's id is bound to counts, and the turn ends on the first terminal `turn_finished`
 * (or terminal `stop_reason`) of one of them.
 */
internal class AppServerVoiceTurns(
    private val client: AppServerClient,
    private val frames: Flow<AppServerReceivedFrame>,
    private val requestId: () -> String = { "voice-${UUID.randomUUID()}" },
    /** Makes sure the App Server runs the conversation's runtime before input is sent (the controller's `startRuntime`). */
    private val ensureRuntime: suspend (AgentId, ConversationId) -> Unit = { _, _ -> },
) : VoiceTurns {
    override fun submit(agent: AgentId, conversation: ConversationId, id: VoiceTurnId, text: String): Flow<VoiceReply> = flow {
        val runtime = AppServerRuntimeScope(agentId = agent.value, conversationId = conversation.value)
        val replies = Channel<VoiceReply>(Channel.UNLIMITED)
        val follower = RunFollower(clientMessageIdOf(id))
        coroutineScope {
            val listening = launch(start = CoroutineStart.UNDISPATCHED) {
                frames.filter { it.frame.runtime?.let { scope -> scope.agentId == runtime.agentId && scope.conversationId == runtime.conversationId } == true }
                    .collect { received ->
                        for (reply in follower.accept(received.frame)) {
                            replies.trySend(reply)
                            if (reply is VoiceReply.Finished) {
                                replies.close()
                                return@collect
                            }
                        }
                    }
            }
            try {
                ensureRuntime(agent, conversation)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (expectedFailure: Exception) {
                throw VoiceV2Refusal(VoiceV2Failure.UPSTREAM_UNREACHABLE)
            }
            send(runtime, id, text)
            for (reply in replies) {
                emit(reply)
                if (reply is VoiceReply.Finished) break
            }
            listening.cancel()
        }
    }

    /**
     * Follows the runs bound to one client message id through one conversation's frames. Single-threaded: only the
     * collector of one turn calls it.
     */
    private inner class RunFollower(private val own: String) {
        private val ownRuns = HashSet<String>()
        private val foreignRuns = HashSet<String>()
        private val held = LinkedHashMap<String, MutableList<AppServerInboundFrame>>()
        private var heldFrames = 0
        private var finished = false

        fun accept(frame: AppServerInboundFrame): List<VoiceReply> {
            if (finished) return emptyList()
            if (frame is AppServerInboundFrame.UpdateLoopStatus) return bind(frame.loopStatus.clientMessageIdsByRunId)
            val run = runOf(frame) ?: return emptyList()
            return when {
                run in ownRuns -> listOfNotNull(read(frame))
                run in foreignRuns -> emptyList()
                else -> {
                    hold(run, frame)
                    emptyList()
                }
            }
        }

        private fun bind(mapping: Map<String, List<String>>): List<VoiceReply> {
            val out = ArrayList<VoiceReply>()
            mapping.forEach { (run, ids) ->
                if (run.isBlank() || run in ownRuns || run in foreignRuns) return@forEach
                if (own in ids) ownRuns += run else foreignRuns += run
                val pending = held.remove(run) ?: return@forEach
                heldFrames -= pending.size
                if (run in ownRuns) pending.forEach { frame -> if (!finished) read(frame)?.let(out::add) }
            }
            return out
        }

        private fun hold(run: String, frame: AppServerInboundFrame) {
            if (heldFrames >= MAX_HELD_FRAMES) return
            held.getOrPut(run) { ArrayList() } += frame
            heldFrames++
        }

        /** The reply a frame of an own run carries: assistant text, the turn's end, or null for anything else. */
        private fun read(frame: AppServerInboundFrame): VoiceReply? = when (frame) {
            is AppServerInboundFrame.StreamDelta -> when {
                frame.subagentId != null -> null
                stopReasonOf(frame.delta)?.let(AppServerStopReason::isTerminal) == true ->
                    VoiceReply.Finished(failed = AppServerStopReason.boundaryOf(stopReasonOf(frame.delta)) == AppServerTurnBoundary.Failed)
                else -> assistantText(frame.delta)?.let { VoiceReply.Text(it) }
            }
            is AppServerInboundFrame.TurnFinished -> if (AppServerStopReason.isTerminal(frame.stopReason)) {
                VoiceReply.Finished(failed = frame.error != null || AppServerStopReason.boundaryOf(frame.stopReason) == AppServerTurnBoundary.Failed)
            } else {
                null
            }
            else -> null
        }?.also { if (it is VoiceReply.Finished) finished = true }
    }

    private suspend fun send(runtime: AppServerRuntimeScope, id: VoiceTurnId, text: String) {
        val accepted = try {
            client.inputAwaitingAcceptance(
                AppServerCommand.Input(
                    requestId = requestId(),
                    runtime = runtime,
                    payload = AppServerInputPayload.CreateMessage(
                        messages = listOf(AppServerInputMessage.userText(text, clientMessageId = clientMessageIdOf(id))),
                    ),
                ),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (expectedFailure: Exception) {
            throw VoiceV2Refusal(VoiceV2Failure.UPSTREAM_UNREACHABLE)
        }
        if (!accepted.accepted) throw VoiceV2Refusal(VoiceV2Failure.BUSY)
    }

    private fun assistantText(delta: JsonElement): String? {
        val body = delta as? JsonObject ?: return null
        if ((body["message_type"] as? JsonPrimitive)?.contentOrNull != ASSISTANT_MESSAGE) return null
        return textOf(body["content"]) ?: textOf(body["text"])
    }

    private fun textOf(element: JsonElement?): String? = when (element) {
        is JsonPrimitive -> element.contentOrNull
        is JsonArray -> element.joinToString("") { part ->
            ((part as? JsonObject)?.takeIf { (it["type"] as? JsonPrimitive)?.contentOrNull == "text" }?.get("text") as? JsonPrimitive)?.contentOrNull.orEmpty()
        }.takeIf { it.isNotEmpty() }
        else -> null
    }

    private fun runOf(frame: AppServerInboundFrame): String? = when (frame) {
        is AppServerInboundFrame.TurnFinished -> frame.runId
        is AppServerInboundFrame.StreamDelta -> ((frame.delta as? JsonObject)?.get("run_id") as? JsonPrimitive)?.contentOrNull
        else -> null
    }?.takeIf { it.isNotBlank() }

    private fun stopReasonOf(delta: JsonElement): String? {
        val body = delta as? JsonObject ?: return null
        if ((body["message_type"] as? JsonPrimitive)?.contentOrNull != STOP_REASON) return null
        return (body["stop_reason"] as? JsonPrimitive)?.contentOrNull
    }

    internal companion object {
        private const val ASSISTANT_MESSAGE = "assistant_message"
        private const val STOP_REASON = "stop_reason"

        /** Frames of not-yet-bound runs held at most, across runs; beyond it they are dropped (a binding never came). */
        private const val MAX_HELD_FRAMES = 512

        /**
         * The client message id the voice turn [id]'s input carries: the id itself when it already reads `voice-…` (the
         * contract mints turn ids as `voice-<uuid>`, and the journal turn id is the prompt's client message id), else prefixed.
         */
        fun clientMessageIdOf(id: VoiceTurnId): String = if (id.value.startsWith(PREFIX)) id.value else "$PREFIX${id.value}"

        private const val PREFIX = "voice-"
    }
}

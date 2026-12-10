package com.letta.mobile.data.controller.node.iroh.voice.v2.live

import com.letta.mobile.data.controller.node.iroh.voice.v2.core.VoiceV2Refusal
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.VoiceReply
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.VoiceTurns
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.voice.backend.port.ToolCallId
import com.letta.mobile.data.voice.host.v2.base.VoiceTurnId
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** The phases of the timeline row a delegation shows the person: checking, then ready or failed. */
internal enum class DelegationPhase(val wire: String) { CHECKING("checking"), READY("ready"), FAILED("failed") }

/** How a delegated turn ended: the agent's words, or the host's own code for why there are none. */
internal sealed interface DelegationResult {
    /** The agent's reply, capped. */
    class Text(val text: String) : DelegationResult {
        override fun toString(): String = "Text(chars=${text.length})"
    }

    /** The host code (`voice.busy`, `voice.delegation_timeout`, ...). */
    class Failed(val code: String) : DelegationResult
}

/**
 * The delegation of a model's tool call to the real agent, in the host's own types: one turn at a time to the originating
 * chat, each call id served once, at most [MAX_CALL_IDS] per call. [deliver] gets each call's [DelegationResult] and [status] its
 * timeline phases. Delegated work is a child of [scope] (the relay), not the node.
 */
internal class Delegations(
    private val scope: CoroutineScope,
    private val agent: AgentId,
    private val conversation: ConversationId,
    private val turns: VoiceTurns?,
    private val deliver: suspend (ToolCallId, DelegationResult) -> Unit,
    private val status: suspend (ToolCallId, DelegationPhase) -> Unit,
) {
    private val seen = mutableSetOf<ToolCallId>()
    private var running: Job? = null

    /** Serves [request] for call [id] unless that id was served already; refuses when busy, empty or over the cap. */
    suspend fun request(id: ToolCallId, request: String?) {
        when {
            id in seen -> Unit
            seen.size >= MAX_CALL_IDS -> deliver(id, DelegationResult.Failed(BUSY))
            else -> {
                seen.add(id)
                accept(id, request)
            }
        }
    }

    /** Cancels the running turn, if any. */
    fun cancel() { running?.cancel() }

    private suspend fun accept(id: ToolCallId, request: String?) {
        when {
            running?.isCompleted == false -> deliver(id, DelegationResult.Failed(BUSY))
            request.isNullOrBlank() || request.length > MAX_REQUEST -> deliver(id, DelegationResult.Failed(INVALID_REQUEST))
            else -> running = scope.launch {
                status(id, DelegationPhase.CHECKING)
                val result = run(request)
                deliver(id, result)
                status(id, if (result is DelegationResult.Failed) DelegationPhase.FAILED else DelegationPhase.READY)
            }
        }
    }

    private suspend fun run(text: String): DelegationResult = try {
        withTimeoutOrNull(TIMEOUT_MS) { collectReply(text) } ?: DelegationResult.Failed("voice.delegation_timeout")
    } catch (refusal: VoiceV2Refusal) {
        DelegationResult.Failed(refusal.wire)
    }

    private suspend fun collectReply(text: String): DelegationResult {
        val submitter = turns ?: return DelegationResult.Failed("voice.upstream_unreachable")
        val reply = StringBuilder()
        var finished: VoiceReply.Finished? = null
        submitter.submit(agent, conversation, VoiceTurnId("voice-delegation-${UUID.randomUUID()}"), text)
            .collect { event ->
                when (event) {
                    is VoiceReply.Text -> reply.append(event.text, 0, minOf(event.text.length, MAX_REPLY - reply.length))
                    is VoiceReply.Finished -> finished = event
                }
            }
        // Never cut the final surrogate pair in half when capping the result.
        if (reply.lastOrNull()?.isHighSurrogate() == true) reply.setLength(reply.length - 1)
        if (finished?.failed != false) return DelegationResult.Failed("voice.delegation_failed")
        return DelegationResult.Text(reply.toString())
    }

    private companion object {
        const val BUSY = "voice.busy"
        const val INVALID_REQUEST = "voice.invalid_request"
        const val MAX_CALL_IDS = 256
        const val MAX_REQUEST = 8_192
        const val MAX_REPLY = 16_384
        const val TIMEOUT_MS = 60_000L
    }
}

/** Single-reader adapter control exchange over the legacy Realtime frames; the work is [Delegations]'. */
internal class LiveVoiceDelegation(
    scope: CoroutineScope,
    agent: AgentId,
    conversation: ConversationId,
    turns: VoiceTurns?,
    private val sendOutput: suspend (String) -> Unit,
    private val sendStatus: suspend (String) -> Unit,
) {
    private val delegations = Delegations(
        scope, agent, conversation, turns,
        { id, result -> sendOutput(output(id.value, result)) },
        { id, phase -> sendStatus(status(id.value, phase)) },
    )

    /** True for adapter control events, which are never sent on to the device. */
    suspend fun consume(raw: String): Boolean {
        val event = parseObject(raw) ?: return false
        if (!event.isDelegation()) return false
        val id = event.string("call_id")?.takeIf(CALL_ID::matches) ?: return true
        delegations.request(ToolCallId(id), event.string("arguments")?.let(::parseObject)?.string("request"))
        return true
    }

    fun cancel() { delegations.cancel() }

    private fun status(id: String, phase: DelegationPhase): String = buildJsonObject {
        put("type", if (phase == DelegationPhase.CHECKING) "conversation.item.created" else "conversation.item.done")
        putJsonObject("item") {
            put("id", "delegation_$id")
            put("type", "function_call")
            put("name", DELEGATE_NAME)
            put("phase", phase.wire)
        }
    }.toString()

    private fun output(id: String, result: DelegationResult): String = buildJsonObject {
        put("type", "conversation.item.create")
        putJsonObject("item") {
            put("type", "function_call_output")
            put("call_id", id)
            put("output", payload(result).toString())
        }
    }.toString()

    private fun payload(result: DelegationResult): JsonObject = buildJsonObject {
        when (result) {
            is DelegationResult.Text -> put("text", result.text)
            is DelegationResult.Failed -> put("error", result.code)
        }
    }

    companion object {
        private const val DELEGATE_EVENT = "response.function_call_arguments.done"
        private const val DELEGATE_NAME = "delegate_to_chat"
        private val CALL_ID = Regex("[A-Za-z0-9_-]{1,64}")

        fun acceptsDeviceEvent(raw: String): Boolean {
            val event = parseObject(raw) ?: return true
            val type = event.string("type")
            if (type == "baken.live_context.v1" || event.isDelegation()) return false
            return type != "conversation.item.create" || (event["item"] as? JsonObject)?.string("type") != "function_call_output"
        }

        private fun JsonObject.isDelegation(): Boolean = string("type") == DELEGATE_EVENT && string("name") == DELEGATE_NAME

        private fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

        private fun parseObject(raw: String): JsonObject? = try {
            Json.parseToJsonElement(raw) as? JsonObject
        } catch (_: SerializationException) {
            null
        }
    }
}

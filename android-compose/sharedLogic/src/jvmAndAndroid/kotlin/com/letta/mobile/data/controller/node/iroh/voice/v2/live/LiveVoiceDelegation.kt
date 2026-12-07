package com.letta.mobile.data.controller.node.iroh.voice.v2.live

import com.letta.mobile.data.controller.node.iroh.voice.v2.core.VoiceV2Refusal
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.VoiceReply
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.VoiceTurns
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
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

/** Single-reader adapter control exchange; delegated work is a child of the relay, not the node. */
internal class LiveVoiceDelegation(
    private val scope: CoroutineScope,
    private val agent: AgentId,
    private val conversation: ConversationId,
    private val turns: VoiceTurns?,
    private val sendOutput: suspend (String) -> Unit,
    private val sendStatus: suspend (String) -> Unit,
) {
    private val seen = mutableSetOf<String>()
    private var running: Job? = null

    /** True for adapter control events, which are never sent on to the device. */
    suspend fun consume(raw: String): Boolean {
        val event = parseObject(raw) ?: return false
        if (!event.isDelegation()) return false
        val id = event.string("call_id")?.takeIf(CALL_ID::matches) ?: return true
        when {
            id in seen -> Unit
            seen.size >= MAX_CALL_IDS -> sendOutput(output(id, error("voice.busy")))
            else -> {
                seen.add(id)
                accept(id, event.string("arguments")?.let(::parseObject)?.string("request"))
            }
        }
        return true
    }

    fun cancel() { running?.cancel() }

    private suspend fun accept(id: String, request: String?) {
        when {
            running?.isCompleted == false -> sendOutput(output(id, error("voice.busy")))
            request.isNullOrBlank() || request.length > MAX_REQUEST -> sendOutput(output(id, error("voice.invalid_request")))
            else -> running = scope.launch {
                sendStatus(status(id, "checking"))
                val result = run(request)
                sendOutput(output(id, result))
                sendStatus(status(id, if ("error" in result) "failed" else "ready"))
            }
        }
    }

    private suspend fun run(text: String): JsonObject = try {
        withTimeoutOrNull(TIMEOUT_MS) { collectReply(text) } ?: error("voice.delegation_timeout")
    } catch (refusal: VoiceV2Refusal) {
        error(refusal.wire)
    }

    private suspend fun collectReply(text: String): JsonObject {
        val submitter = turns ?: return error("voice.upstream_unreachable")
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
        return if (finished?.failed != false) error("voice.delegation_failed")
        else buildJsonObject { put("text", reply.toString()) }
    }

    private fun status(id: String, phase: String): String = buildJsonObject {
        put("type", if (phase == "checking") "conversation.item.created" else "conversation.item.done")
        putJsonObject("item") {
            put("id", "delegation_$id")
            put("type", "function_call")
            put("name", DELEGATE_NAME)
            put("phase", phase)
        }
    }.toString()

    private fun output(id: String, result: JsonObject): String = buildJsonObject {
        put("type", "conversation.item.create")
        putJsonObject("item") {
            put("type", "function_call_output")
            put("call_id", id)
            put("output", result.toString())
        }
    }.toString()

    private fun error(code: String): JsonObject = buildJsonObject { put("error", code) }

    companion object {
        private const val DELEGATE_EVENT = "response.function_call_arguments.done"
        private const val DELEGATE_NAME = "delegate_to_chat"
        private val CALL_ID = Regex("[A-Za-z0-9_-]{1,64}")
        private const val MAX_CALL_IDS = 256
        private const val MAX_REQUEST = 8_192
        private const val MAX_REPLY = 16_384
        private const val TIMEOUT_MS = 60_000L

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

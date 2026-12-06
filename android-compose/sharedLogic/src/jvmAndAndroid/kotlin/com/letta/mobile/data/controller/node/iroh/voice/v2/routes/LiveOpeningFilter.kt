package com.letta.mobile.data.controller.node.iroh.voice.v2.routes

import com.letta.mobile.data.controller.node.iroh.voice.voiceString
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import com.letta.mobile.data.voice.host.v2.live.LiveResponseId
import kotlinx.serialization.json.JsonObject

/** One per sidecar stream. Remember hidden IDs so a late completion cannot expose the opening. */
internal class LiveOpeningFilter(private val seeded: Boolean) {
    private var heardSpeech = false
    private var firstResponseSeen = false
    private var hiddenResponse: LiveResponseId? = null
    private var awaitingOpeningItem = false
    private val hiddenItems = mutableSetOf<String>()
    private val hiddenCalls = mutableSetOf<String>()
    var droppedFrames = 0
        private set

    fun drops(raw: String): Boolean {
        if (seeded) return false
        val event = parseObject(raw) ?: return false
        val type = event.voiceString("type") ?: return false
        val dropped = when {
            type == "input_audio_buffer.speech_started" -> {
                heardSpeech = true
                false
            }
            type.startsWith("response.") -> dropsResponse(type, event)
            type.startsWith("conversation.item.") -> dropsItem(type, event)
            else -> false
        }
        if (dropped) droppedFrames++
        return dropped
    }

    private fun dropsResponse(type: String, event: JsonObject): Boolean {
        val responseId = (event.voiceString("response_id") ?: (event["response"] as? JsonObject)?.voiceString("id"))?.let(::LiveResponseId)
        if (type == "response.created") associateResponse(responseId)
        if (type == "response.done") awaitingOpeningItem = false
        return dropsAssociated(event, responseId)
    }

    private fun associateResponse(responseId: LiveResponseId?) {
        // A new response ends the fallback window for an item without a response ID.
        awaitingOpeningItem = !firstResponseSeen && !heardSpeech && responseId != null
        if (awaitingOpeningItem) hiddenResponse = responseId
        firstResponseSeen = true
    }

    private fun dropsItem(type: String, event: JsonObject): Boolean {
        val responseId = event.voiceString("response_id")?.let(::LiveResponseId)
        val item = event["item"] as? JsonObject
        val openingItem = awaitingOpeningItem && type == "conversation.item.created" &&
            item?.voiceString("role") == "assistant" && (responseId == null || responseId == hiddenResponse)
        if (openingItem) awaitingOpeningItem = false
        return dropsAssociated(event, if (openingItem) hiddenResponse else responseId)
    }

    private fun dropsAssociated(event: JsonObject, responseId: LiveResponseId?): Boolean {
        val item = event["item"] as? JsonObject
        val itemId = event.voiceString("item_id") ?: item?.voiceString("id")
        val callId = event.voiceString("call_id") ?: item?.voiceString("call_id")
        val dropped = (responseId != null && responseId == hiddenResponse) ||
            itemId in hiddenItems || callId in hiddenCalls
        if (dropped) {
            itemId?.let(hiddenItems::add)
            callId?.let(hiddenCalls::add)
        }
        return dropped
    }

    private fun parseObject(raw: String): JsonObject? = try {
        Json.parseToJsonElement(raw) as? JsonObject
    } catch (_: SerializationException) {
        null
    }
}

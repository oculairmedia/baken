package com.letta.mobile.data.controller.node.iroh.voice.v2.routes

import com.letta.mobile.data.controller.node.iroh.voice.voiceString
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** One per sidecar stream. Remember hidden IDs so a late completion cannot expose the opening. */
internal class LiveOpeningFilter(private val seeded: Boolean) {
    private var heardSpeech = false
    private var firstResponseSeen = false
    private var hiddenResponse: String? = null
    private var awaitingOpeningItem = false
    private val hiddenItems = mutableSetOf<String>()
    var droppedFrames = 0
        private set

    fun drops(raw: String): Boolean {
        if (seeded) return false
        val event = parseObject(raw) ?: return false
        val type = event.voiceString("type") ?: return false
        val openingItem = awaitingOpeningItem && type == "conversation.item.created"
        awaitingOpeningItem = false
        val dropped = when {
            type == "input_audio_buffer.speech_started" -> {
                heardSpeech = true
                false
            }
            type.startsWith("response.") -> dropsResponse(type, event)
            type.startsWith("conversation.item.") -> dropsItem(event, openingItem)
            else -> false
        }
        if (dropped) droppedFrames++
        return dropped
    }

    private fun dropsResponse(type: String, event: JsonObject): Boolean {
        val responseId = event.voiceString("response_id") ?: (event["response"] as? JsonObject)?.voiceString("id")
        if (type == "response.created" && !firstResponseSeen) {
            firstResponseSeen = true
            if (!heardSpeech && responseId != null) {
                hiddenResponse = responseId
                // The adapter emits the assistant item's creation immediately after response.created.
                awaitingOpeningItem = true
            }
        }
        if (responseId == null || responseId != hiddenResponse) return false
        event.voiceString("item_id")?.let(hiddenItems::add)
        return true
    }

    private fun dropsItem(event: JsonObject, openingItem: Boolean): Boolean {
        val item = event["item"] as? JsonObject
        val itemId = event.voiceString("item_id") ?: item?.voiceString("id")
        val responseId = event.voiceString("response_id")
        val dropped = itemId in hiddenItems || (responseId != null && responseId == hiddenResponse) ||
            (openingItem && item?.voiceString("role") == "assistant")
        if (dropped) itemId?.let(hiddenItems::add)
        return dropped
    }

    private fun parseObject(raw: String): JsonObject? = try {
        Json.parseToJsonElement(raw) as? JsonObject
    } catch (_: SerializationException) {
        null
    }
}

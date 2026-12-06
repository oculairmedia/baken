package com.letta.mobile.data.controller.node.iroh.voice.v2.routes

import com.letta.mobile.data.controller.node.iroh.voice.voiceString
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** One per sidecar stream. Remember hidden IDs so a late completion cannot expose the opening. */
internal class LiveOpeningFilter(private val seeded: Boolean) {
    private var heardSpeech = false
    private val hiddenResponses = mutableSetOf<String>()
    private val hiddenItems = mutableSetOf<String>()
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
            type.startsWith("response.") -> dropsResponse(event)
            type.startsWith("conversation.item.") -> dropsItem(event)
            else -> false
        }
        if (dropped) droppedFrames++
        return dropped
    }

    private fun dropsResponse(event: JsonObject): Boolean {
        val responseId = event.voiceString("response_id") ?: (event["response"] as? JsonObject)?.voiceString("id")
        val itemId = event.voiceString("item_id")
        if (heardSpeech && responseId !in hiddenResponses && itemId !in hiddenItems) return false
        responseId?.let(hiddenResponses::add)
        itemId?.let(hiddenItems::add)
        return true
    }

    private fun dropsItem(event: JsonObject): Boolean {
        val item = event["item"] as? JsonObject
        val itemId = event.voiceString("item_id") ?: item?.voiceString("id")
        val output = item?.voiceString("role") == "assistant" || item?.voiceString("type") == "function_call"
        val dropped = itemId in hiddenItems || event.voiceString("response_id") in hiddenResponses || (!heardSpeech && output)
        if (dropped) itemId?.let(hiddenItems::add)
        return dropped
    }

    private fun parseObject(raw: String): JsonObject? = try {
        Json.parseToJsonElement(raw) as? JsonObject
    } catch (_: SerializationException) {
        null
    }
}

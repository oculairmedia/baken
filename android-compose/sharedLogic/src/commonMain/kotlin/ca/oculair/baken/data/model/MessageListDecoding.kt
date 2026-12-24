package ca.oculair.baken.data.model

import ca.oculair.baken.data.serialization.LettaJson
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** `message.list` answers with a bare array or `{ "messages": [...] }`; both decode to the list. */
internal fun decodeAppServerMessageList(result: JsonElement?): List<LettaMessage> {
    val messages = (result as? JsonObject)?.get("messages") ?: result
    val array = messages as? JsonArray ?: return emptyList()
    return LettaJson.wire.decodeFromJsonElement(ListSerializer(LettaMessage.serializer()), array)
}

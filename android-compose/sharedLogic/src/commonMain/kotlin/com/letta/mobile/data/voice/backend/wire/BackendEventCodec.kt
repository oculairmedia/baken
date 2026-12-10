package com.letta.mobile.data.voice.backend.wire

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Decodes one plugin socket frame type-first: the `type` is read before any payload field, so an event of an unknown type is
 * ignorable whatever its other fields hold (a future event may reuse a key with a different shape). A known type is decoded
 * and validated in full.
 */
internal object BackendEventCodec {
    /** The event [frame] carries; an unknown type yields [BackendEventType.UNKNOWN] with no payload. A frame with no type is malformed. */
    fun decode(json: Json, frame: JsonElement): BackendEvent {
        val type = (frame as? JsonObject)?.get("type") ?: throw SerializationException("A frame has no type.")
        if (json.decodeFromJsonElement(BackendEventTypeSerializer, type) == BackendEventType.UNKNOWN) {
            return BackendEvent(type = BackendEventType.UNKNOWN)
        }
        return json.decodeFromJsonElement(BackendEvent.serializer(), frame)
    }
}

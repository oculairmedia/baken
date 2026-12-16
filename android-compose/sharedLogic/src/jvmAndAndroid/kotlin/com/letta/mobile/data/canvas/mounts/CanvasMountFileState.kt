package com.letta.mobile.data.canvas.mounts

import com.letta.mobile.data.model.CanvasId
import java.io.IOException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal const val CONVERSATION_BINDINGS = "conversation_bindings"
internal const val AGENT_DEFAULTS = "agent_defaults"

internal fun emptyMountState(): JsonObject = JsonObject(
    mapOf(
        "version" to JsonPrimitive(1),
        CONVERSATION_BINDINGS to JsonObject(emptyMap()),
        AGENT_DEFAULTS to JsonObject(emptyMap()),
    ),
)

/** Validates every entry, including scopes the caller never queries; unknown root fields survive. */
internal fun decodeMountState(text: String): JsonObject {
    val state = try {
        Json.parseToJsonElement(text) as? JsonObject ?: throw IOException("Canvas mount state must be an object")
    } catch (failure: SerializationException) {
        throw IOException("Invalid canvas mount state", failure)
    }
    val version = state["version"] as? JsonPrimitive
    if (version == null || version.isString || version.content != "1") {
        throw IOException("Unsupported canvas mount state version")
    }
    for (name in listOf(CONVERSATION_BINDINGS, AGENT_DEFAULTS)) {
        val table = state[name] as? JsonObject ?: throw IOException("Missing or invalid canvas mount table: $name")
        for ((key, value) in table) {
            if (key.isBlank() || value !is JsonPrimitive || !value.isString || value.content.isBlank()) {
                throw IOException("Invalid entry in canvas mount table: $name")
            }
        }
    }
    return state
}

internal fun JsonObject.canvas(table: String, key: String): CanvasId? =
    ((getValue(table) as JsonObject)[key] as? JsonPrimitive)?.let { CanvasId(it.content) }

/** Copies only the requested entry; other scopes, the other table and opaque root fields survive. */
internal fun JsonObject.withCanvas(table: String, key: String, id: CanvasId): JsonObject {
    val entries = getValue(table) as JsonObject
    return JsonObject(this + (table to JsonObject(entries + (key to JsonPrimitive(id.value)))))
}

package com.letta.mobile.data.node.core.runtime

import java.io.File
import java.io.IOException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The model handles a node's App Server can run under profiles (runtime-host-v1 RH-9): every
 * `profile/<id>` whose id is in the shared catalog (the file `LETTA_MODEL_PROFILES` names) and bound
 * to a real provider handle in this node's bindings file (`LETTA_MODEL_PROFILE_BINDINGS`), the two
 * files letta-code's profile mod reads. Sorted; empty when either file is not configured, missing
 * or not a JSON object.
 */
object RuntimeModelProfiles {
    /** The catalog variable. */
    const val CATALOG_ENV = "LETTA_MODEL_PROFILES"

    /** The node's bindings variable. */
    const val BINDINGS_ENV = "LETTA_MODEL_PROFILE_BINDINGS"

    private const val PREFIX = "profile/"

    /**
     * The runnable profile handles for an App Server launched with [environment]; [readObject]
     * returns the JSON object a file holds, or null.
     */
    fun runnable(
        environment: Map<String, String>,
        readObject: (String) -> JsonObject? = { smallJsonObject(File(it)) },
    ): List<String> {
        return handles(environment, readObject).keys.toList()
    }

    /** The same snapshot supplies the runtime model list and the move target's bindings. */
    internal fun handles(
        environment: Map<String, String>,
        readObject: (String) -> JsonObject?,
    ): Map<String, String> {
        val catalog = environment[CATALOG_ENV]?.takeIf(String::isNotBlank)?.let(readObject) ?: return emptyMap()
        val bindings = environment[BINDINGS_ENV]?.takeIf(String::isNotBlank)?.let(readObject) ?: return emptyMap()
        return catalog.keys.sorted().mapNotNull { id ->
            bindings[id]?.boundHandle()?.let { handle -> (PREFIX + id) to handle }
        }.toMap()
    }

    /** The provider handle a binding names, or null when it names none or another profile. */
    private fun JsonElement.boundHandle(): String? =
        ((this as? JsonObject)?.get("handle") as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.content
            ?.takeIf { it.isNotBlank() && !it.startsWith(PREFIX) }
}

private const val MAX_JSON_FILE_BYTES = 1L shl 20

/** The JSON object in [file], or null when it is missing, over 1 MiB, unreadable or not an object. */
internal fun smallJsonObject(file: File): JsonObject? = try {
    file.takeIf { it.isFile && it.length() <= MAX_JSON_FILE_BYTES }
        ?.readText()
        ?.let { Json.parseToJsonElement(it) as? JsonObject }
} catch (_: IOException) {
    null
} catch (_: SerializationException) {
    null
}

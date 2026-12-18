package com.letta.mobile.data.node.core.runtime

import com.letta.mobile.core.ffi.ModelProfileBinding
import com.letta.mobile.data.controller.node.iroh.AtomicJsonFile
import java.io.File
import java.io.IOException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull

/**
 * The two files letta-code's profile mod reads, as a host whose one App Server serves every agent
 * writes them before each spawn while its core node is on (runtime-host-v1 RH-12a). The bindings file holds the node's
 * `ModelProfile` bindings and nothing else, in the format of `BAKEN_MODEL_PROFILE_BINDINGS` (RH-12);
 * the catalog keeps only the fields the mod reads. Neither file ever carries `model_settings`, a
 * credential or any other field of the files it came from.
 */
internal object RuntimeProfileFiles {
    /** The catalog copy the host writes. */
    const val CATALOG_FILE = "model-profiles.json"

    /** The bindings copy the host writes. */
    const val BINDINGS_FILE = "model-profile-bindings.json"

    /** Both variables naming no file: the mod then registers no profile and binds none. */
    val NONE: Map<String, String> = mapOf(RuntimeModelProfiles.CATALOG_ENV to "", RuntimeModelProfiles.BINDINGS_ENV to "")

    private const val PREFIX = "profile/"
    private const val HANDLE = "handle"

    /** `{"<id>": {"handle": "<handle>"}}`, keys sorted, compact: RH-12's `BAKEN_MODEL_PROFILE_BINDINGS`. */
    fun bindingsJson(profiles: List<ModelProfileBinding>): String = JsonObject(
        profiles.associate { it.profile.removePrefix(PREFIX) to JsonObject(mapOf(HANDLE to JsonPrimitive(it.handle))) }
            .toSortedMap(),
    ).toString()

    /** Every catalog entry, keys sorted, reduced to the fields the mod reads with the types it reads. */
    fun catalogJson(catalog: JsonObject?): String = JsonObject(
        catalog.orEmpty().mapValues { (_, entry) -> catalogEntry(entry) }.toSortedMap(),
    ).toString()

    /**
     * Writes both files into [directory], replacing earlier copies, and returns the variables that
     * name them for the App Server's environment: paths only.
     */
    @Throws(IOException::class)
    fun write(directory: File, profiles: List<ModelProfileBinding>, catalog: JsonObject?): Map<String, String> {
        val catalogFile = File(directory, CATALOG_FILE).absoluteFile
        val bindingsFile = File(directory, BINDINGS_FILE).absoluteFile
        AtomicJsonFile.write(catalogFile.toPath(), catalogJson(catalog))
        AtomicJsonFile.write(bindingsFile.toPath(), bindingsJson(profiles))
        return mapOf(
            RuntimeModelProfiles.CATALOG_ENV to catalogFile.path,
            RuntimeModelProfiles.BINDINGS_ENV to bindingsFile.path,
        )
    }

    private fun catalogEntry(entry: JsonElement): JsonObject {
        val fields = entry as? JsonObject ?: return JsonObject(emptyMap())
        return JsonObject(fields.filter { (name, value) -> CATALOG_FIELDS[name]?.invoke(value) == true }.toSortedMap())
    }

    private val CATALOG_FIELDS: Map<String, (JsonElement) -> Boolean> = mapOf(
        "name" to { value -> value is JsonPrimitive && value.isString },
        "contextWindow" to ::isPositiveNumber,
        "maxTokens" to ::isPositiveNumber,
        "reasoning" to { value -> value is JsonPrimitive && !value.isString && value.booleanOrNull != null },
        "input" to { value -> value is JsonArray && value.all { it is JsonPrimitive && it.isString } },
    )

    private fun isPositiveNumber(value: JsonElement): Boolean =
        value is JsonPrimitive && !value.isString && (value.doubleOrNull ?: 0.0) > 0.0
}

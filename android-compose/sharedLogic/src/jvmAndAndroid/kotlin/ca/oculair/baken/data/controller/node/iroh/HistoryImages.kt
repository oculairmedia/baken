package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.util.Telemetry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal val IMAGE_LIMIT_QUERY = "lcp_inline_image_limit" to "16384"
private val imageFields = setOf("content", "tool_return", "tool_returns")

private fun JsonElement.isPointer() = this is JsonObject && containsKey("lcp_image")

internal fun JsonElement.hasImagePointer(): Boolean = this is JsonObject && imageFields.any { field ->
    (this[field] as? JsonArray)?.any { it.isPointer() } == true
}

private fun JsonElement.pointer() = (this as? JsonObject)?.get("lcp_image") as? JsonObject

private fun JsonObject.payloadLength(): Int = get("bytes")?.longOrNull()?.toInt() ?: 0

internal fun JsonElement.imagePayloadBytes(): Int {
    if (this !is JsonObject) return 0
    return imageFields.sumOf { field ->
        (this[field] as? JsonArray).orEmpty().sumOf { part ->
            val bytes = part.pointer()?.payloadLength() ?: 0
            (bytes + 2) / 3 * 4
        }
    }
}

/** The rows named in [missing] that fit a native reply, by id: as many as [fetch] brings within two seconds for the whole page. */
private suspend fun fetchMissing(
    rows: List<JsonElement>,
    missing: Set<String>,
    source: JsonArray,
    fetch: suspend (Int) -> JsonObject?,
): Map<String, JsonObject> {
    val found = mutableMapOf<String, JsonObject>()
    withTimeoutOrNull(2.seconds) {
        for (row in rows.filterIsInstance<JsonObject>().filter { it.fitsNativeReply() }) {
            val id = row["id"]?.stringOrNull()?.takeIf(missing::contains)
            val index = source.indexOfFirst { (it as? JsonObject)?.get("id") == row["id"] }
            if (id != null && index >= 0) rowOrNull { fetch(index) }?.let { found[id] = it }
        }
    }
    return found
}

/** Puts the pictures back into [page]: from [local] rows by id, read once for all of them, else by [fetch] of the row in [source]. */
internal suspend fun restoreHistoryImages(
    page: JsonElement,
    source: JsonArray,
    local: (Set<String>) -> Map<String, JsonObject>,
    fetch: suspend (Int) -> JsonObject?,
): JsonElement {
    val rows = page as? JsonArray ?: (page as? JsonObject)?.get("messages") as? JsonArray ?: return page
    if (rows.none { it.hasImagePointer() }) return page
    val ids = rows.filter { it.hasImagePointer() }.mapNotNull { (it as JsonObject)["id"]?.stringOrNull() }.toSet()
    val pictures = local(ids)
    val fallback = fetchMissing(rows, ids - pictures.keys, source, fetch)
    val restored = JsonArray(rows.map { row ->
        if (row !is JsonObject || !row.hasImagePointer()) return@map row
        val id = row["id"]?.stringOrNull()
        row.restoreParts(pictures[id] ?: fallback[id])
    })
    return if (page is JsonObject) JsonObject(page + ("messages" to restored)) else restored
}

// Native replies are capped at 4 MiB. Count base64 expansion across the entire row.
private fun JsonObject.fitsNativeReply(): Boolean {
    val limit = 4L * 1024 * 1024
    var remaining = limit - toString().encodeToByteArray().size
    for (field in imageFields) {
        for (part in (get(field) as? JsonArray).orEmpty()) {
            val pointer = part.pointer() ?: continue
            val bytes = pointer["bytes"]?.longOrNull() ?: return false
            if (bytes !in 1..limit) return false
            remaining -= (bytes + 2) / 3 * 4
        }
    }
    return remaining > 0
}

private suspend fun rowOrNull(fetch: suspend () -> JsonObject?): JsonObject? = try {
    fetch()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    null
}

private fun JsonObject.matchesPointer(row: JsonObject, index: Int) =
    get("message_id") == row["id"] && get("part_index")?.longOrNull() == index.toLong()

private fun JsonObject.restoreParts(full: JsonObject?): JsonObject = JsonObject(mapValues { (field, body) ->
    if (field !in imageFields || body !is JsonArray) return@mapValues body
    val candidates = full?.takeIf { it["id"] == get("id") }?.get(field) as? JsonArray
    JsonArray(body.mapIndexed { index, part ->
        if (!part.isPointer()) return@mapIndexed part
        val candidate = candidates?.getOrNull(index) as? JsonObject
        val pointer = part.pointer()
        if (pointer == null || !pointer.matchesPointer(this, index)) return@mapIndexed unavailableImage()
        candidate?.takeIf { it.matchesImage(pointer.payloadLength()) } ?: unavailableImage()
    })
})

private fun JsonObject.matchesImage(bytes: Int): Boolean {
    val data = ((get("source") as? JsonObject ?: this)["data"])?.stringOrNull() ?: return false
    return get("type")?.stringOrNull() == "image" && data.trimEnd('=').length * 3 / 4 == bytes
}

private fun unavailableImage(): JsonObject {
    Telemetry.event("History", "image.unavailable")
    return buildJsonObject {
        put("type", "image")
        put("unavailable_reason", "too_large")
    }
}

// Only native read errors arise after the handler has confirmed conversation access.
internal fun authorizedPageFailure(invocation: AdminRpcInvocation, response: String): Boolean {
    if (invocation.method != "message.list") return false
    val error = Json.parseToJsonElement(response).jsonObject["error"]?.jsonPrimitive?.content.orEmpty()
    return error.startsWith("capability_unavailable: message.list App Server v2 ") ||
        error.startsWith("app_server_error: message.list native command ")
}

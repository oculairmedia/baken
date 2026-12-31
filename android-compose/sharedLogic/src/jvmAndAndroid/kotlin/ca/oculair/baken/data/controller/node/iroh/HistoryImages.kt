package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.data.controller.node.iroh.preview.ImagePreviews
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

internal const val PREVIEW_PAGE_BYTES = 1_490_000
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

/** Puts the pictures back into [page]: from [local] rows by id, read once for all of them, else by [fetch] of the row in [source]. */
internal suspend fun restoreHistoryImages(
    page: JsonElement,
    source: JsonArray,
    local: (Set<String>, (JsonObject) -> JsonObject, () -> Boolean) -> Map<String, JsonObject>,
    fetch: suspend (Int) -> JsonObject?,
): JsonElement {
    val rows = page as? JsonArray ?: (page as? JsonObject)?.get("messages") as? JsonArray ?: return page
    val history = HistoryPage(rows)
    history.readLocal(local)
    history.readMissing(source, fetch)
    val restored = history.result()
    return if (page is JsonObject) JsonObject(page + ("messages" to restored)) else restored
}

private class HistoryPage(private val rows: JsonArray) {
    private val targets = rows.filterIsInstance<JsonObject>().filter { it.hasImagePointer() && it["id"] != null }
        .associateBy { it.getValue("id") }
    private val ids = targets.keys.mapNotNull { it.stringOrNull() }.toSet()
    private val ready = mutableMapOf<JsonElement, JsonElement>()
    private var remaining = PREVIEW_PAGE_BYTES - 1
    private var next = 0

    fun readLocal(local: (Set<String>, (JsonObject) -> JsonObject, () -> Boolean) -> Map<String, JsonObject>) {
        advance()
        if (ids.isNotEmpty() && remaining >= 0) local(ids, ::project) { remaining < 0 }
    }

    suspend fun readMissing(source: JsonArray, fetch: suspend (Int) -> JsonObject?) {
        withTimeoutOrNull(2.seconds) {
            for (row in targets.values) {
                if (remaining < 0) break
                if (row in ready) continue
                val index = source.indexOfFirst { (it as? JsonObject)?.get("id") == row["id"] }
                val original = if (index >= 0 && row.fitsNativeReply()) rowOrNull { fetch(index) } else null
                // No suspension between a successful fetch and publishing its preview, even if rendering overruns.
                publish(row, original)
            }
        }
    }

    private fun advance() {
        while (next < rows.size && remaining >= 0) {
            val row = rows[next]
            val result = ready[row] ?: if (row in targets.values) return else previewRow(row)
            ready[row] = result
            remaining -= result.toString().encodeToByteArray().size + 1
            next++
        }
    }

    private fun project(original: JsonObject): JsonObject = publish(targets.getValue(original.getValue("id")), original)

    private fun publish(target: JsonObject, original: JsonObject?): JsonObject {
        val result = previewRow(target.restoreParts(original)) as JsonObject
        ready[target] = result
        advance()
        return result
    }

    fun result() = JsonArray(rows.mapIndexed { index, row ->
        when {
            index >= next && remaining < 0 -> row
            row in ready -> ready.getValue(row)
            row is JsonObject && row.hasImagePointer() -> row.restoreParts(null)
            else -> previewRow(row)
        }
    })
}

private fun previewRow(row: JsonElement): JsonElement =
    (ImagePreviews.page(JsonArray(listOf(row))) as JsonArray).single()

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

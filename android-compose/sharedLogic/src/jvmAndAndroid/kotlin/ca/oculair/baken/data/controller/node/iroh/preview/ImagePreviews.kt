package ca.oculair.baken.data.controller.node.iroh.preview

import java.io.File
import java.util.Base64
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val INLINE = 150 * 1024
private const val PAGE_LIMIT = 1_500_000

/** The most base64 characters of a picture without a preview that are still sent. */
private const val UNREADABLE_LIMIT = 1_000_000
private val fields = setOf("content", "tool_return", "tool_returns")

internal object ImagePreviews {
    @Volatile internal var cache: PreviewCache? = null

    fun start(directory: File) {
        cache = PreviewCache(File(directory, "picture-previews"))
    }

    fun original(row: JsonElement, index: Int): JsonObject {
        require(row is JsonObject)
        return fields.asSequence().mapNotNull { (row[it] as? JsonArray)?.getOrNull(index) as? JsonObject }
            .firstOrNull { it.text("type") == "image" } ?: error("Image not found")
    }

    fun page(value: JsonElement): JsonElement {
        val rows = value as? JsonArray ?: (value as? JsonObject)?.get("messages") as? JsonArray ?: return value
        for (edge in listOf(1600, 1200, 800, 0)) {
            val result = JsonArray(rows.map { if (it is JsonObject) row(it, edge) else it })
            val wire = if (value is JsonObject) JsonObject(value + ("messages" to result)) else result
            if (wire.toString().encodeToByteArray().size <= PAGE_LIMIT) return wire
        }
        return trimLongText(value)
    }

    fun row(row: JsonObject, edge: Int = 1600): JsonObject = JsonObject(row.mapValues { (key, parts) ->
        if (key !in fields || parts !is JsonArray) return@mapValues parts
        JsonArray(parts.mapIndexed { index, part ->
            val id = row.text("id") ?: row.text("logical_message_id").orEmpty()
            if (part is JsonObject && part.text("type") == "image") picture(part, id, index, edge) else part
        })
    })

    private fun picture(part: JsonObject, id: String, index: Int, edge: Int): JsonObject {
        val source = part["source"] as? JsonObject ?: part
        val text = source.text("data") ?: return part
        if (travelsAsItIs(text, INLINE * 4 / 3, edge)) return part
        val bytes = runCatching { Base64.getDecoder().decode(text) }.getOrNull() ?: return unavailable()
        val reference = Reference(id, index, bytes.size, mediaType(source, part))
        // A format this host cannot draw (WebP, say) may be fine for the client: it travels as it is while it fits.
        val preview = scaled(bytes, edge)
            ?: return if (travelsAsItIs(text, UNREADABLE_LIMIT, edge)) part else encode(null, reference)
        return if (preview.jpeg.size >= bytes.size) part else encode(preview, reference)
    }

    /** An [edge] of 0 is the last resort of a page that is still too large: no picture travels then. */
    private fun travelsAsItIs(base64: String, limit: Int, edge: Int) = edge > 0 && base64.length <= limit

    private fun mediaType(source: JsonObject, part: JsonObject) =
        source.text("media_type") ?: part.text("mimeType") ?: "image/png"

    private fun scaled(bytes: ByteArray, edge: Int): Preview? {
        if (edge == 0) return null
        val disk = cache ?: return renderPreview(bytes, edge)
        return disk.get(bytes, edge)
    }

    private data class Reference(val id: String, val index: Int, val length: Int, val mime: String)

    private fun encode(preview: Preview?, ref: Reference): JsonObject {
        val metadata = buildJsonObject {
            put("message_id", ref.id)
            put("part_index", ref.index)
            put("bytes", ref.length)
            put("media_type", ref.mime)
            put("width", preview?.width ?: 0)
            put("height", preview?.height ?: 0)
        }
        val result = preview?.let { jpegPart(it.jpeg) } ?: unavailable()
        return JsonObject(result + ("original_image" to metadata))
    }
}

private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.content

private fun jpegPart(bytes: ByteArray) = buildJsonObject {
    put("type", "image")
    put("source", buildJsonObject {
        put("type", "base64")
        put("media_type", "image/jpeg")
        put("data", Base64.getEncoder().encodeToString(bytes))
    })
}

private fun unavailable() = buildJsonObject {
    put("type", "image")
    put("unavailable_reason", "too_large")
}

private fun trimLongText(value: JsonElement): JsonElement = when (value) {
    is JsonArray -> JsonArray(value.map(::trimLongText))
    is JsonObject -> if (value.text("type") == "image") unavailable() else JsonObject(value.mapValues { trimLongText(it.value) })
    is JsonPrimitive -> if (value.isString && value.content.length > 65_536) {
        JsonPrimitive(value.content.take(65_536) + " [truncated]")
    } else value
}

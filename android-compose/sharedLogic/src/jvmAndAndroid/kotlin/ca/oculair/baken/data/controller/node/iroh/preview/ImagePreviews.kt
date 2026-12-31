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
        fun wire(room: PictureRoom, edge: Int): JsonElement {
            val result = JsonArray(rows.map { if (it is JsonObject) row(it, edge, room) else it })
            return if (value is JsonObject) JsonObject(value + ("messages" to result)) else result
        }
        for (edge in listOf(1600, 1200, 800)) {
            wire(PictureRoom(Int.MAX_VALUE), edge).takeIf { it.wireBytes() <= PAGE_LIMIT }?.let { return it }
        }
        // Still too large, say with pictures this host cannot draw smaller: keep each picture that fits beside the rest.
        val bare = wire(PictureRoom(0), 0).wireBytes()
        val fitted = wire(PictureRoom(PAGE_LIMIT - bare), 800)
        return if (fitted.wireBytes() <= PAGE_LIMIT) fitted else trimLongText(value)
    }

    private fun JsonElement.wireBytes() = toString().encodeToByteArray().size

    /** How many more bytes of pictures a page takes. A picture that does not fit leaves the room to smaller ones after it. */
    private class PictureRoom(private var left: Int) {
        fun admits(picture: JsonObject): Boolean {
            val size = picture.toString().length
            return (size <= left).also { if (it) left -= size }
        }
    }

    fun row(row: JsonObject, edge: Int = 1600): JsonObject = row(row, edge, PictureRoom(Int.MAX_VALUE))

    private fun row(row: JsonObject, edge: Int, room: PictureRoom): JsonObject = JsonObject(row.mapValues { (key, parts) ->
        if (key !in fields || parts !is JsonArray) return@mapValues parts
        JsonArray(parts.mapIndexed { index, part ->
            if (part !is JsonObject || part.text("type") != "image") return@mapIndexed part
            val place = Place(row.text("id") ?: row.text("logical_message_id").orEmpty(), index)
            // The marker names the original, so a picture without room can still be opened.
            if (edge == 0) picture(part, place, 0)
            else picture(part, place, edge).takeIf(room::admits) ?: picture(part, place, 0)
        })
    })

    /** Where a picture sits: its message and its position among the parts. */
    private data class Place(val messageId: String, val part: Int)

    private fun picture(part: JsonObject, place: Place, edge: Int): JsonObject {
        val source = part["source"] as? JsonObject ?: part
        val text = source.text("data") ?: return part
        if (travelsAsItIs(text, INLINE * 4 / 3, edge)) return part
        val bytes = runCatching { Base64.getDecoder().decode(text) }.getOrNull() ?: return unavailable()
        val reference = Reference(place, bytes.size, mediaType(source, part))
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

    private data class Reference(val place: Place, val length: Int, val mime: String)

    private fun encode(preview: Preview?, ref: Reference): JsonObject {
        val metadata = buildJsonObject {
            put("message_id", ref.place.messageId)
            put("part_index", ref.place.part)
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

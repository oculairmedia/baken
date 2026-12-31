package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.data.model.ConversationId
import java.io.File
import java.io.RandomAccessFile
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonArray

private const val BLOCK = 64 * 1024
private const val MAX_IMAGE_LINE = 32 * 1024 * 1024

internal class ImageProjection(
    val project: (JsonObject) -> JsonObject,
    val full: () -> Boolean,
)

/** One reverse scan for the retained page. Only decode lines containing a quoted target ID. */
internal fun LocalBackendMessageReader.findImageRows(
    conversation: ConversationId,
    ids: Set<String>,
    countBytes: (Int) -> Unit,
    output: ImageProjection,
): Map<String, JsonObject> = runCatching {
    val (internalId, agent) = resolveConversation(conversation.value, null) ?: return emptyMap()
    val key = support.b64UrlEncode(support.conversationKey(internalId, agent))
    val file = File(support.baseDir, "conversations/$key/messages.jsonl")
    val found = mutableMapOf<String, JsonObject>()
    RandomAccessFile(file, "r").use { input ->
        for (line in input.matchingLines(ids, countBytes)) {
            projectedImage(line, ids)?.let { row ->
                val id = checkNotNull(row["id"]?.stringOrNull())
                if (id !in found) found[id] = output.project(row)
            }
            if (output.full() || found.size == ids.size) break
        }
    }
    found
}.getOrDefault(emptyMap())

private fun LocalBackendMessageReader.projectedImage(line: String, ids: Set<String>): JsonObject? {
    val entry = runCatching { support.json.parseToJsonElement(line) }.getOrNull() as? JsonObject
    val message = entry?.let { normalizeMessage(it) } ?: return null
    // Native pointers address the transcript id and original part offsets. The legacy
    // projection synthesizes toolreturn-<callId> and moves text ahead of all images.
    if (message["role"]?.stringOrNull() == "toolResult" && message["id"]?.stringOrNull() in ids) {
        val parts = message["parts"] as? JsonArray ?: return null
        val body = JsonArray(parts.map { part ->
            (part as? JsonObject)?.let(projection::normalizeImagePart) ?: part
        })
        return JsonObject(mapOf("id" to message.getValue("id"), "tool_return" to body))
    }
    val sidecars = MessageSidecars(emptyMap(), emptyMap(), emptyMap(), emptyMap())
    return projection.localMessageToConversationMessages(message, sidecars).firstOrNull { it["id"]?.stringOrNull() in ids }
}

private fun RandomAccessFile.matchingLines(ids: Set<String>, countBytes: (Int) -> Unit): Sequence<String> = sequence {
    val keys = ids.map { "\"$it\"".encodeToByteArray() }
    val overlap = keys.maxOf { it.size }
    val block = ByteArray(BLOCK + overlap)
    var end = length()
    var cursor = end
    var matched = false
    while (cursor > 0) {
        val count = minOf(cursor, BLOCK.toLong()).toInt()
        cursor -= count
        seek(cursor)
        readFully(block, 0, count)
        countBytes(count)
        for (index in count - 1 downTo -1) {
            if (block.isQuote(index)) matched = matched || keys.any { block.matches(index, it) }
            if (!block.isBoundary(index, cursor)) continue
            val start = cursor + index + 1
            if (readable(matched, end - start)) {
                seek(start)
                val bytes = ByteArray((end - start).toInt())
                readFully(bytes)
                countBytes(bytes.size)
                yield(bytes.decodeToString())
            }
            end = start - 1
            matched = false
        }
        block.copyInto(block, minOf(cursor, BLOCK.toLong()).toInt(), 0, overlap)
    }
}

private fun ByteArray.isQuote(index: Int) = index >= 0 && this[index] == '"'.code.toByte()
private fun ByteArray.isBoundary(index: Int, cursor: Long) = if (index < 0) cursor == 0L else this[index] == '\n'.code.toByte()
private fun ByteArray.matches(start: Int, key: ByteArray) = key.indices.all { this[start + it] == key[it] }
private fun readable(matched: Boolean, size: Long) = matched && size in 1..MAX_IMAGE_LINE.toLong()

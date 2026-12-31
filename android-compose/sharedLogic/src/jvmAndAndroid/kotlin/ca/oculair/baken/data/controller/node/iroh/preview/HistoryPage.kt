package ca.oculair.baken.data.controller.node.iroh.preview

import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.Duration.Companion.seconds

internal class ImageProjection(
    val project: (JsonObject) -> JsonObject,
    val full: () -> Boolean,
)

internal class HistoryInputs(
    private val rows: JsonArray,
    private val targets: Map<JsonElement, JsonObject>,
    private val budget: Int,
    private val restore: (JsonObject, JsonObject?) -> JsonObject?,
) {
    suspend fun render(
        source: JsonArray,
        local: (Set<String>, (JsonObject) -> JsonObject, () -> Boolean) -> Map<String, JsonObject>,
        fetch: suspend (JsonObject, Int) -> JsonObject?,
    ): JsonArray {
        val page = HistoryPage()
        page.readLocal(local)
        page.readMissing(source, fetch)
        return page.result()
    }

    private inner class HistoryPage {
        private val ready = mutableMapOf<JsonElement, JsonElement>()
        private var remaining = budget - 1
        private var next = 0

        fun readLocal(local: (Set<String>, (JsonObject) -> JsonObject, () -> Boolean) -> Map<String, JsonObject>) {
            val ids = targets.keys.mapNotNull { (it as? JsonPrimitive)?.takeIf { id -> id.isString }?.content }.toSet()
            advance()
            if (ids.isNotEmpty() && remaining >= 0) local(ids, ::project) { remaining < 0 }
        }

        suspend fun readMissing(source: JsonArray, fetch: suspend (JsonObject, Int) -> JsonObject?) {
            withTimeoutOrNull(2.seconds) {
                for (row in targets.values) {
                    if (remaining < 0) break
                    if (row in ready) continue
                    val index = source.indexOfFirst { (it as? JsonObject)?.get("id") == row["id"] }
                    val original = if (index >= 0) fetch(row, index) else null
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
            val result = previewRow(restore(target, original) ?: target) as JsonObject
            ready[target] = result
            advance()
            return result
        }

        fun result() = JsonArray(rows.mapIndexed { index, row ->
            when {
                index >= next && remaining < 0 -> row
                row in ready -> ready.getValue(row)
                row is JsonObject -> restore(row, null) ?: previewRow(row)
                else -> previewRow(row)
            }
        })
    }
}

private fun previewRow(row: JsonElement): JsonElement =
    (ImagePreviews.page(JsonArray(listOf(row))) as JsonArray).single()

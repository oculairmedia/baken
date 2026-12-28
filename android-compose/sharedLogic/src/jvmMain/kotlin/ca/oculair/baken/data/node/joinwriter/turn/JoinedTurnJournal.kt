package ca.oculair.baken.data.node.joinwriter.turn

import ca.oculair.baken.data.controller.node.iroh.AtomicJsonFile
import ca.oculair.baken.data.model.RequestId
import ca.oculair.baken.data.node.carrier.HolderTurnFrame
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

internal class JoinedTurnJournal(
    root: Path,
    private val clock: () -> Long = System::currentTimeMillis,
    private val finishedLimit: Int = 1024,
) {
    @Serializable
    private data class Entry(val at: Long, val terminal: String? = null)

    private val file = root.resolve("holder-turns.json")

    @Synchronized
    fun reserve(id: RequestId): HolderTurnFrame? {
        val now = clock()
        val rows = retain(read(), now)
        rows[id.value]?.let { return frame(id, it) }
        if (rows.size >= MAX_IDS) return HolderTurnFrame.Refused(id, "request store full")
        write(rows + (id.value to Entry(now)))
        return null
    }

    @Synchronized
    fun replay(id: RequestId): HolderTurnFrame? = retain(read(), clock())[id.value]?.let { frame(id, it) }

    private fun frame(id: RequestId, entry: Entry): HolderTurnFrame = when (val reason = entry.terminal) {
        null -> HolderTurnFrame.Failed(id, "unknown outcome")
        "" -> HolderTurnFrame.Completed(id)
        else -> HolderTurnFrame.Failed(id, reason)
    }

    @Synchronized
    fun finish(terminal: HolderTurnFrame) {
        val reason = when (terminal) {
            is HolderTurnFrame.Completed -> ""
            is HolderTurnFrame.Failed -> terminal.reason
            else -> error("Expected turn terminal")
        }
        val now = clock()
        write(retain(read() + (terminal.id.value to Entry(now, reason)), now))
    }

    private fun retain(rows: Map<String, Entry>, now: Long): Map<String, Entry> {
        val expired = rows.filterValues { it.terminal == null && now - it.at >= UNKNOWN_RETENTION_MS }.keys
        val finished = rows.filterValues { it.terminal != null }.entries.sortedByDescending { it.value.at }
        return rows - expired - finished.drop(finishedLimit).map { it.key }.toSet()
    }

    private fun read(): Map<String, Entry> {
        if (Files.notExists(file, NOFOLLOW_LINKS)) return emptyMap()
        val legacyTime = Files.getLastModifiedTime(file, NOFOLLOW_LINKS).toMillis()
        return Json.parseToJsonElement(Files.readString(file)).jsonObject.mapValues { (_, value) ->
            if (value is JsonPrimitive) Entry(legacyTime, value.content.takeUnless { it == "unknown outcome" })
            else Json.decodeFromJsonElement(Entry.serializer(), value)
        }
    }

    private fun write(rows: Map<String, Entry>) = AtomicJsonFile.write(file, Json.encodeToString(rows), requireAtomic = true)

    private companion object {
        const val MAX_IDS = 4096
        const val UNKNOWN_RETENTION_MS = 86_400_000L
    }
}

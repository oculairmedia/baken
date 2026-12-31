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

internal class JoinedTurnJournal(
    root: Path,
    private val clock: () -> Long = System::currentTimeMillis,
    private val finishedLimit: Int = 1024,
    private val capacity: Int = 4096,
    private val answerBudget: Int = 4 * 1024 * 1024,
) {
    @Serializable
    private data class Entry(val at: Long, val terminal: String? = null, val chunks: List<String> = emptyList())

    private val file = root.resolve("holder-turns.json")

    @Synchronized
    fun reserve(id: RequestId, created: Long): HolderTurnFrame? {
        val now = clock()
        expired(id, created, now)?.let { return it }
        val rows = read().filterValues { it.at >= now - DAY }
        lookup(rows, id, created)?.let { return it }
        val requests = rows - FENCE
        if (requests.size >= capacity) {
            val retry = java.time.Instant.ofEpochMilli(requests.values.minOf { it.at } + DAY + 1)
            return HolderTurnFrame.Refused(id, "full: request store full; retry at $retry")
        }
        write(rows + (id.value to Entry(created)))
        return null
    }

    private fun expired(id: RequestId, created: Long, now: Long): HolderTurnFrame? =
        if (created in (now - DAY)..(now + FUTURE_SKEW)) null else HolderTurnFrame.Refused(id, "expired: request outside time window")

    @Synchronized
    fun replay(id: RequestId, created: Long): HolderTurnFrame? =
        expired(id, created, clock()) ?: lookup(read(), id, created)

    private fun lookup(rows: Map<String, Entry>, id: RequestId, created: Long): HolderTurnFrame? {
        val fence = rows[FENCE]
        if (fence != null && created <= fence.at) return HolderTurnFrame.Refused(id, "recovering: unknown prior outcome")
        return rows[id.value]?.let { frame(id, it) }
    }

    @Synchronized
    fun response(frame: HolderTurnFrame): List<HolderTurnFrame> {
        if (frame !is HolderTurnFrame.Completed) return listOf(frame)
        val chunks = read().getValue(frame.id.value).chunks
        return listOf(HolderTurnFrame.Accepted(frame.id)) + chunks.map { HolderTurnFrame.Answer(frame.id, it) } + frame
    }

    private fun frame(id: RequestId, entry: Entry): HolderTurnFrame = when (val reason = entry.terminal) {
        null -> HolderTurnFrame.Failed(id, "unknown outcome")
        "" -> HolderTurnFrame.Completed(id)
        else -> HolderTurnFrame.Failed(id, reason)
    }

    @Synchronized
    fun finish(terminal: HolderTurnFrame, chunks: List<String> = emptyList()) {
        if (terminal is HolderTurnFrame.Refused) return write(read() - terminal.id.value)
        val reason = when (terminal) {
            is HolderTurnFrame.Completed -> ""
            is HolderTurnFrame.Failed -> terminal.reason
            else -> error("Expected turn terminal")
        }
        val rows = read()
        val key = terminal.id.value
        val reservation = rows[key] ?: return
        write(retain(rows + (key to reservation.copy(terminal = reason, chunks = chunks))))
    }

    private fun retain(rows: Map<String, Entry>): Map<String, Entry> {
        val finished = rows.entries.filter { it.value.terminal != null && it.value.terminal != EXPIRED }
            .sortedByDescending { it.value.at }
        var remaining = answerBudget
        return rows + finished.mapIndexedNotNull { index, (key, entry) ->
            val size = Json.encodeToString(entry.chunks).encodeToByteArray().size
            remaining -= size
            when {
                index >= finishedLimit -> key to Entry(entry.at, EXPIRED)
                remaining < 0 && entry.terminal == "" -> key to Entry(entry.at, EXPIRED)
                else -> null
            }
        }
    }

    private fun read(): Map<String, Entry> {
        if (Files.notExists(file, NOFOLLOW_LINKS)) return emptyMap()
        return try {
            Json.decodeFromString(Files.readString(file))
        } catch (_: kotlinx.serialization.SerializationException) {
            recover()
        } catch (_: java.nio.charset.MalformedInputException) {
            recover()
        }
    }

    // No previously admissible request can have a creation time beyond this fence.
    private fun recover(): Map<String, Entry> = mapOf(FENCE to Entry(clock() + FUTURE_SKEW)).also(::write)

    private fun write(rows: Map<String, Entry>) = AtomicJsonFile.write(file, Json.encodeToString(rows), requireAtomic = true)

    private companion object {
        const val FENCE = "" // Not a wire request ID.
        const val DAY = 86_400_000L
        const val FUTURE_SKEW = 300_000L
        const val EXPIRED = "answer dropped for space"
    }
}

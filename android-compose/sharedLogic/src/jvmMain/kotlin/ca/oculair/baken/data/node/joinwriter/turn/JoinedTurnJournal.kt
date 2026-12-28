package ca.oculair.baken.data.node.joinwriter.turn

import ca.oculair.baken.data.controller.node.iroh.AtomicJsonFile
import ca.oculair.baken.data.model.RequestId
import ca.oculair.baken.data.node.carrier.HolderTurnFrame
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal class JoinedTurnJournal(root: Path) {
    private val file = root.resolve("holder-turns.json")

    @Synchronized
    fun reserve(id: RequestId): HolderTurnFrame? {
        val rows = read()
        replay(id, rows)?.let { return it }
        if (rows.size >= MAX_IDS) return HolderTurnFrame.Refused(id, "request store full")
        write(rows + (id.value to "unknown outcome"))
        return null
    }

    @Synchronized
    fun replay(id: RequestId): HolderTurnFrame? = replay(id, read())

    private fun replay(id: RequestId, rows: Map<String, String>): HolderTurnFrame? = rows[id.value]?.let { reason ->
        if (reason.isEmpty()) HolderTurnFrame.Completed(id) else HolderTurnFrame.Failed(id, reason)
    }

    @Synchronized
    fun finish(terminal: HolderTurnFrame) {
        val reason = when (terminal) {
            is HolderTurnFrame.Completed -> ""
            is HolderTurnFrame.Failed -> terminal.reason
            else -> error("Expected turn terminal")
        }
        write(read() + (terminal.id.value to reason))
    }

    private fun read(): Map<String, String> = if (Files.notExists(file, NOFOLLOW_LINKS)) emptyMap()
        else Json.decodeFromString(Files.readString(file))

    private fun write(rows: Map<String, String>) = AtomicJsonFile.write(file, Json.encodeToString(rows), requireAtomic = true)

    private companion object {
        const val MAX_IDS = 4096
    }
}

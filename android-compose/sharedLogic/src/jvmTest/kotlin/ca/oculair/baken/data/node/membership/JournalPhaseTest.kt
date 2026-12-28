package ca.oculair.baken.data.node.membership

import ca.oculair.baken.data.node.core.device.DeviceJournal
import ca.oculair.baken.data.node.core.device.DevicePins
import ca.oculair.baken.data.node.core.device.JournalPhase
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class JournalPhaseTest {
    @Test
    fun journalEncodingRemainsStable(): Unit {
        val names = setOf(
            "EMPTY", "OFFERED", "PAIRED", "PINNED", "ADDED", "COMMITTED",
            "LEGACY", "DRAINING", "CANCEL_ADD", "RETIRING", "REVOKE", "RETIRED",
        )
        val journal = DeviceJournal(DevicePins("shell", "core"), "chain", "head")
        val base = "{\"owner\":{\"shell\":\"shell\",\"core\":\"core\"},\"chain\":\"chain\",\"head\":\"head\""
        assertEquals(names, JournalPhase.entries.map { Json.encodeToString(it).removeSurrounding("\"") }.toSet())
        assertEquals("$base}", Json.encodeToString(journal))
        for (name in names - "EMPTY") {
            val stored = "$base,\"phase\":\"$name\"}"
            assertEquals(stored, Json.encodeToString(Json.decodeFromString<DeviceJournal>(stored)))
        }
        assertFailsWith<SerializationException> {
            Json.decodeFromString<DeviceJournal>("$base,\"phase\":\"UNKNOWN\"}")
        }
    }
}

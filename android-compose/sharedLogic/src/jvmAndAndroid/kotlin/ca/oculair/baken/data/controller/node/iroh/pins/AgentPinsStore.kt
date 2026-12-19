package ca.oculair.baken.data.controller.node.iroh.pins

import ca.oculair.baken.data.controller.node.iroh.AtomicJsonFile
import ca.oculair.baken.data.hoststate.HostStateFileLocks
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.pins.shared.AgentPinsSnapshot
import ca.oculair.baken.data.pins.wire.AgentPinsWire
import ca.oculair.baken.data.serialization.LettaJson
import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.attr
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString

/**
 * Where the list is kept. The stored state is exactly the wire's [AgentPinsSnapshot] (ordered agent
 * ids plus revision), so a host state export can carry it as one section unchanged.
 */
internal interface AgentPinsPersistence {
    /** The stored list; empty at revision 0 when nothing was ever stored. */
    fun read(): AgentPinsSnapshot

    /** Replaces the stored list. */
    fun write(state: AgentPinsSnapshot)
}

/** The list in memory: tests, and hosts without a state directory. */
internal class InMemoryAgentPinsPersistence(private var state: AgentPinsSnapshot = AgentPinsSnapshot()) : AgentPinsPersistence {
    override fun read(): AgentPinsSnapshot = state

    override fun write(state: AgentPinsSnapshot) {
        this.state = state
    }
}

/**
 * The list in one JSON file, replaced atomically. A missing file is an empty list at revision 0. A file
 * that does not decode is left as it is and every request is refused with `state_unreadable` (logged),
 * never silently reset, so no revision is ever issued twice.
 */
internal class FileAgentPinsPersistence(private val path: Path) : AgentPinsPersistence {
    override fun read(): AgentPinsSnapshot {
        if (!Files.exists(path)) return AgentPinsSnapshot()
        return try {
            LettaJson.persisted.decodeFromString<AgentPinsSnapshot>(String(Files.readAllBytes(path), Charsets.UTF_8))
        } catch (expectedCorruption: IllegalArgumentException) {
            // SerializationException is an IllegalArgumentException: a truncated or hand-edited file.
            val kind = expectedCorruption::class.simpleName
            Telemetry.event("AgentPinsHost", "state.unreadable", "class" attr kind, level = Telemetry.Level.WARN)
            throw AgentPinsRefusal(AgentPinsWire.STATE_UNREADABLE, expectedCorruption)
        }
    }

    override fun write(state: AgentPinsSnapshot) = AtomicJsonFile.write(path, LettaJson.persisted.encodeToString(state))
}

/** A refusal with one of the contract's codes. */
internal class AgentPinsRefusal(val code: String, cause: Throwable? = null) : Exception(code, cause)

/** What a write did: the list now, and whether it changed (and so must be pushed). */
internal class AgentPinsWrite(val snapshot: AgentPinsSnapshot, val changed: Boolean)

/**
 * Where a host keeps its pinned agents: [AgentPinsStore] over its own file, or the catalog shell document when the
 * host's core is that document's only writer ([CatalogAgentPinsBackend]). Both answer the v1 contract identically; a
 * refusal is an [AgentPinsRefusal].
 */
internal interface AgentPinsBackend {
    /** The list now. */
    suspend fun snapshot(): AgentPinsSnapshot

    /** Replaces the list when [expectedRevision] is current; else refuses with a revision conflict. */
    suspend fun set(agentIds: List<AgentId>, expectedRevision: Long): AgentPinsWrite
}

/**
 * The host's one list of pinned agents. Writes are serialized, so revisions are issued exactly once. Stores
 * over one file must share [lock] (see [HostStateFileLocks]), or two of them could accept writes against the
 * same revision and one would overwrite the other.
 */
internal class AgentPinsStore(
    private val persistence: AgentPinsPersistence,
    private val lock: Mutex = Mutex(),
) : AgentPinsBackend {
    /** The list now. */
    override suspend fun snapshot(): AgentPinsSnapshot = lock.withLock { persistence.read() }

    /** Replaces the list when [expectedRevision] is current; else refuses with a revision conflict. */
    override suspend fun set(agentIds: List<AgentId>, expectedRevision: Long): AgentPinsWrite = lock.withLock {
        val stored = persistence.read()
        if (stored.revision != expectedRevision) throw AgentPinsRefusal(AgentPinsWire.REVISION_CONFLICT)
        if (stored.agentIds == agentIds) return@withLock AgentPinsWrite(stored, changed = false)
        val next = AgentPinsSnapshot(stored.revision + 1, agentIds)
        persistence.write(next)
        AgentPinsWrite(next, changed = true)
    }
}

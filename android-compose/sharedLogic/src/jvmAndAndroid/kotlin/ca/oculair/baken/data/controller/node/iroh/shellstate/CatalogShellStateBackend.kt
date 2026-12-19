package ca.oculair.baken.data.controller.node.iroh.shellstate

import ca.oculair.baken.core.ffi.CoreException
import ca.oculair.baken.data.node.core.shell.CoreCatalogShell
import ca.oculair.baken.data.node.core.shell.CoreShellWrite
import ca.oculair.baken.data.serialization.LettaJson
import ca.oculair.baken.data.shellstate.ShellStateActor
import ca.oculair.baken.data.shellstate.ShellStateSnapshot
import ca.oculair.baken.data.shellstate.wire.ShellStateChange
import ca.oculair.baken.data.shellstate.wire.ShellStateWire
import ca.oculair.baken.data.shellstate.wire.toJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

/**
 * The shell state document kept in the catalog shell document, whose only writer is this host's core
 * (catalog-v1 §4, §6.5). The core applies the v1 contract itself (namespaces, compare-and-set, limits), so
 * this backend only carries the wire across. A catalog the core cannot read or write here answers
 * `state_unreadable`, like a file the host cannot decode.
 */
internal class CatalogShellStateBackend(private val shell: CoreCatalogShell) : ShellStateBackend {
    override suspend fun snapshot(): ShellStateSnapshot = unreadableOnCoreFailure {
        decode(LettaJson.adminRpc.parseToJsonElement(shell.stateJson()).jsonObject)
    }

    override suspend fun propose(changes: List<ShellStateChange>, actor: ShellStateActor): ShellStateWrite {
        // The catalog records people only; an agent's write keeps going to a host's own file.
        val user = actor as? ShellStateActor.User ?: throw ShellStateRefusal(ShellStateWire.INVALID_REQUEST)
        val params = buildJsonObject { put(ShellStateWire.CHANGES, JsonArray(changes.map(ShellStateChange::toJson))) }
        val answer = unreadableOnCoreFailure {
            LettaJson.adminRpc.parseToJsonElement(shell.propose(CoreShellWrite(params.toString(), user.clientId)))
        }
        return ShellStateWrite(decode(applied(answer.jsonObject)), changed = changedOf(answer.jsonObject))
    }

    private fun decode(document: JsonObject): ShellStateSnapshot =
        LettaJson.persisted.decodeFromJsonElement(ShellStateSnapshot.serializer(), document)
}

/** The document of a core write answer, or its v1 refusal thrown. */
private fun applied(answer: JsonObject): JsonObject {
    (answer[REFUSAL] as? JsonPrimitive)?.contentOrNull?.let { throw ShellStateRefusal(it) }
    return answer.getValue(DOCUMENT).jsonObject
}

private fun changedOf(answer: JsonObject): Boolean = (answer[CHANGED] as? JsonPrimitive)?.booleanOrNull == true

/** A core that refuses (not the shell's writer, no shell yet) or fails answers `state_unreadable`. */
private suspend fun <T> unreadableOnCoreFailure(read: suspend () -> T): T = try {
    read()
} catch (failure: CoreException) {
    throw ShellStateRefusal(ShellStateWire.STATE_UNREADABLE, failure)
}

private const val REFUSAL = "refusal"
private const val DOCUMENT = "document"
private const val CHANGED = "changed"

/**
 * The catalog shell when [catalog] offers one (this host's core is the shell's only writer), else the host's own
 * file; chosen per request, since the core may start or stop while the host runs.
 */
internal class SelectedShellStateBackend(
    private val files: ShellStateBackend,
    private val catalog: suspend () -> CoreCatalogShell?,
) : ShellStateBackend {
    private suspend fun current(): ShellStateBackend = catalog()?.let(::CatalogShellStateBackend) ?: files

    override suspend fun snapshot(): ShellStateSnapshot = current().snapshot()

    override suspend fun propose(changes: List<ShellStateChange>, actor: ShellStateActor): ShellStateWrite =
        current().propose(changes, actor)
}

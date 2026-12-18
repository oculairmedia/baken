package com.letta.mobile.data.controller.node.iroh.pins

import com.letta.mobile.core.ffi.CoreException
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.node.core.shell.CoreCatalogShell
import com.letta.mobile.data.node.core.shell.CoreShellWrite
import com.letta.mobile.data.shellstate.wire.ShellStateWire
import com.letta.mobile.data.pins.shared.AgentPinsSnapshot
import com.letta.mobile.data.pins.wire.AgentPinsWire
import com.letta.mobile.data.serialization.LettaJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * The pinned agents kept in the catalog shell document, whose only writer is this host's core (catalog-v1 §4,
 * §6.5). The core applies the v1 compare-and-set itself, so this backend only carries the wire across. A catalog
 * the core cannot read or write here answers `state_unreadable`, like a file the host cannot decode.
 */
internal class CatalogAgentPinsBackend(
    private val shell: CoreCatalogShell,
    /** Who the catalog records as asking: pins v1 carries no actor, so the host itself. */
    private val asker: String = ShellStateWire.LOCAL_CLIENT_ID,
) : AgentPinsBackend {
    override suspend fun snapshot(): AgentPinsSnapshot = unreadableOnCoreFailure {
        decode(LettaJson.adminRpc.parseToJsonElement(shell.pinsJson()).jsonObject)
    }

    override suspend fun set(agentIds: List<AgentId>, expectedRevision: Long): AgentPinsWrite {
        val params = buildJsonObject {
            put(AgentPinsWire.AGENT_IDS, JsonArray(agentIds.map { JsonPrimitive(it.value) }))
            put(AgentPinsWire.EXPECTED_REVISION, expectedRevision)
        }
        val answer = unreadableOnCoreFailure {
            LettaJson.adminRpc.parseToJsonElement(shell.setPins(CoreShellWrite(params.toString(), asker))).jsonObject
        }
        (answer[REFUSAL] as? JsonPrimitive)?.contentOrNull?.let { throw AgentPinsRefusal(it) }
        val changed = (answer[CHANGED] as? JsonPrimitive)?.booleanOrNull == true
        return AgentPinsWrite(decode(answer.getValue(DOCUMENT).jsonObject), changed)
    }

    private fun decode(list: JsonObject): AgentPinsSnapshot =
        LettaJson.persisted.decodeFromJsonElement(AgentPinsSnapshot.serializer(), list)

    private suspend fun <T> unreadableOnCoreFailure(read: suspend () -> T): T = try {
        read()
    } catch (failure: CoreException) {
        throw AgentPinsRefusal(AgentPinsWire.STATE_UNREADABLE, failure)
    }

    private companion object {
        const val REFUSAL = "refusal"
        const val DOCUMENT = "document"
        const val CHANGED = "changed"
    }
}

/**
 * The catalog shell when [catalog] offers one (this host's core is the shell's only writer), else the host's own
 * file; chosen per request, since the core may start or stop while the host runs.
 */
internal class SelectedAgentPinsBackend(
    private val files: AgentPinsBackend,
    private val catalog: suspend () -> CoreCatalogShell?,
) : AgentPinsBackend {
    private suspend fun current(): AgentPinsBackend = catalog()?.let { CatalogAgentPinsBackend(it) } ?: files

    override suspend fun snapshot(): AgentPinsSnapshot = current().snapshot()

    override suspend fun set(agentIds: List<AgentId>, expectedRevision: Long): AgentPinsWrite =
        current().set(agentIds, expectedRevision)
}

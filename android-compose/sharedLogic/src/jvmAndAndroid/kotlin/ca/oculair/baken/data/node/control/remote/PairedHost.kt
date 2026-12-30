package ca.oculair.baken.data.node.control.remote

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.Agent
import ca.oculair.baken.data.model.HostId
import ca.oculair.baken.data.node.control.AdoptResponse
import ca.oculair.baken.data.node.control.ControlGate
import ca.oculair.baken.data.node.control.AgentRequest
import ca.oculair.baken.data.node.control.ControlEpoch
import ca.oculair.baken.data.node.control.MoveRefusedException
import ca.oculair.baken.data.node.control.MoveRequest
import ca.oculair.baken.data.node.control.MoveResponse
import ca.oculair.baken.data.node.control.MoveTargetsResponse
import ca.oculair.baken.data.node.control.PairedPlacementSession
import ca.oculair.baken.data.node.control.PlacementResponse
import ca.oculair.baken.data.node.control.confirmsHolder
import ca.oculair.baken.data.node.control.redirectedEpoch
import ca.oculair.baken.data.node.core.CoreNodeId
import ca.oculair.baken.data.node.info.IrohEd25519Verifier
import ca.oculair.baken.data.node.info.NodeCoreBindingVerifier
import ca.oculair.baken.data.node.info.NodeInfo
import ca.oculair.baken.data.node.info.NodeInfoWire
import ca.oculair.baken.data.node.control.BoundProfile
import ca.oculair.baken.data.serialization.LettaJson
import ca.oculair.baken.data.transport.identity.TransportPeerId
import ca.oculair.baken.data.transport.iroh.IrohChannelTransport
import ca.oculair.baken.data.transport.iroh.IrohConnectionHandle
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement

/** The outcome of reading one authenticated host's execution-core binding. */
internal sealed interface PairedHostVerification {
    data class Verified(val host: PairedHost) : PairedHostVerification
    data object NoExecutionNode : PairedHostVerification
}

/** One authenticated dial. Never use a retrying channel executor for a mutation. */
internal class PairedHost private constructor(
    val session: PairedPlacementSession,
    private val handle: IrohConnectionHandle,
    val core: CoreNodeId,
    val models: List<String>,
) {
    /** Unknown only for a legacy host. Malformed or rejected reads must not downgrade to unchecked writes. */
    suspend fun boundProfiles(): Map<String, String>? {
        val method = "node.profiles.bound"
        if (method !in handle.serverCapabilities.orEmpty()) return null
        val reply = read<Map<String, List<BoundProfile>>>(method, "{}")
        check(reply.keys == setOf("profiles"))
        val rows = reply.getValue("profiles")
        val ids = rows.map { it.id }
        check(ids == ids.distinct().sorted())
        return rows.associate { it.id to it.displayName }
    }

    suspend fun currentModel(agent: AgentId): String? {
        val wire = rpc(session, handle, "agent.get", Json.encodeToString(AgentRequest(agent.value)))
        return LettaJson.adminRpc.decodeFromJsonElement<Agent>(wire).also { check(it.id == agent) }.model
    }

    suspend fun assign(agent: AgentId, profile: String) {
        val body = buildJsonObject {
            put("agent_id", agent.value)
            put("model", profile)
        }
        val wire = rpc(session, handle, "agent.update", body.toString())
        val saved = LettaJson.adminRpc.decodeFromJsonElement<Agent>(wire)
        check(saved.id == agent && saved.model == profile)
    }

    suspend fun placement(agent: AgentId): PlacementResponse {
        val response = read<PlacementResponse>("node.placement.get", Json.encodeToString(AgentRequest(agent.value)))
        check(response.nodeId == core.hex)
        return response
    }

    suspend fun adopt(agent: AgentId) {
        val current = placement(agent)
        check(current.placement == null && current.gate == ControlGate.Ungoverned)
        val result = read<AdoptResponse>("node.agent.adopt", Json.encodeToString(AgentRequest(agent.value)))
        check(result.nodeId == core.hex && result.epoch.claimant == core.hex)
        check(placement(agent).confirmsHolder(agent, result.epoch))
    }

    suspend fun targets(agent: AgentId, epoch: ControlEpoch): MoveTargetsResponse {
        val result = read<MoveTargetsResponse>("node.move.targets", Json.encodeToString(AgentRequest(agent.value)))
        check(result.epoch == epoch)
        check(result.targets.all { ID.matches(it.nodeId) && it.nodeId != core.hex })
        check(result.targets.distinctBy { it.nodeId }.size == result.targets.size)
        return result
    }

    suspend fun returnOffer(agent: AgentId, epoch: ControlEpoch): MoveTargetsResponse? {
        if (FETCH !in handle.serverCapabilities.orEmpty()) return null
        val result = read<MoveTargetsResponse>(FETCH, Json.encodeToString(ReturnRequest(agent.value, epoch, null)))
        check(result.epoch == epoch && result.targets.single().nodeId == core.hex)
        return result
    }

    private suspend fun bringHere(agent: AgentId, offer: MoveTargetsResponse) {
        check(FETCH in handle.serverCapabilities.orEmpty())
        check(placement(agent).redirectedEpoch(agent) == offer.epoch)
        val request = Json.encodeToString(ReturnRequest(agent.value, offer.epoch, offer.heads))
        val opened = read<MoveTargetsResponse>(FETCH, request).epoch
        check(opened.claimant == core.hex && opened.n > offer.epoch.n)
        val confirmed = kotlinx.coroutines.withTimeoutOrNull(5_000L) {
            while (!placement(agent).confirmsHolder(agent, opened)) kotlinx.coroutines.delay(100L)
            true
        }
        if (confirmed != true) throw MoveRefusedException("unknown")
    }

    suspend fun move(agent: AgentId, target: CoreNodeId, offer: MoveTargetsResponse) {
        if (target == core) return bringHere(agent, offer)
        check(placement(agent).confirmsHolder(agent, offer.epoch))
        val current = targets(agent, offer.epoch)
        check(current.heads == offer.heads)
        val row = current.targets.single { it.nodeId == target.hex }
        check(row.online)
        row.check?.reason?.let { throw MoveRefusedException(it) }
        val request = Json.encodeToString(MoveRequest(agent.value, target.hex))
        val opened = read<MoveResponse>("node.agent.move", request).epoch
        check(opened.claimant == target.hex && opened.n > offer.epoch.n)
        check(placement(agent).redirectedEpoch(agent) == opened)
    }

    private suspend inline fun <reified T> read(method: String, body: String): T {
        val wire = rpc(session, handle, method, body)
        return Json.decodeFromJsonElement<T>(wire).also { check(Json.encodeToJsonElement(it) == wire) }
    }

    companion object {
        private const val FETCH = "node.agent.fetch"
        private val ID = Regex("[0-9a-f]{64}")
        private val verifier = NodeCoreBindingVerifier(IrohEd25519Verifier)

        suspend fun verify(transport: IrohChannelTransport, handle: IrohConnectionHandle): PairedHost =
            when (val read = read(transport, handle)) {
                is PairedHostVerification.Verified -> read.host
                PairedHostVerification.NoExecutionNode -> error("Authenticated host reports no execution node")
            }

        /**
         * Reads a host's binding without weakening verification. Only a missing or null `core_binding` is known absence;
         * every malformed, rejected, disconnected, or failed answer remains an error for callers to retry.
         */
        suspend fun read(transport: IrohChannelTransport, handle: IrohConnectionHandle): PairedHostVerification {
            val endpoint = HostId(checkNotNull(transport.hostNodeId))
            val session = checkNotNull(PairedPlacementSession.capture(transport, endpoint))
            check(session.owns(handle))
            val wire = rpc(session, handle, NodeInfoWire.METHOD, "{}")
            val info = LettaJson.adminRpc.decodeFromJsonElement<NodeInfo>(wire)
            if (info.coreBinding == null) {
                val binding = (wire as? JsonObject)?.get("core_binding")
                if (binding == null || binding is JsonNull) return PairedHostVerification.NoExecutionNode
                error("Malformed core binding")
            }
            val id = checkNotNull(verifier.verifiedCoreNodeId(TransportPeerId(endpoint.value), info))
            return PairedHostVerification.Verified(PairedHost(session, handle, CoreNodeId(id), info.models))
        }

        private suspend fun rpc(
            session: PairedPlacementSession,
            handle: IrohConnectionHandle,
            method: String,
            body: String,
        ): JsonElement {
            check(session.isCurrent())
            val reply = handle.adminRpc(method, "", body)
            check(session.isCurrent())
            if (method == FETCH && !reply.success) throw MoveRefusedException(reply.error ?: "unknown")
            check(reply.requestId.isNotBlank() && reply.success && reply.error == null)
            return checkNotNull(reply.result)
        }
    }
}

@kotlinx.serialization.Serializable
private data class ReturnRequest(
    @kotlinx.serialization.SerialName("agent_id") val agentId: String,
    val epoch: ControlEpoch,
    val heads: List<String>?,
)

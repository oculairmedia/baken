package ca.oculair.baken.data.node.placement.remote

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.control.ExecutionPicker
import ca.oculair.baken.data.node.control.ExecutionPickerActions
import ca.oculair.baken.data.node.control.ExecutionPickerFactory
import ca.oculair.baken.data.node.control.ExecutionPickerInput
import ca.oculair.baken.data.node.control.ExecutionPickerSource
import ca.oculair.baken.data.node.control.MoveTargets
import ca.oculair.baken.data.node.control.TargetCheck
import ca.oculair.baken.data.node.core.CoreNodeId
import ca.oculair.baken.data.node.membership.ConstellationMember
import ca.oculair.baken.data.node.membership.ConstellationRoster
import ca.oculair.baken.data.node.membership.MemberPresence
import ca.oculair.baken.data.node.membership.MemberState
import ca.oculair.baken.data.node.placement.AgentPlacement
import ca.oculair.baken.data.node.placement.AgentReplication
import ca.oculair.baken.data.node.placement.AgentReplicationSource
import ca.oculair.baken.data.node.placement.HolderPresence
import ca.oculair.baken.data.node.placement.ReplicationIndicator
import ca.oculair.baken.data.node.placement.ReplicationStatus
import ca.oculair.baken.data.repository.modelcontrol.AdminRpcInvoker
import ca.oculair.baken.data.repository.modelcontrol.ModelControlException
import ca.oculair.baken.data.serialization.LettaJson
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Read-only host admin RPC method serving placement + target summary for core-less clients (web, d0oir.133). */
const val NODE_PLACEMENT_VIEW = "node.placement.view"

/** Wire response of [NODE_PLACEMENT_VIEW]. */
@Serializable
data class RemotePlacementViewResponse(
    @SerialName("host_node_id") val hostNodeId: String,
    val placement: RemotePlacementSnapshot? = null,
    val targets: List<RemotePlacementTarget> = emptyList(),
)

/** Host-observed placement and replication state for one agent. */
@Serializable
data class RemotePlacementSnapshot(
    @SerialName("agent_id") val agentId: String,
    @SerialName("holder_node_id") val holderNodeId: String? = null,
    @SerialName("holder_name") val holderName: String? = null,
    @SerialName("holder_online") val holderOnline: Boolean = true,
    @SerialName("holder_last_seen_ms") val holderLastSeenMs: Long? = null,
    val state: String,
    @SerialName("epoch_n") val epochN: Long,
    @SerialName("epoch_claimant") val epochClaimant: String,
    val behind: Long = 0,
)

/** Read-only constellation member summary returned by [NODE_PLACEMENT_VIEW] (no secrets or raw endpoints). */
@Serializable
data class RemotePlacementTarget(
    @SerialName("node_id") val nodeId: String,
    val name: String? = null,
    val online: Boolean = false,
    val eligible: Boolean = true,
    val reason: String? = null,
)

/**
 * Calls [NODE_PLACEMENT_VIEW] over an authenticated [AdminRpcInvoker]. Returns `null` cleanly when the host has no
 * running core (`core_off`), does not implement the method (`Unknown method`), or is disconnected.
 */
class RemotePlacementViewClient(
    private val invoker: AdminRpcInvoker,
    private val json: Json = LettaJson.adminRpc,
) {
    /** Reads the host's placement view for [agent], or null when unavailable. */
    suspend fun read(agent: AgentId): RemotePlacementViewResponse? = try {
        val params = buildJsonObject { put("agent_id", agent.value) }
        val result = invoker.invoke(NODE_PLACEMENT_VIEW, params) ?: return null
        json.decodeFromJsonElement(RemotePlacementViewResponse.serializer(), result)
    } catch (_: ModelControlException) {
        null
    } catch (_: SerializationException) {
        null
    }
}

/**
 * Read-only [AgentReplicationSource] and [ExecutionPickerSource] backed by [RemotePlacementViewClient] for hosts
 * without a local core node (the browser, d0oir.133). Never polls, never scans the roster on connect, and never
 * enables mutating moves (`canMove = false`).
 */
class RemotePlacementViewBindings(private val client: RemotePlacementViewClient) {
    private val refreshTick = MutableStateFlow(0L)

    /** Triggers an on-demand re-read for any open observer (e.g. on host push invalidation or manual retry). */
    fun refresh() {
        refreshTick.value += 1L
    }

    /** Per-agent replication indicator derived from [NODE_PLACEMENT_VIEW]. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val replicationSource: AgentReplicationSource = AgentReplicationSource { agent ->
        refreshTick.flatMapLatest {
            flow {
                emit(client.read(agent)?.toAgentReplication())
            }
        }
    }

    /** Read-only execution picker source (`canMove = false`, `canRunNextTurn = false`). */
    val executionPickers: ExecutionPickerSource = ExecutionPickerSource(flowOf(ReadOnlyPickerFactory()))

    private inner class ReadOnlyPickerFactory : ExecutionPickerFactory, ExecutionPickerActions {
        @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
        override fun create(agent: AgentId, scope: CoroutineScope): ExecutionPicker {
            val inputs: Flow<ExecutionPickerInput> = refreshTick.flatMapLatest {
                flow {
                    val response = client.read(agent)
                    emit(response?.toReadOnlyPickerInput(agent) ?: emptyPickerInput(agent))
                }
            }
            return ExecutionPicker(agent, inputs, this, scope)
        }

        override suspend fun runNextTurn(agent: AgentId, target: CoreNodeId): Result<Unit> =
            Result.failure(UnsupportedOperationException("Read-only web view"))

        override suspend fun moveNow(agent: AgentId, target: CoreNodeId): Result<Unit> =
            Result.failure(UnsupportedOperationException("Read-only web view"))

        override fun refresh(agent: AgentId) = this@RemotePlacementViewBindings.refresh()
    }
}

/** Converts a host [RemotePlacementViewResponse] into the shell's [AgentReplication]. */
internal fun RemotePlacementViewResponse.toAgentReplication(): AgentReplication? {
    val snapshot = placement ?: return null
    val status = ReplicationStatus(
        holder = snapshot.holderNodeId,
        state = snapshot.state,
        behind = snapshot.behind.coerceAtLeast(0L),
    )
    val presence = HolderPresence(
        online = snapshot.holderOnline,
        lastSeen = snapshot.holderLastSeenMs?.let { Instant.fromEpochMilliseconds(it) },
    )
    // Web is a viewer without a local core node, so self is never a holder (uses empty self id).
    val indicator = ReplicationIndicator.of(status, self = "", holder = presence) ?: return null
    val name = snapshot.holderName?.takeIf(String::isNotBlank)
        ?: snapshot.holderNodeId?.take(SHORT_ID)
    return AgentReplication(indicator, name)
}

/** Converts a host [RemotePlacementViewResponse] into a read-only [ExecutionPickerInput] (`canMove = false`). */
internal fun RemotePlacementViewResponse.toReadOnlyPickerInput(agent: AgentId): ExecutionPickerInput {
    val hostId = CoreNodeId(hostNodeId)
    val members = targets.map { target ->
        val capabilities = if (target.eligible) setOf("node.execute", "store") else emptySet()
        ConstellationMember(
            id = CoreNodeId(target.nodeId),
            name = target.name,
            state = MemberState.ACTIVE,
            capabilities = capabilities,
            presence = if (target.online) MemberPresence.Online else MemberPresence.Unknown,
        )
    }
    val roster = ConstellationRoster(constellation = "", self = hostId, members = members)
    val agentPlacement = placement?.let { snap ->
        AgentPlacement(
            agentId = agent,
            holderNodeId = snap.holderNodeId,
            epochN = snap.epochN,
            epochClaimant = snap.epochClaimant,
            state = snap.state,
            retryAfterMs = null,
        )
    }
    val moveTargets = placement?.let { snap ->
        val onlineMap = targets.associate { CoreNodeId(it.nodeId) to it.online }
        val checksMap = targets.mapNotNull { target ->
            target.reason?.let { reason -> CoreNodeId(target.nodeId) to TargetCheck(reason) }
        }.toMap()
        MoveTargets(snap.epochN, snap.epochClaimant, emptySet(), onlineMap, checksMap)
    }
    return ExecutionPickerInput(
        agent = agent,
        roster = roster,
        placement = agentPlacement,
        moveTargets = moveTargets,
        canMove = false,
        canRunNextTurn = false,
    )
}

private fun emptyPickerInput(agent: AgentId): ExecutionPickerInput = ExecutionPickerInput(
    agent = agent,
    roster = ConstellationRoster("", CoreNodeId("0".repeat(NODE_ID_HEX_LENGTH)), emptyList()),
    placement = null,
    canMove = false,
    canRunNextTurn = false,
)

private const val SHORT_ID = 8
private const val NODE_ID_HEX_LENGTH = 64

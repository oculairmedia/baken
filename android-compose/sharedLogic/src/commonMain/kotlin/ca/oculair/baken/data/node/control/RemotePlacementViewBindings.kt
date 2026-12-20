package ca.oculair.baken.data.node.control

import ca.oculair.baken.data.model.AgentId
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
import ca.oculair.baken.data.node.placement.remote.NODE_PLACEMENT_VIEW
import ca.oculair.baken.data.node.placement.remote.RemotePlacementViewClient
import ca.oculair.baken.data.node.placement.remote.RemotePlacementViewResponse
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf

/**
 * Read-only [AgentReplicationSource] and [ExecutionPickerSource] backed by [RemotePlacementViewClient] for hosts
 * without a local core node (the browser). Never polls, never scans the roster on connect, and never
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

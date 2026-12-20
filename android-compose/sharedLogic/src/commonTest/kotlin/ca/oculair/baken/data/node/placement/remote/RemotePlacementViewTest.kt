package ca.oculair.baken.data.node.placement.remote

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.control.RemotePlacementViewBindings
import ca.oculair.baken.data.node.control.ExecutionAction
import ca.oculair.baken.data.node.control.ExecutionBlock
import ca.oculair.baken.data.node.core.CoreNodeId
import ca.oculair.baken.data.node.placement.ReplicationIndicator
import ca.oculair.baken.data.repository.modelcontrol.AdminRpcInvoker
import ca.oculair.baken.data.repository.modelcontrol.ModelControlException
import ca.oculair.baken.data.serialization.LettaJson
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject

class RemotePlacementViewTest {
    private val hostId = "a".repeat(64)
    private val peerId = "b".repeat(64)
    private val agent = AgentId("agent-web-1")

    private fun invokerReturning(response: RemotePlacementViewResponse) = AdminRpcInvoker { method, _ ->
        assertEquals(NODE_PLACEMENT_VIEW, method)
        LettaJson.adminRpc.encodeToJsonElement(RemotePlacementViewResponse.serializer(), response)
    }

    @Test
    fun replicationSourceMapsCaughtUpBehindOfflineAndMovingStates() = runTest {
        val caughtUp = RemotePlacementViewResponse(
            hostNodeId = hostId,
            placement = RemotePlacementSnapshot(
                agentId = agent.value,
                holderNodeId = hostId,
                holderName = "linux-host",
                holderOnline = true,
                state = "active",
                epochN = 3,
                epochClaimant = hostId,
                behind = 0,
            ),
        )
        val caughtUpRep = RemotePlacementViewBindings(RemotePlacementViewClient(invokerReturning(caughtUp)))
            .replicationSource.of(agent).first()!!
        assertEquals(ReplicationIndicator.CaughtUp, caughtUpRep.indicator)
        assertEquals("linux-host", caughtUpRep.holderName)

        val behind = caughtUp.copy(placement = caughtUp.placement!!.copy(behind = 4))
        val behindRep = RemotePlacementViewBindings(RemotePlacementViewClient(invokerReturning(behind)))
            .replicationSource.of(agent).first()!!
        assertEquals(ReplicationIndicator.Behind(4), behindRep.indicator)

        val offline = caughtUp.copy(
            placement = caughtUp.placement!!.copy(holderOnline = false, holderLastSeenMs = 1_700_000_000_000L),
        )
        val offlineRep = RemotePlacementViewBindings(RemotePlacementViewClient(invokerReturning(offline)))
            .replicationSource.of(agent).first()!!
        assertEquals(
            ReplicationIndicator.HolderOffline(Instant.fromEpochMilliseconds(1_700_000_000_000L)),
            offlineRep.indicator,
        )

        val moving = caughtUp.copy(placement = caughtUp.placement!!.copy(state = "moving"))
        val movingRep = RemotePlacementViewBindings(RemotePlacementViewClient(invokerReturning(moving)))
            .replicationSource.of(agent).first()!!
        assertEquals(ReplicationIndicator.Moving, movingRep.indicator)
    }

    @Test
    fun readOnlyPickerShowsTargetsWithMoveDisabledAndNeverCallsMove() = runTest {
        val methodsCalled = mutableListOf<String>()
        val response = RemotePlacementViewResponse(
            hostNodeId = hostId,
            placement = RemotePlacementSnapshot(
                agentId = agent.value,
                holderNodeId = hostId,
                holderName = "linux-host",
                holderOnline = true,
                state = "active",
                epochN = 1,
                epochClaimant = hostId,
            ),
            targets = listOf(
                RemotePlacementTarget(hostId, "linux-host", online = true, eligible = true),
                RemotePlacementTarget(peerId, "windows-desktop", online = true, eligible = true),
            ),
        )
        val invoker = AdminRpcInvoker { method, _: JsonObject ->
            methodsCalled += method
            LettaJson.adminRpc.encodeToJsonElement(RemotePlacementViewResponse.serializer(), response)
        }
        val bindings = RemotePlacementViewBindings(RemotePlacementViewClient(invoker))
        val factory = bindings.executionPickers.factories.first()!!
        val picker = factory.create(agent, backgroundScope)
        val state = picker.state.first { !it.loading }

        assertEquals(2, state.targets.size)
        val hostTarget = state.target(CoreNodeId(hostId))!!
        assertTrue(hostTarget.isCurrentExecutor)
        val peerTarget = state.target(CoreNodeId(peerId))!!
        assertFalse(peerTarget.action(ExecutionAction.MOVE_NOW).enabled)
        assertEquals(ExecutionBlock.MOVE_NOT_BOUND, peerTarget.action(ExecutionAction.MOVE_NOW).blockedBy)

        // Attempting to choose move does nothing and never calls node.agent.move.
        picker.choose(CoreNodeId(peerId), ExecutionAction.MOVE_NOW)
        assertEquals(listOf(NODE_PLACEMENT_VIEW), methodsCalled)
    }

    @Test
    fun unavailableHostOrUnknownMethodReturnsNullCleanly() = runTest {
        val unknown = AdminRpcInvoker { _, _ -> throw ModelControlException("Unknown method: node.placement.view") }
        assertNull(RemotePlacementViewBindings(RemotePlacementViewClient(unknown)).replicationSource.of(agent).first())

        val coreOff = AdminRpcInvoker { _, _ -> throw ModelControlException("core_off") }
        assertNull(RemotePlacementViewBindings(RemotePlacementViewClient(coreOff)).replicationSource.of(agent).first())
    }
}

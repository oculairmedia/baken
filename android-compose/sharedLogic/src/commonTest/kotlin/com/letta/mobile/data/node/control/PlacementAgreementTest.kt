package com.letta.mobile.data.node.control

import com.letta.mobile.data.model.AgentId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlacementAgreementTest {
    private val agent = AgentId("scratch-agent")
    private val source = "aa".repeat(32)
    private val holder = "bb".repeat(32)
    private val epoch = ControlEpoch(2uL, holder)
    private val placement = ControlPlacement(agent.value, holder, epoch, "active")
    private val redirect = PlacementResponse(placement, "not_holder", source)
    private val active = PlacementResponse(placement, "active", holder)

    @Test
    fun onlyTheServingHolderInTheExactEpochConfirmsTheRedirect() {
        assertEquals(epoch, redirect.redirectedEpoch(agent))
        assertTrue(active.confirmsHolder(agent, epoch))
        assertFalse(active.confirmsHolder(agent, epoch.copy(n = 1uL)))
        assertFalse(active.copy(nodeId = source).confirmsHolder(agent, epoch))
        assertFalse(active.copy(placement = null).confirmsHolder(agent, epoch))
        assertFalse(redirect.confirmsHolder(agent, epoch))
        assertNull(active.redirectedEpoch(agent))
        assertNull(redirect.copy(nodeId = holder).redirectedEpoch(agent))
        assertNull(redirect.copy(nodeId = source.uppercase()).redirectedEpoch(agent))
    }

    @Test
    fun aSealedMoveOrUnknownGateDoesNotNameAnActiveDestination() {
        val sealing = ControlPlacement(agent.value, holder, ControlEpoch(1uL, source), "moving", 2_000L)
        assertNull(redirect.copy(placement = sealing).redirectedEpoch(agent))
        assertNull(PlacementResponse(placement, "future", source).redirectedEpoch(agent))
        assertFalse(PlacementResponse(placement, "future", holder).confirmsHolder(agent, epoch))
        assertFalse(PlacementResponse(placement, "moving", holder).confirmsHolder(agent, epoch))
    }

    @Test
    fun onlyTheOriginalSourceCanReaffirmTheSameRedirect() {
        assertTrue(redirect.copy().reaffirmsRedirect(agent, redirect))
        assertFalse(redirect.copy(nodeId = "cc".repeat(32)).reaffirmsRedirect(agent, redirect))
        val newer = placement.copy(epoch = epoch.copy(n = 3uL))
        assertFalse(redirect.copy(placement = newer).reaffirmsRedirect(agent, redirect))
        assertFalse(active.reaffirmsRedirect(agent, redirect))
        assertFalse(redirect.reaffirmsRedirect(agent, active))
        val absent = redirect.copy(placement = null)
        assertFalse(absent.reaffirmsRedirect(agent, absent))
    }

    @Test
    fun invalidPlacementCannotSupplyEitherHalfOfTheProof() {
        val truncated = holder.dropLast(1)
        val invalid = listOf(
            placement.copy(agentId = "different-agent"),
            placement.copy(holderNodeId = null),
            placement.copy(holderNodeId = source),
            placement.copy(epoch = ControlEpoch(0uL, holder)),
            placement.copy(epoch = ControlEpoch(2uL, source)),
            placement.copy(holderNodeId = truncated, epoch = ControlEpoch(2uL, truncated)),
            placement.copy(retryAfterMs = 2_000L),
            ControlPlacement(agent.value, holder, epoch, "future"),
        )
        for (record in invalid) {
            assertNull(redirect.copy(placement = record).redirectedEpoch(agent))
            val destination = PlacementResponse(record, "active", record.epoch.claimant)
            assertFalse(destination.confirmsHolder(agent, record.epoch))
        }
    }
}

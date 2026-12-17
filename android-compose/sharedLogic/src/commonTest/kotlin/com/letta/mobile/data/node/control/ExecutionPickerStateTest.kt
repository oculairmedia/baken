package com.letta.mobile.data.node.control

import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.node.core.CoreNodeId
import com.letta.mobile.data.node.membership.ConstellationMember
import com.letta.mobile.data.node.membership.ConstellationRoster
import com.letta.mobile.data.node.membership.MemberPresence
import com.letta.mobile.data.node.membership.MemberState
import com.letta.mobile.data.node.placement.AgentPlacement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class ExecutionPickerStateTest {
    private val agent = AgentId("agent-1")
    private val phone = CoreNodeId("a".repeat(HEX))
    private val laptop = CoreNodeId("b".repeat(HEX))
    private val server = CoreNodeId("c".repeat(HEX))
    private val browser = CoreNodeId("d".repeat(HEX))
    private val old = CoreNodeId("e".repeat(HEX))
    private val kiosk = CoreNodeId("f".repeat(HEX))
    private val rotated = CoreNodeId("1".repeat(HEX))

    private val runs = setOf("node.execute", "store", "ui")
    private val everyone = listOf(
        ConstellationMember(phone, "phone", MemberState.ACTIVE, runs),
        ConstellationMember(laptop, "laptop", MemberState.ACTIVE, runs),
        ConstellationMember(server, "server", MemberState.ACTIVE, setOf("node.execute", "store")),
        ConstellationMember(browser, "browser", MemberState.ACTIVE, setOf("ui", "catalog")),
        ConstellationMember(old, "old tablet", MemberState.REVOKED, emptySet()),
        ConstellationMember(kiosk, "kiosk", MemberState.ACTIVE, setOf("ui", "catalog", "store")),
        ConstellationMember(rotated, "retired key", MemberState.ROTATED, emptySet()),
    )
    private val roster = ConstellationRoster("c0ffee", phone, everyone)
    private val live = ExecutionProbe(reachable = true, moveSupported = true)

    private fun held(by: CoreNodeId, state: String = "active") =
        AgentPlacement(agent, by.hex, epochN = 3, epochClaimant = by.hex, state = state, retryAfterMs = null)

    private fun input(
        placement: AgentPlacement? = held(phone),
        probes: Map<CoreNodeId, ExecutionProbe> = mapOf(laptop to live, server to live),
        canMove: Boolean = true,
        canRunNextTurn: Boolean = false,
        members: List<ConstellationMember> = everyone,
    ) = ExecutionPickerInput(agent, roster.copy(members = members), placement, probes, canMove, canRunNextTurn)

    private fun ExecutionPickerState.of(node: CoreNodeId) = checkNotNull(target(node)) { "$node is not listed" }

    private fun withPresence(node: CoreNodeId, presence: MemberPresence) =
        everyone.map { if (it.id == node) it.copy(presence = presence) else it }

    @Test
    fun aMemberTheCoreIsInContactWithNowIsReachableWithoutAProbeButCannotBeMovedToUnconfirmed() {
        val state = input(probes = emptyMap(), members = withPresence(server, MemberPresence.Online)).toState()
        assertNull(state.of(server).unavailable, "presence says the core is in contact with it")
        val move = state.of(server).action(ExecutionAction.MOVE_NOW)
        assertEquals(ExecutionBlock.MOVE_UNSUPPORTED, move.blockedBy, "no probe confirmed a takeover")
        assertEquals(ExecutionBlock.OFFLINE, state.of(laptop).unavailable, "no presence and no probe")
    }

    @Test
    fun noPresenceIsNotEvidenceOfOfflineAndALastSeenMemberNeedsAProbe() {
        val unknown = input(members = withPresence(server, MemberPresence.Unknown)).toState()
        assertNull(unknown.of(server).unavailable, "the probe still confirms it")
        val seen = MemberPresence.LastSeen(Instant.fromEpochMilliseconds(1))
        val earlier = input(probes = emptyMap(), members = withPresence(server, seen)).toState()
        assertEquals(ExecutionBlock.OFFLINE, earlier.of(server).unavailable)
        assertNull(input(members = withPresence(server, seen)).toState().of(server).unavailable, "an authenticated probe session wins")
    }

    @Test
    fun anUnknownPlacementIsNotNoHolderShowsNoExecutorAndOffersNoMove() {
        val state = input(placement = held(phone), canMove = true).copy(placementUnknown = true).toState()
        assertTrue(state.placementUnknown)
        assertTrue(state.targets.none { it.isCurrentExecutor }, "the stale holder is not shown")
        listOf(phone, laptop, server).forEach { node ->
            assertEquals(ExecutionBlock.PLACEMENT_UNKNOWN, state.of(node).action(ExecutionAction.MOVE_NOW).blockedBy, "$node")
        }
        val none = input(placement = null).toState()
        val noHolder = none.of(server).action(ExecutionAction.MOVE_NOW).blockedBy
        assertEquals(ExecutionBlock.NO_HOLDER, noHolder, "no placement is still no holder")
        assertFalse(none.placementUnknown)
    }

    @Test
    fun theRosterIsNotReadYetSoThePickerLoadsWithNoTargets() {
        val state = ExecutionPickerInput(agent, roster = null, placement = null).toState()
        assertTrue(state.loading)
        assertTrue(state.targets.isEmpty())
    }

    @Test
    fun thisDeviceAndTheNodesThatRunAgentsAreListedTheExecutorFirst() {
        val state = input(placement = held(laptop)).toState()
        assertFalse(state.loading)
        assertEquals(listOf(laptop, phone, server), state.targets.take(3).map { it.node })
        assertTrue(state.of(laptop).isCurrentExecutor)
        assertTrue(state.of(phone).isThisDevice)
        assertFalse(state.of(laptop).isThisDevice)
    }

    @Test
    fun aBrowserAndAReadOnlyKioskAreNeverListedWhateverTheyHold() {
        val state = input().toState()
        assertNull(state.target(browser), "a browser holds no node.execute")
        assertNull(state.target(kiosk), "a kiosk stores a replica but runs nothing")
        val withReplica = everyone.map { if (it.id == browser) it.copy(capabilities = setOf("ui", "store", "catalog")) else it }
        assertNull(input(members = withReplica).toState().target(browser), "a replica does not make a browser a target")
    }

    @Test
    fun aRevokedMemberIsListedAsUnavailableWithItsReasonAndOffersNothing() {
        val gone = input().toState().of(old)
        assertEquals(ExecutionBlock.REVOKED, gone.unavailable)
        assertFalse(gone.available)
        ExecutionAction.entries.forEach { assertEquals(ExecutionBlock.REVOKED, gone.action(it).blockedBy) }
    }

    @Test
    fun aMemberOnANewKeyIsUnavailableBecauseItsOldKeyIsRetired() {
        assertEquals(ExecutionBlock.ROTATED, input().toState().of(rotated).unavailable)
    }

    @Test
    fun aMemberWithNoConfirmedSessionIsUnavailableBecauseItIsOffline() {
        val state = input(probes = mapOf(laptop to ExecutionProbe(reachable = false, moveSupported = false))).toState()
        assertEquals(ExecutionBlock.OFFLINE, state.of(laptop).unavailable, "the probe said unreachable")
        assertEquals(ExecutionBlock.OFFLINE, state.of(server).unavailable, "no probe answer at all")
        assertFalse(state.of(laptop).action(ExecutionAction.MOVE_NOW).enabled)
    }

    @Test
    fun aReachableMemberThatCannotTakeAnAgentOverCannotBeMovedToButIsStillAvailable() {
        val noTakeover = ExecutionProbe(reachable = true, moveSupported = false)
        val laptopRow = input(probes = mapOf(laptop to noTakeover, server to live)).toState().of(laptop)
        assertTrue(laptopRow.available)
        assertEquals(ExecutionBlock.MOVE_UNSUPPORTED, laptopRow.action(ExecutionAction.MOVE_NOW).blockedBy)
        assertEquals(live, ExecutionProbe(true, true))
    }

    @Test
    fun movingWhenTheHostSupportsItIsOfferedOnAReachableSupportedMember() {
        val row = input().toState().of(server)
        assertNull(row.action(ExecutionAction.MOVE_NOW).blockedBy)
        assertTrue(row.action(ExecutionAction.MOVE_NOW).enabled)
    }

    @Test
    fun runningTheNextTurnThereIsDisabledWithTheMissingSeamStatedUntilTheHostBindsIt() {
        val row = input().toState().of(server)
        assertEquals(ExecutionBlock.TURN_ROUTING_MISSING, row.action(ExecutionAction.RUN_NEXT_TURN).blockedBy)
        assertTrue(ExecutionBlock.TURN_ROUTING_MISSING.text.startsWith("Not available yet"))
        assertTrue(input(canRunNextTurn = true).toState().of(server).action(ExecutionAction.RUN_NEXT_TURN).enabled)
    }

    @Test
    fun theTwoActionsAreDistinctWithTheirOwnWordsAndTheirOwnState() {
        assertNotEquals(ExecutionAction.RUN_NEXT_TURN, ExecutionAction.MOVE_NOW)
        assertEquals("Run the next turn there", ExecutionAction.RUN_NEXT_TURN.label)
        assertEquals("Move now", ExecutionAction.MOVE_NOW.label)
        val row = input(canRunNextTurn = true, canMove = false).toState().of(server)
        assertEquals(listOf(ExecutionAction.RUN_NEXT_TURN, ExecutionAction.MOVE_NOW), row.actions.map { it.action })
        assertTrue(row.action(ExecutionAction.RUN_NEXT_TURN).enabled, "one turn there does not need a move")
        assertEquals(ExecutionBlock.MOVE_NOT_BOUND, row.action(ExecutionAction.MOVE_NOW).blockedBy)
    }

    @Test
    fun theExecutorOffersNeitherActionBecauseTheAgentAlreadyRunsThere() {
        val here = input().toState().of(phone)
        assertTrue(here.isCurrentExecutor)
        ExecutionAction.entries.forEach { assertEquals(ExecutionBlock.ALREADY_RUNS_HERE, here.action(it).blockedBy) }
        assertTrue(here.available, "the executor is a usable target, only both actions are redundant")
    }

    @Test
    fun whilePlacementIsMovingNoTargetIsTheExecutorAndEveryActionWaits() {
        val state = input(placement = held(laptop, state = "moving")).toState()
        assertTrue(state.moving)
        assertTrue(state.targets.none { it.isCurrentExecutor }, "the old holder stays only until the move is confirmed")
        state.targets.filter { it.available }.forEach { row ->
            ExecutionAction.entries.forEach { assertEquals(ExecutionBlock.MOVING, row.action(it).blockedBy) }
        }
    }

    @Test
    fun anAgentNobodyHoldsCannotBeMovedFromAnywhereButTheTurnReasonStaysTheMissingSeam() {
        val placeless = AgentPlacement(agent, null, 1, laptop.hex, "placeless", null)
        val row = input(placement = placeless).toState().of(server)
        assertEquals(ExecutionBlock.NO_HOLDER, row.action(ExecutionAction.MOVE_NOW).blockedBy)
        assertEquals(ExecutionBlock.TURN_ROUTING_MISSING, row.action(ExecutionAction.RUN_NEXT_TURN).blockedBy)
        assertEquals(ExecutionBlock.NO_HOLDER, input(placement = null).toState().of(server).action(ExecutionAction.MOVE_NOW).blockedBy)
    }

    @Test
    fun anUnnamedMemberShowsAShortIdAndNeverAnEmptyName() {
        val unnamed = everyone.map { if (it.id == server) it.copy(name = null) else it }
        assertEquals("Device cccccccc", input(members = unnamed).toState().of(server).name)
    }

    @Test
    fun aFailedActionIsReportedOnTheStateAndNothingElseChanges() {
        val state = input().toState(failure = ExecutionBlock.MOVE_FAILED)
        assertEquals(ExecutionBlock.MOVE_FAILED, state.failure)
        assertEquals(input().toState().targets, state.targets)
    }

    private companion object {
        const val HEX = 64
    }
}

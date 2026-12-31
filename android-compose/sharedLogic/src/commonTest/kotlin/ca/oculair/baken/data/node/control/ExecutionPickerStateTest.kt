package ca.oculair.baken.data.node.control

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.core.CoreNodeId
import ca.oculair.baken.data.node.membership.ConstellationMember
import ca.oculair.baken.data.node.membership.ConstellationRoster
import ca.oculair.baken.data.node.membership.MemberPresence
import ca.oculair.baken.data.node.membership.MemberState
import ca.oculair.baken.data.node.placement.AgentPlacement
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

    private fun held(by: CoreNodeId, state: String = "active") =
        AgentPlacement(agent, by.hex, epochN = 3, epochClaimant = by.hex, state = state, retryAfterMs = null)

    /** The holder (phone) sees [online] online; every other eligible member is a target it is not in contact with. */
    private fun targets(online: Set<CoreNodeId> = setOf(laptop, server), heads: Set<String> = setOf("h1"), epoch: Long = 3) =
        MoveTargets(epoch, phone.hex, heads, listOf(laptop, server).associateWith { it in online })

    /** The holder (phone) can move; set `canMove` / `canRunNextTurn` with `copy` where a test needs otherwise. */
    private fun input(
        placement: AgentPlacement? = held(phone),
        moveTargets: MoveTargets? = targets(),
        members: List<ConstellationMember> = everyone,
    ) = ExecutionPickerInput(agent, roster.copy(members = members), placement, moveTargets, canMove = true)

    private fun ExecutionPickerState.of(node: CoreNodeId) = checkNotNull(target(node)) { "$node is not listed" }

    private fun withPresence(node: CoreNodeId, presence: MemberPresence) =
        everyone.map { if (it.id == node) it.copy(presence = presence) else it }

    @Test
    fun aMemberTheHolderIsInContactWithIsReachableAndMovableUnconfirmed() {
        val state = input(moveTargets = targets(online = setOf(server))).toState()
        assertNull(state.of(server).unavailable, "the holder runs a session with it")
        assertNull(state.of(server).action(ExecutionAction.MOVE_NOW).blockedBy, "unconfirmed is offered; prepare decides (MT-5)")
        assertEquals(ExecutionBlock.OFFLINE, state.of(laptop).unavailable, "the holder is not in contact with it")
    }

    @Test
    fun noPresenceIsNotEvidenceOfOfflineButOnlyTheHoldersViewMakesARemoteMemberReachable() {
        val unknown = input(moveTargets = null, members = withPresence(server, MemberPresence.Unknown)).toState()
        assertEquals(ExecutionBlock.OFFLINE, unknown.of(server).unavailable, "without the holder's view nothing confirms contact")
        val seen = MemberPresence.LastSeen(Instant.fromEpochMilliseconds(1))
        assertNull(input(members = withPresence(server, seen)).toState().of(server).unavailable, "the holder's own presence wins")
        val local = input(moveTargets = null, members = withPresence(server, MemberPresence.Online)).toState()
        assertNull(local.of(server).unavailable, "this node is in contact with it")
        assertEquals(ExecutionBlock.MOVE_UNSUPPORTED, local.of(server).action(ExecutionAction.MOVE_NOW).blockedBy)
    }

    @Test
    fun `a refusal blocks one row until heads or epoch or presence change`() {
        val scope = targets()
        val refused = MoveRefusals().with(server, scope.scope(server), "runtime_parity")
        val state = input(moveTargets = scope).toState(refusals = refused)
        assertEquals(ExecutionBlock.MOVE_REFUSED, state.of(server).action(ExecutionAction.MOVE_NOW).blockedBy)
        assertNull(state.of(laptop).action(ExecutionAction.MOVE_NOW).blockedBy, "only the refused row")
        assertEquals("That device runs a different letta-code version", state.refusal)
        val lifted = listOf(
            targets(heads = setOf("h2")),
            targets(epoch = 4),
            targets(online = setOf(laptop)).let { it.copy(online = it.online + (server to false)) },
        )
        for (changed in lifted) {
            val after = input(moveTargets = changed).toState(refusals = refused)
            assertNotEquals(ExecutionBlock.MOVE_REFUSED, after.of(server).action(ExecutionAction.MOVE_NOW).blockedBy, "$changed")
        }
        val holderSide = MoveRefusals().with(server, scope.scope(server), "busy")
        assertNull(input(moveTargets = scope).toState(refusals = holderSide).of(server).action(ExecutionAction.MOVE_NOW).blockedBy)
    }

    @Test
    fun anUnknownPlacementIsNotNoHolderShowsNoExecutorAndOffersNoMove() {
        val state = input(placement = held(phone)).copy(placementUnknown = true).toState()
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
    fun anAuthenticatedHostWithoutAnExecutionNodeDoesNotInferAnyDeviceOrOfferARetry() {
        val state = input().copy(executionUnavailable = true).toState()
        assertFalse(state.loading)
        assertFalse(state.placementUnknown)
        assertTrue(state.executionUnavailable)
        assertTrue(state.targets.isEmpty())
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
    fun `a member without store is not a target`() {
        val runsOnly = everyone.map { if (it.id == server) it.copy(capabilities = setOf("node.execute")) else it }
        assertNull(input(members = runsOnly).toState().target(server), "P-30: a target must run agents and store their logs")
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
    fun aMoveCheckRefusalDisablesOnlyThatRowWithItsReasonAndAnUnansweredCheckIsOffered() {
        val checked = targets().copy(
            checks = mapOf(server to TargetCheck("runtime_parity"), laptop to TargetCheck(null)),
        )
        val state = input(moveTargets = checked).toState()
        val serverRow = state.of(server)
        assertEquals(ExecutionBlock.MOVE_REFUSED, serverRow.action(ExecutionAction.MOVE_NOW).blockedBy)
        assertEquals("That device runs a different letta-code version", serverRow.refusal)
        assertTrue(state.of(laptop).action(ExecutionAction.MOVE_NOW).enabled, "an accepting check is offered")
        val unanswered = input(moveTargets = targets()).toState()
        assertTrue(unanswered.of(server).action(ExecutionAction.MOVE_NOW).enabled, "no answer is unconfirmed, offered")
        assertNull(unanswered.of(server).refusal)
    }

    @Test
    fun aMemberWithNoConfirmedSessionIsUnavailableBecauseItIsOffline() {
        val state = input(moveTargets = targets(online = emptySet())).toState()
        assertEquals(ExecutionBlock.OFFLINE, state.of(laptop).unavailable)
        assertEquals(ExecutionBlock.OFFLINE, state.of(server).unavailable)
        assertFalse(state.of(laptop).action(ExecutionAction.MOVE_NOW).enabled)
    }

    @Test
    fun aReachableMemberTheHolderDoesNotListCannotBeMovedToButIsStillAvailable() {
        val only = MoveTargets(3, phone.hex, setOf("h1"), mapOf(server to true))
        val laptopRow = input(moveTargets = only, members = withPresence(laptop, MemberPresence.Online)).toState().of(laptop)
        assertTrue(laptopRow.available)
        assertEquals(ExecutionBlock.MOVE_UNSUPPORTED, laptopRow.action(ExecutionAction.MOVE_NOW).blockedBy)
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
        assertTrue(input().copy(canRunNextTurn = true).toState().of(server).action(ExecutionAction.RUN_NEXT_TURN).enabled)
    }

    @Test
    fun theTwoActionsAreDistinctWithTheirOwnWordsAndTheirOwnState() {
        assertNotEquals(ExecutionAction.RUN_NEXT_TURN, ExecutionAction.MOVE_NOW)
        assertEquals("Run the next turn there", ExecutionAction.RUN_NEXT_TURN.label)
        assertEquals("Move now", ExecutionAction.MOVE_NOW.label)
        val row = input().copy(canRunNextTurn = true, canMove = false).toState().of(server)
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
    fun duplicateDeviceNamesStayDistinctAcrossMoves() {
        val same = everyone.map { it.copy(name = " Laptop ") }
        val rows = input(members = same).toState().targets
        assertEquals(rows.size, rows.map { it.name.lowercase() }.distinct().size)
        val moved = input(members = same.reversed()).copy(placement = held(server)).toState()
        rows.forEach { assertEquals(it.name, moved.of(it.node).name) }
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

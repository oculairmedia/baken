package ca.oculair.baken.data.node.control

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.core.CoreNodeId
import ca.oculair.baken.data.node.membership.ConstellationMember
import ca.oculair.baken.data.node.membership.ConstellationRoster
import ca.oculair.baken.data.node.membership.MemberState
import ca.oculair.baken.data.node.placement.AgentPlacement
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ExecutionPickerTest {
    private val agent = AgentId("agent-1")
    private val phone = CoreNodeId("a".repeat(HEX))
    private val server = CoreNodeId("c".repeat(HEX))
    private val roster = ConstellationRoster(
        "c0ffee",
        phone,
        listOf(
            ConstellationMember(phone, "phone", MemberState.ACTIVE, setOf("node.execute", "store")),
            ConstellationMember(server, "server", MemberState.ACTIVE, setOf("node.execute", "store")),
        ),
    )
    private val held = AgentPlacement(agent, phone.hex, 1, phone.hex, "active", null)
    private val targets = MoveTargets(1, phone.hex, setOf("h"), mapOf(server to true))

    private class Host(var moved: Result<Unit> = Result.success(Unit)) : ExecutionPickerActions {
        val turns = mutableListOf<CoreNodeId>()
        val moves = mutableListOf<CoreNodeId>()

        override suspend fun runNextTurn(agent: AgentId, target: CoreNodeId): Result<Unit> {
            turns += target
            return Result.success(Unit)
        }

        override suspend fun moveNow(agent: AgentId, target: CoreNodeId): Result<Unit> {
            moves += target
            return moved
        }

        var refreshes = 0

        override fun refresh(agent: AgentId) {
            refreshes++
        }
    }

    private fun input(canRun: Boolean = false) =
        ExecutionPickerInput(agent, roster, held, targets, canMove = true, canRunNextTurn = canRun)

    @Test
    fun theStateIsReadOnlyWhileSomethingObservesItAndFollowsTheHostsFlow() = runTest {
        val flow = MutableStateFlow(input())
        val picker = ExecutionPicker(agent, flow, Host(), backgroundScope)
        runCurrent()
        assertEquals(0, flow.subscriptionCount.value)
        assertTrue(picker.state.value.loading)

        val observer = picker.state.launchIn(backgroundScope)
        runCurrent()
        assertEquals(1, flow.subscriptionCount.value)
        assertEquals(listOf(phone, server), picker.state.value.targets.map { it.node })

        flow.value = input().copy(placement = held.copy(holderNodeId = server.hex, epochClaimant = server.hex))
        runCurrent()
        assertTrue(picker.state.value.target(server)!!.isCurrentExecutor)

        observer.cancel()
        runCurrent()
        assertEquals(0, flow.subscriptionCount.value)
    }

    @Test
    fun moveNowCallsOnlyTheMoveAndRunTheNextTurnCallsOnlyTheTurn() = runTest {
        val host = Host()
        val picker = ExecutionPicker(agent, MutableStateFlow(input(canRun = true)), host, backgroundScope)
        picker.state.launchIn(backgroundScope)
        runCurrent()

        picker.choose(server, ExecutionAction.MOVE_NOW)
        runCurrent()
        assertEquals(listOf(server), host.moves)
        assertTrue(host.turns.isEmpty(), "a move is not a one-turn run")

        picker.choose(server, ExecutionAction.RUN_NEXT_TURN)
        runCurrent()
        assertEquals(listOf(server), host.turns)
        assertEquals(1, host.moves.size, "a one-turn run is not a move")
    }

    @Test
    fun anActionTheStateDoesNotOfferSendsNothingToTheHost() = runTest {
        val host = Host()
        val picker = ExecutionPicker(agent, MutableStateFlow(input(canRun = false)), host, backgroundScope)
        picker.state.launchIn(backgroundScope)
        runCurrent()

        picker.choose(server, ExecutionAction.RUN_NEXT_TURN)
        picker.choose(phone, ExecutionAction.MOVE_NOW)
        picker.choose(CoreNodeId("9".repeat(HEX)), ExecutionAction.MOVE_NOW)
        runCurrent()
        assertTrue(host.turns.isEmpty() && host.moves.isEmpty())
    }

    @Test
    fun retryingAFailedPlacementReadAsksTheHostOnce() = runTest {
        val host = Host()
        ExecutionPicker(agent, MutableStateFlow(input()), host, backgroundScope).retryPlacement()
        assertEquals(1, host.refreshes)
    }

    @Test
    fun aMoveTheHostRefusesIsReportedAndTheNextChoiceClearsIt() = runTest {
        val host = Host(moved = Result.failure(IllegalStateException("refused")))
        val picker = ExecutionPicker(agent, MutableStateFlow(input()), host, backgroundScope)
        picker.state.launchIn(backgroundScope)
        runCurrent()

        picker.choose(server, ExecutionAction.MOVE_NOW)
        runCurrent()
        assertEquals(ExecutionBlock.MOVE_FAILED, picker.state.value.failure)

        picker.choose(server, ExecutionAction.MOVE_NOW)
        runCurrent()
        assertEquals(2, host.moves.size)
        assertEquals(null, picker.state.value.refusal, "a failure without a code shows no reason")
    }

    @Test
    fun successfulQueuedMoveClearsPreviousFailureAndRefusal() = runTest {
        val host = Host(moved = Result.failure(MoveRefusedException("no_replica")))
        val picker = ExecutionPicker(agent, MutableStateFlow(input()), host, backgroundScope)
        picker.state.launchIn(backgroundScope)
        runCurrent()
        picker.choose(server, ExecutionAction.MOVE_NOW)
        runCurrent()
        assertEquals("That device has no copy of this agent yet", picker.state.value.refusal)

        host.moved = Result.success(Unit)
        assertEquals(null, picker.executeMove(server))
        runCurrent()
        assertEquals(null, picker.state.value.failure)
        assertEquals(null, picker.state.value.refusal)
        assertTrue(picker.state.value.target(server)!!.action(ExecutionAction.MOVE_NOW).enabled)
    }

    @Test
    fun aRefusedMoveShowsItsReasonAndBlocksThatRowUntilTheScopeChanges() = runTest {
        val host = Host(moved = Result.failure(MoveRefusedException("no_replica")))
        val flow = MutableStateFlow(input())
        val picker = ExecutionPicker(agent, flow, host, backgroundScope)
        picker.state.launchIn(backgroundScope)
        runCurrent()

        picker.choose(server, ExecutionAction.MOVE_NOW)
        runCurrent()
        assertEquals("That device has no copy of this agent yet", picker.state.value.refusal)
        assertEquals(ExecutionBlock.MOVE_REFUSED, picker.state.value.target(server)!!.action(ExecutionAction.MOVE_NOW).blockedBy)
        picker.choose(server, ExecutionAction.MOVE_NOW)
        runCurrent()
        assertEquals(1, host.moves.size, "a blocked row sends nothing")

        flow.value = input().copy(moveTargets = targets.copy(heads = setOf("next")))
        runCurrent()
        assertTrue(picker.state.value.target(server)!!.action(ExecutionAction.MOVE_NOW).enabled)
    }

    @Test
    fun aRefusalLiftedByAPresenceChangeDoesNotComeBackWhenThePresenceReturns() = runTest {
        val host = Host(moved = Result.failure(MoveRefusedException("no_replica")))
        val flow = MutableStateFlow(input())
        val picker = ExecutionPicker(agent, flow, host, backgroundScope)
        picker.state.launchIn(backgroundScope)
        runCurrent()
        picker.choose(server, ExecutionAction.MOVE_NOW)
        runCurrent()
        assertEquals(ExecutionBlock.MOVE_REFUSED, picker.state.value.target(server)!!.action(ExecutionAction.MOVE_NOW).blockedBy)

        flow.value = input().copy(moveTargets = targets.copy(online = mapOf(server to false)))
        runCurrent()
        flow.value = input()
        runCurrent()
        assertTrue(
            picker.state.value.target(server)!!.action(ExecutionAction.MOVE_NOW).enabled,
            "MT-6: a changed scope clears the refusal; reconnecting does not restore it",
        )
    }

    @Test
    fun anUnknownTargetsAnswerKeepsARefusalAndOnlyAChangedScopeClearsIt() = runTest {
        val host = Host(moved = Result.failure(MoveRefusedException("no_replica")))
        val flow = MutableStateFlow(input())
        val picker = ExecutionPicker(agent, flow, host, backgroundScope)
        picker.state.launchIn(backgroundScope)
        runCurrent()
        picker.choose(server, ExecutionAction.MOVE_NOW)
        runCurrent()

        flow.value = input().copy(moveTargets = null)
        runCurrent()
        flow.value = input()
        runCurrent()
        assertEquals(
            ExecutionBlock.MOVE_REFUSED,
            picker.state.value.target(server)!!.action(ExecutionAction.MOVE_NOW).blockedBy,
            "MT-6: an unknown answer is not a changed scope",
        )

        flow.value = input().copy(moveTargets = targets.copy(heads = setOf("next")))
        runCurrent()
        assertTrue(picker.state.value.target(server)!!.action(ExecutionAction.MOVE_NOW).enabled, "a changed scope clears it")
    }

    private companion object {
        const val HEX = 64
    }
}

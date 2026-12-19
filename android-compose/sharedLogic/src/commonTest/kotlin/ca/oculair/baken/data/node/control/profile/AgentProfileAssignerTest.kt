package ca.oculair.baken.data.node.control.profile

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.control.ExecutionAction
import ca.oculair.baken.data.node.control.ExecutionBlock
import ca.oculair.baken.data.node.control.ExecutionPicker
import ca.oculair.baken.data.node.control.ExecutionPickerActions
import ca.oculair.baken.data.node.control.ExecutionPickerInput
import ca.oculair.baken.data.node.control.MISSING_PROFILES_CODE
import ca.oculair.baken.data.node.control.MoveRefusedException
import ca.oculair.baken.data.node.control.MoveTargets
import ca.oculair.baken.data.node.control.TargetCheck
import ca.oculair.baken.data.node.control.toState
import ca.oculair.baken.data.node.core.CoreNodeId
import ca.oculair.baken.data.node.membership.ConstellationMember
import ca.oculair.baken.data.node.membership.ConstellationRoster
import ca.oculair.baken.data.node.membership.MemberState
import ca.oculair.baken.data.node.placement.AgentPlacement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class AgentProfileAssignerTest {
    private val localNode = CoreNodeId("a".repeat(64))
    private val targetNode = CoreNodeId("b".repeat(64))
    private val agent = AgentId("agent-1")

    private fun roster() = ConstellationRoster(
        "c0ffee",
        localNode,
        listOf(
            ConstellationMember(localNode, "linux-host", MemberState.ACTIVE, setOf("node.execute", "store")),
            ConstellationMember(targetNode, "windows-desktop", MemberState.ACTIVE, setOf("node.execute", "store")),
        ),
    )

    private fun placement() = AgentPlacement(agent, localNode.hex, 1, localNode.hex, "active", null)

    @Test
    fun missingProfilesPreCheckSetsNeedsProfileOnTarget() {
        val input = ExecutionPickerInput(
            agent = agent,
            roster = roster(),
            placement = placement(),
            moveTargets = MoveTargets(
                epochN = 1,
                epochClaimant = localNode.hex,
                heads = emptySet(),
                online = mapOf(targetNode to true),
                checks = mapOf(targetNode to TargetCheck(MISSING_PROFILES_CODE)),
            ),
            canMove = true,
        )
        val target = input.toState().target(targetNode)!!
        assertEquals(ExecutionBlock.MOVE_REFUSED, target.action(ExecutionAction.MOVE_NOW).blockedBy)
        assertEquals(MISSING_PROFILES_CODE, target.refusalCode)
        assertTrue(target.needsProfile)
    }

    @Test
    fun otherRefusalsNeverSetNeedsProfile() {
        val input = ExecutionPickerInput(
            agent = agent,
            roster = roster(),
            placement = placement(),
            moveTargets = MoveTargets(
                epochN = 1,
                epochClaimant = localNode.hex,
                heads = emptySet(),
                online = mapOf(targetNode to true),
                checks = mapOf(targetNode to TargetCheck("runtime_parity")),
            ),
            canMove = true,
        )
        val target = input.toState().target(targetNode)!!
        assertEquals("runtime_parity", target.refusalCode)
        assertFalse(target.needsProfile)
    }

    @Test
    fun runtimeMoveRefusalForMissingProfilesSetsNeedsProfileAndRetryClearsIt() = runTest {
        var shouldRefuse = true
        val moved = mutableListOf<CoreNodeId>()
        val actions = object : ExecutionPickerActions {
            override suspend fun runNextTurn(agent: AgentId, target: CoreNodeId) = Result.success(Unit)
            override suspend fun moveNow(agent: AgentId, target: CoreNodeId): Result<Unit> {
                moved += target
                return if (shouldRefuse) Result.failure(MoveRefusedException(MISSING_PROFILES_CODE)) else Result.success(Unit)
            }
        }
        val input = ExecutionPickerInput(
            agent = agent,
            roster = roster(),
            placement = placement(),
            moveTargets = MoveTargets(1, localNode.hex, emptySet(), mapOf(targetNode to true)),
            canMove = true,
        )
        val picker = ExecutionPicker(agent, flowOf(input), actions, backgroundScope)
        val collector = backgroundScope.launch { picker.state.collect {} }
        runCurrent()

        picker.choose(targetNode, ExecutionAction.MOVE_NOW)
        runCurrent()
        assertTrue(picker.state.value.target(targetNode)!!.needsProfile)

        shouldRefuse = false
        picker.retryMove(targetNode)
        runCurrent()
        assertFalse(picker.state.value.target(targetNode)!!.needsProfile)
        assertEquals(listOf(targetNode, targetNode), moved)
        collector.cancel()
    }

    @Test
    fun cancelPreservesRawHandleAndFiresNoUpdate() = runTest {
        val applied = mutableListOf<ProfileSelection>()
        val actions = fakeActions(applied = applied)
        val assigner = AgentProfileAssigner(actions, this)

        assigner.open(agent, targetNode, "windows-desktop")
        advanceUntilIdle()
        assertTrue(assigner.state.value.open)
        assertEquals("anthropic/claude-sonnet-4-5", assigner.state.value.currentHandle)

        assigner.cancel()
        assertFalse(assigner.state.value.open)
        assertTrue(applied.isEmpty())
    }

    @Test
    fun confirmExistingProfileUpdatesAgentThenMoves() = runTest {
        val applied = mutableListOf<ProfileSelection>()
        val movedTo = mutableListOf<CoreNodeId>()
        val assigner = AgentProfileAssigner(fakeActions(applied = applied), this)

        assigner.open(agent, targetNode, "windows-desktop")
        advanceUntilIdle()
        assigner.selectExisting("main")
        assertTrue(assigner.state.value.canConfirm)

        assigner.confirm { movedTo += it }
        advanceUntilIdle()

        assertEquals(listOf<ProfileSelection>(ProfileSelection.Existing("main")), applied)
        assertEquals(listOf(targetNode), movedTo)
        assertFalse(assigner.state.value.open)
    }

    @Test
    fun confirmCreateProfileCreatesAndUpdatesThenMoves() = runTest {
        val applied = mutableListOf<ProfileSelection>()
        val movedTo = mutableListOf<CoreNodeId>()
        val assigner = AgentProfileAssigner(fakeActions(applied = applied), this)

        assigner.open(agent, targetNode, "windows-desktop")
        advanceUntilIdle()
        assigner.setCreating(true)
        assigner.editCreate(id = "coding", displayName = "Coding", localBinding = "anthropic/claude-sonnet-4-5")
        assertTrue(assigner.state.value.canConfirm)

        assigner.confirm { movedTo += it }
        advanceUntilIdle()

        assertEquals(
            listOf<ProfileSelection>(ProfileSelection.Create("coding", "Coding", "anthropic/claude-sonnet-4-5")),
            applied,
        )
        assertEquals(listOf(targetNode), movedTo)
        assertFalse(assigner.state.value.open)
    }

    @Test
    fun failedProfileUpdateAbortsMoveAndShowsError() = runTest {
        val movedTo = mutableListOf<CoreNodeId>()
        val actions = fakeActions(applyResult = Result.failure(IllegalStateException("agent.update refused")))
        val assigner = AgentProfileAssigner(actions, this)

        assigner.open(agent, targetNode, "windows-desktop")
        advanceUntilIdle()
        assigner.confirm { movedTo += it }
        advanceUntilIdle()

        assertTrue(movedTo.isEmpty())
        assertTrue(assigner.state.value.open)
        assertEquals("agent.update refused", assigner.state.value.error)
    }

    @Test
    fun invalidProfileIdBlocksConfirm() = runTest {
        val assigner = AgentProfileAssigner(fakeActions(), this)
        assigner.open(agent, targetNode, "windows-desktop")
        advanceUntilIdle()
        assigner.setCreating(true)
        assigner.editCreate(id = "bad/id with spaces", localBinding = "anthropic/claude-sonnet-4-5")
        assertFalse(assigner.state.value.canConfirm)
        assertNull(assigner.state.value.selectionOrNull())
    }

    private fun fakeActions(
        applied: MutableList<ProfileSelection> = mutableListOf(),
        applyResult: Result<String> = Result.success("profile/main"),
    ) = object : AgentProfileActions {
        override suspend fun loadContext(agent: AgentId, target: CoreNodeId): Result<AgentProfileContext> = Result.success(
            AgentProfileContext(
                agent = agent,
                currentHandle = "anthropic/claude-sonnet-4-5",
                profiles = listOf(
                    ModelProfileOption("main", "Main", "anthropic/claude-sonnet-4-5", configuredOnTarget = true),
                    ModelProfileOption("fast", "Fast", null, configuredOnTarget = false),
                ),
            ),
        )

        override suspend fun applyProfile(agent: AgentId, selection: ProfileSelection): Result<String> {
            applied += selection
            return applyResult
        }
    }
}

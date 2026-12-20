package ca.oculair.baken.data.node.control

import ca.oculair.baken.core.ffi.CoreException
import ca.oculair.baken.core.ffi.Member
import ca.oculair.baken.core.ffi.MemberStatus
import ca.oculair.baken.core.ffi.MembershipView
import ca.oculair.baken.core.ffi.MoveCheck
import ca.oculair.baken.core.ffi.PeerAddress
import ca.oculair.baken.core.ffi.PeerPresence
import ca.oculair.baken.core.ffi.PlacementStatus
import ca.oculair.baken.core.ffi.ReplicationStatus
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.core.CoreNodeHandle
import ca.oculair.baken.data.node.core.CoreNodeId
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import kotlinx.coroutines.async
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * A host's execution picker over a core node: what the node holds feeds the picker, Move now is the node's own move,
 * and nothing is read that the node did not already hold. The node here refuses what the real core refuses: a move not
 * started by the holder, to a node that is not an active member, to itself, or by a node that is not running.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CoreExecutionTest {
    private val agent = AgentId("agent-1")
    private val core = FakeCore()
    private fun TestScope.picker(networked: Boolean = true): ExecutionPicker {
        val factory = CoreExecution(core, networked, backgroundScope)
        return factory.create(agent, backgroundScope).also { it.state.launchIn(backgroundScope) }
    }

    @Test
    fun theRosterPlacementAndPresenceFeedThePickerAndOnlyTheHolderOffersAMove() = runTest {
        val picker = picker()
        runCurrent()

        val state = picker.state.value
        assertEquals(listOf(CoreNodeId(SELF), CoreNodeId(SERVER)), state.targets.map { it.node })
        assertTrue(state.target(CoreNodeId(SELF))!!.isCurrentExecutor && state.target(CoreNodeId(SELF))!!.isThisDevice)
        assertNull(state.target(CoreNodeId(SERVER))!!.action(ExecutionAction.MOVE_NOW).blockedBy)
        val run = state.target(CoreNodeId(SERVER))!!.action(ExecutionAction.RUN_NEXT_TURN)
        assertEquals(ExecutionBlock.TURN_ROUTING_MISSING, run.blockedBy)
        assertNull(state.target(CoreNodeId(BROWSER)), "a member without node.execute is not a target")
    }

    @Test
    fun moveNowCallsMoveAgentOnceWithTheAgentAndTheTargetAndTheMoveShowsAsInFlightUntilItEnds() = runTest {
        val picker = picker()
        runCurrent()
        core.holdMove = CompletableDeferred()

        picker.choose(CoreNodeId(SERVER), ExecutionAction.MOVE_NOW)
        picker.choose(CoreNodeId(SERVER), ExecutionAction.MOVE_NOW)
        runCurrent()
        assertEquals(listOf(agent to CoreNodeId(SERVER)), core.moves, "exactly one move, with this agent and target")
        assertTrue(picker.state.value.moving, "the picker reads the move as in progress while the core waits")
        assertEquals(
            ExecutionBlock.MOVING,
            picker.state.value.target(CoreNodeId(SERVER))!!.action(ExecutionAction.MOVE_NOW).blockedBy,
        )

        core.holdMove!!.complete(Unit)
        runCurrent()
        assertEquals(1, core.moves.size)
        val after = picker.state.value
        assertTrue(!after.moving && after.failure == null)
        assertTrue(after.target(CoreNodeId(SERVER))!!.isCurrentExecutor, "the target is the holder once the core says so")
    }

    @Test
    fun openPickerFollowsAReturnMoveWithoutARosterChangeOrChecksOnLogTraffic() = runTest {
        val picker = picker()
        runCurrent()
        picker.choose(CoreNodeId(SERVER), ExecutionAction.MOVE_NOW)
        runCurrent()
        assertTrue(picker.state.value.target(CoreNodeId(SERVER))!!.isCurrentExecutor)
        val checks = core.checks
        val reads = core.placementReads

        core.replica.value = ReplicationStatus(agent.value, SERVER, "active", 2u, 8u, 1u)
        runCurrent()
        assertEquals(reads, core.placementReads, "tip and lag alone do not change placement")

        // The seal names this node, but the canonical epoch is still the server's until epoch_open.
        core.placement = PlacementStatus(agent.value, SELF, 2u, SERVER, "moving", 2_000u, "not_holder", 9u)
        core.replica.value = ReplicationStatus(agent.value, SELF, "moving", 2u, 9u, 0u)
        runCurrent()
        assertTrue(picker.state.value.moving, "the receiving node has not opened its epoch yet")
        assertEquals(checks, core.checks)

        core.placement = PlacementStatus(agent.value, SELF, 3u, SELF, "active", null, "active", 10u)
        core.replica.value = ReplicationStatus(agent.value, SELF, "active", 3u, 10u, 0u)
        runCurrent()
        assertTrue(picker.state.value.target(CoreNodeId(SELF))!!.isCurrentExecutor)
        assertTrue(picker.state.value.target(CoreNodeId(SERVER))!!.action(ExecutionAction.MOVE_NOW).enabled)
        assertEquals(checks + 1, core.checks)
        core.replica.value = ReplicationStatus(agent.value, SELF, "active", 3u, 11u, 0u)
        runCurrent()
        assertEquals(checks + 1, core.checks, "no extra peer checks on log appends")
    }

    @Test
    fun aMemberWhoseMoveCheckRefusesIsADisabledRowWithItsReason() = runTest {
        core.checkReason = "no_replica"
        val picker = picker()
        runCurrent()
        val server = picker.state.value.target(CoreNodeId(SERVER))!!
        assertEquals(ExecutionBlock.MOVE_REFUSED, server.action(ExecutionAction.MOVE_NOW).blockedBy)
        assertEquals("That device has no copy of this agent yet", server.refusal)
        picker.choose(CoreNodeId(SERVER), ExecutionAction.MOVE_NOW)
        runCurrent()
        assertTrue(core.moves.isEmpty(), "a refused row sends no move")

        core.checkReason = null
        core.view.value = core.view.value.copy(heads = listOf("bound"))
        runCurrent()
        assertTrue(picker.state.value.target(CoreNodeId(SERVER))!!.action(ExecutionAction.MOVE_NOW).enabled, "rechecked on the next view")
    }

    @Test
    fun aLoopbackNodeAsksNoMemberAnything() = runTest {
        picker(networked = false)
        runCurrent()
        assertEquals(0, core.checks, "only a networked holder checks (MT-9)")
    }

    @Test
    fun aSecondPickerMoveToAnotherTargetWhileOneRunsIsBusyNotSuccess() = runTest {
        val execution = CoreExecution(core, true, backgroundScope)
        core.holdMove = CompletableDeferred()
        val first = async(start = CoroutineStart.UNDISPATCHED) { execution.moveNow(agent, CoreNodeId(SERVER)) }
        runCurrent()
        val other = execution.moveNow(agent, CoreNodeId(BROWSER))
        assertEquals("busy", (other.exceptionOrNull() as? MoveRefusedException)?.code, "NC-5: another target is busy")
        core.holdMove!!.complete(Unit)
        assertTrue(first.await().isSuccess)
        assertEquals(listOf(agent to CoreNodeId(SERVER)), core.moves)
    }

    @Test
    fun aJoinedWaitGetsTheMovesResultWhenThePickerThatStartedItGoesAway() = runTest {
        val pickerScope = CoroutineScope(backgroundScope.coroutineContext + Job())
        val execution = CoreExecution(core, true, backgroundScope)
        core.holdMove = CompletableDeferred()
        pickerScope.launch { execution.moveNow(agent, CoreNodeId(SERVER)) }
        runCurrent()
        val joined = async(start = CoroutineStart.UNDISPATCHED) {
            coreMoves.joinIfRunning(core, MoveRequest(agent.value, SERVER))
        }
        pickerScope.cancel()
        runCurrent()
        core.holdMove!!.complete(Unit)
        assertEquals(2uL, joined.await(), "the move belongs to the core, not to the picker that started it")
    }

    @Test
    fun aMoveTheCoreAbortsOrRefusesIsShownAsTheModulesFailureAndTheAgentStaysWhereItWas() = runTest {
        val picker = picker()
        runCurrent()
        core.moveFailure = CoreException.MoveAborted("refused", "h1_violations", listOf("U:mystery.db"))

        picker.choose(CoreNodeId(SERVER), ExecutionAction.MOVE_NOW)
        runCurrent()
        assertEquals(ExecutionBlock.MOVE_FAILED, picker.state.value.failure)
        assertEquals(refusalText("h1_violations"), picker.state.value.refusal, "the refusal reason is shown, not only MOVE_FAILED")
        assertEquals(1, core.moves.size)
        assertTrue(picker.state.value.target(CoreNodeId(SELF))!!.isCurrentExecutor, "the holder is unchanged")
        val blocked = picker.state.value.target(CoreNodeId(SERVER))!!.action(ExecutionAction.MOVE_NOW)
        assertEquals(ExecutionBlock.MOVE_REFUSED, blocked.blockedBy, "the refusal stays on the row while nothing changed")

        core.moveFailure = CoreException.MoveAborted("quiesce_timeout", null, emptyList())
        core.view.value = core.view.value.copy(heads = listOf("after"))
        runCurrent()
        val again = picker.state.value.target(CoreNodeId(SERVER))!!.action(ExecutionAction.MOVE_NOW)
        assertNull(again.blockedBy, "a membership change lifts it")
        picker.choose(CoreNodeId(SERVER), ExecutionAction.MOVE_NOW)
        runCurrent()
        assertNull(picker.state.value.refusal, "a local abort carries no refusal code")
        assertNull(picker.state.value.target(CoreNodeId(SERVER))!!.action(ExecutionAction.MOVE_NOW).blockedBy, "nor blocks the row")
    }

    @Test
    fun aLoopbackNodeAndANodeThatDoesNotHoldTheAgentOfferNoMoveAndNeverCallMoveAgent() = runTest {
        val loopback = picker(networked = false)
        runCurrent()
        assertEquals(
            ExecutionBlock.MOVE_NOT_BOUND,
            loopback.state.value.target(CoreNodeId(SERVER))!!.action(ExecutionAction.MOVE_NOW).blockedBy,
        )
        loopback.choose(CoreNodeId(SERVER), ExecutionAction.MOVE_NOW)

        core.placement = status(holder = SERVER)
        val remoteHolder = picker()
        runCurrent()
        assertTrue(remoteHolder.state.value.target(CoreNodeId(SERVER))!!.isCurrentExecutor)
        assertNotNull(remoteHolder.state.value.target(CoreNodeId(SELF))!!.action(ExecutionAction.MOVE_NOW).blockedBy)
        remoteHolder.choose(CoreNodeId(SELF), ExecutionAction.MOVE_NOW)
        runCurrent()
        assertTrue(core.moves.isEmpty())
    }

    @Test
    fun aPlacementReadThatFailsIsAnUnknownPlacementNotNoHolderAndNoMoveIsOffered() = runTest {
        core.placementFailure = CoreException.Refused("store unavailable")
        val picker = picker()
        runCurrent()

        val state = picker.state.value
        assertTrue(state.placementUnknown, "the failed read is surfaced")
        assertEquals(ExecutionBlock.PLACEMENT_UNKNOWN, state.target(CoreNodeId(SERVER))!!.action(ExecutionAction.MOVE_NOW).blockedBy)
        assertTrue(state.targets.none { it.isCurrentExecutor }, "nobody is shown as the holder")
        picker.choose(CoreNodeId(SERVER), ExecutionAction.MOVE_NOW)
        runCurrent()
        assertTrue(core.moves.isEmpty())
    }

    @Test
    fun initialReadAndRetryWorkWhenReplicationHasNotPublished() = runTest {
        core.replicationSilent = true
        core.placementFailure = CoreException.Refused("store unavailable")
        val picker = picker()
        runCurrent()
        assertTrue(picker.state.value.placementUnknown, "a silent replication stream must not leave the picker loading")
        core.placementFailure = null
        picker.retryPlacement()
        runCurrent()
        assertTrue(picker.state.value.target(CoreNodeId(SELF))!!.isCurrentExecutor)
        assertEquals(2, core.placementReads)
    }

    @Test
    fun retryingAFailedReadReadsAgainWithoutAnotherRosterChangeAndRestoresTheMove() = runTest {
        core.placementFailure = CoreException.Refused("store unavailable")
        val picker = picker()
        runCurrent()
        assertTrue(picker.state.value.placementUnknown)
        val reads = core.placementReads

        core.placementFailure = null
        picker.retryPlacement()
        runCurrent()
        assertEquals(reads + 1, core.placementReads, "one read per retry")
        assertTrue(!picker.state.value.placementUnknown)
        assertNull(picker.state.value.target(CoreNodeId(SERVER))!!.action(ExecutionAction.MOVE_NOW).blockedBy)
    }

    @Test
    fun aMoveThatSucceedsButWhoseFinalReadFailsKeepsThePlacementUnknownNotTheOldHolder() = runTest {
        val picker = picker()
        runCurrent()
        core.afterMoveRead = { core.placementFailure = CoreException.Refused("store unavailable") }

        picker.choose(CoreNodeId(SERVER), ExecutionAction.MOVE_NOW)
        runCurrent()
        assertEquals(1, core.moves.size)
        val state = picker.state.value
        assertTrue(state.placementUnknown && !state.moving)
        assertTrue(state.targets.none { it.isCurrentExecutor }, "the stale holder is not shown")
        picker.choose(CoreNodeId(SERVER), ExecutionAction.MOVE_NOW)
        runCurrent()
        assertEquals(1, core.moves.size, "no second move is offered on a stale holder")

        core.placementFailure = null
        picker.retryPlacement()
        runCurrent()
        assertTrue(picker.state.value.target(CoreNodeId(SERVER))!!.isCurrentExecutor)
    }

    @Test
    fun aMemberTheHolderIsNotInContactWithReadsAsNotReachableSoItsMoveStaysOff() = runTest {
        core.presence.value = listOf(PeerPresence(SERVER, false, 1uL))
        val picker = picker()
        runCurrent()
        val server = picker.state.value.target(CoreNodeId(SERVER))!!
        assertEquals(ExecutionBlock.OFFLINE, server.unavailable)
        picker.choose(CoreNodeId(SERVER), ExecutionAction.MOVE_NOW)
        runCurrent()
        assertTrue(core.moves.isEmpty())
    }

    @Test
    fun `move now ignores teleport probes`() = runTest {
        // No teleport probe source exists any more: a member the holder sees online is offered, unconfirmed (MT-5).
        val picker = picker()
        runCurrent()
        val server = picker.state.value.target(CoreNodeId(SERVER))!!
        assertNull(server.unavailable, "the holder is in contact with it")
        assertNull(server.action(ExecutionAction.MOVE_NOW).blockedBy, "a teleport probe does not gate the epoch-fenced move")
        picker.choose(CoreNodeId(SERVER), ExecutionAction.MOVE_NOW)
        runCurrent()
        assertEquals(listOf(agent to CoreNodeId(SERVER)), core.moves)
    }

    @Test
    fun theNodeIsReadOnlyWhileTheModuleIsObservedAndOncePerMembershipChangeNeverPolled() = runTest {
        val unobserved = CoreExecution(core, true, backgroundScope).create(agent, backgroundScope)
        runCurrent()
        assertEquals(0, core.reads, "a picker nobody observes reads nothing")
        assertTrue(unobserved.state.value.loading)

        val observed = unobserved.state.launchIn(backgroundScope)
        runCurrent()
        assertEquals(Reads(address = 1, membership = 1, placement = 1), core.counts())

        core.view.value = core.view.value.copy(heads = listOf("next"))
        runCurrent()
        assertEquals(Reads(address = 1, membership = 1, placement = 2), core.counts(), "one placement read per membership change")

        observed.cancel()
        runCurrent()
        core.view.value = core.view.value.copy(heads = listOf("later"))
        runCurrent()
        assertEquals(2, core.counts().placement, "nothing is read once the module is gone")
    }

    @Test
    fun theSourceHandsOutAFactoryOnlyWhileTheHostRunsACoreNode() = runTest {
        val handles = MutableStateFlow<CoreNodeHandle?>(null)
        val source = handles.executionPickerSource(reachesPeers = true, moveScope = backgroundScope)
        assertNull(source.factories.first())
        handles.value = core
        assertNotNull(source.factories.first())
        handles.value = null
        assertNull(source.factories.first())
    }

    private fun status(holder: String, state: String = "active") =
        PlacementStatus(agent.value, holder, 1uL, holder, state, null, "active", 1uL)

    private data class Reads(val address: Int, val membership: Int, val placement: Int)

    private fun FakeCore.counts() = Reads(addressReads, membershipSubscriptions, placementReads)

    /** A core node that refuses what the real one refuses. */
    private inner class FakeCore : CoreNodeHandle by unused() {
        override val isRunning = true
        var placement: PlacementStatus? = status(SELF)
        var replicationSilent = false
        val replica = MutableStateFlow(ReplicationStatus(agent.value, SELF, "active", 1u, 1u, 0u))

        override fun replication(agent: AgentId): Flow<ReplicationStatus?> {
            check(isRunning && agent.value == replica.value.agentId)
            return replica.filter { !replicationSilent }
        }

        var holdMove: CompletableDeferred<Unit>? = null
        var moveFailure: Throwable? = null
        var placementFailure: Throwable? = null
        var afterMoveRead: () -> Unit = {}
        val moves = mutableListOf<Pair<AgentId, CoreNodeId>>()
        var addressReads = 0
        var membershipSubscriptions = 0
        var placementReads = 0
        val reads get() = addressReads + membershipSubscriptions + placementReads

        val view = MutableStateFlow(
            MembershipView(
                "home",
                null,
                false,
                listOf("head"),
                listOf(
                    Member(SELF, MemberStatus.ACTIVE, null, "phone", listOf("node.execute", "store")),
                    Member(SERVER, MemberStatus.ACTIVE, null, "server", listOf("node.execute", "store")),
                    Member(BROWSER, MemberStatus.ACTIVE, null, "browser", listOf("ui")),
                ),
            ),
        )

        override suspend fun address(): PeerAddress {
            addressReads++
            return PeerAddress(SELF, emptyList(), null)
        }

        override fun membershipViews(): Flow<MembershipView> {
            membershipSubscriptions++
            return view
        }

        val presence = MutableStateFlow(listOf(PeerPresence(SERVER, true, null)))

        override fun presenceViews(): Flow<List<PeerPresence>> = presence

        override suspend fun placement(agent: AgentId): PlacementStatus? {
            placementReads++
            placementFailure?.let { throw it }
            return placement?.takeIf { it.agentId == agent.value }
        }

        var checkReason: String? = null
        var checks = 0

        override suspend fun moveCheck(agent: AgentId, targets: List<CoreNodeId>): List<MoveCheck> {
            checks++
            return targets.map { MoveCheck(it.hex, true, checkReason, emptyList()) }
        }

        override suspend fun moveAgent(agent: AgentId, target: CoreNodeId): ULong {
            requireMovable(agent, target)
            moves += agent to target
            holdMove?.await()
            moveFailure?.let { throw it }
            placement = PlacementStatus(agent.value, target.hex, 2u, target.hex, "active", null, "not_holder", 7u)
            replica.value = ReplicationStatus(agent.value, target.hex, "active", 2u, 7u, 0u)
            afterMoveRead()
            return 2uL
        }

        /** What the real core refuses: a stopped node, a move not started by the holder, a target that is not another active member. */
        private fun requireMovable(agent: AgentId, target: CoreNodeId) {
            if (!isRunning) throw CoreException.NotRunning()
            val refusal = when {
                placement?.heldBySelf(agent) != true -> "this node does not hold the agent"
                !isAnotherActiveMember(target) -> "target is not another active member"
                else -> null
            }
            refusal?.let { throw CoreException.Refused(it) }
        }

        private fun PlacementStatus.heldBySelf(agent: AgentId) = agentId == agent.value && holderNodeId == SELF && gate == "active"

        private fun isAnotherActiveMember(target: CoreNodeId) =
            target.hex != SELF && view.value.members.any { it.nodeId == target.hex && it.status == MemberStatus.ACTIVE }
    }

    private companion object {
        val SELF = "01".repeat(32)
        val SERVER = "02".repeat(32)
        val BROWSER = "03".repeat(32)

        fun unused(): CoreNodeHandle = Proxy.newProxyInstance(
            CoreNodeHandle::class.java.classLoader,
            arrayOf(CoreNodeHandle::class.java),
        ) { _, method, _ -> error(method.name) } as CoreNodeHandle
    }
}

package ca.oculair.baken.data.transport.appserver.stop

import ca.oculair.baken.data.presence.ActiveTurnCoordinator
import ca.oculair.baken.data.presence.ActiveTurnIdentity
import ca.oculair.baken.data.presence.ActiveTurnPhase
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import kotlin.test.assertNotEquals
import ca.oculair.baken.data.chat.stop.ChatStop
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame.AdminRpcResponse
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.data.transport.appserver.observation.ServerTurnObservation
import ca.oculair.baken.data.transport.appserver.observation.ServerTurnState
import ca.oculair.baken.data.transport.appserver.turn.AppServerTurnId
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import ca.oculair.baken.data.presence.ActiveTurnApproval
import ca.oculair.baken.runtime.ToolApprovalId
import ca.oculair.baken.runtime.ToolCallId
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

@OptIn(ExperimentalCoroutinesApi::class)
class ConversationStopsTest {
    @Test
    fun directStopSettlesOriginalQueueOnEveryOutcome() = runTest {
        val original = ConversationId("original")
        var selected = original
        val settled = mutableListOf<Pair<ConversationId, Boolean>>()
        suspend fun hold(): suspend (Boolean) -> Unit {
            val captured = selected
            return { accepted -> settled += captured to accepted }
        }
        assertEquals(true, withStopQueueHold(::hold) { selected = ConversationId("other"); true })
        selected = original
        assertEquals(false, withStopQueueHold(::hold) { false })
        assertEquals(true, runCatching { withStopQueueHold(::hold) { error("abort failed") } }.isFailure)
        val stuck = backgroundScope.async { withStopQueueHold(::hold) { kotlinx.coroutines.awaitCancellation() } }
        runCurrent()
        stuck.cancel()
        runCurrent()
        assertEquals(listOf(original to true, original to false, original to true, original to true), settled)
    }

    @Test
    fun refusedStopKeepsAcceptedApprovalSubmissionValid() = runTest { assertEquals(1, approvalAcrossRefusal(true)) }

    @Test
    fun refusedStopReleasesRejectedApprovalForRetry() = runTest { assertEquals(2, approvalAcrossRefusal(false)) }

    private suspend fun kotlinx.coroutines.test.TestScope.approvalAcrossRefusal(accepted: Boolean): Int {
        val owner = ActiveTurnCoordinator(ConversationId("c"), AgentId("a"), backgroundScope) { testScheduler.currentTime }
        val turn = ActiveTurnIdentity("run", "T")
        val request = ToolApprovalId("request")
        val result = CompletableDeferred<Boolean>()
        var calls = 0
        owner.start(turn)
        owner.awaitApproval(turn, ActiveTurnApproval(request, ToolCallId("call")) { ++calls > 1 || result.await() })
        val submission = backgroundScope.async { owner.submitApproval(turn, request, true) }
        runCurrent()
        assertIs<ChatStop.Offered>(captureDirectStop(owner, { true }, {}) { _, _ -> false }).press()
        runCurrent()
        result.complete(accepted)
        assertEquals(accepted, submission.await())
        if (accepted) assertEquals(ActiveTurnPhase.ToolExecuting, owner.state.value.phase)
        assertEquals(!accepted, owner.submitApproval(turn, request, true))
        return calls
    }

    @Test
    fun directStopReportsOnlyCurrentFailedAttempts() = runTest {
        val job = kotlinx.coroutines.Job(backgroundScope.coroutineContext[kotlinx.coroutines.Job])
        val scope = kotlinx.coroutines.CoroutineScope(backgroundScope.coroutineContext + job)
        val owner = ActiveTurnCoordinator(ConversationId("c"), AgentId("a"), scope) { testScheduler.currentTime }
        var closed = false
        var gateway = 0
        var notices = 0
        suspend fun attempt(id: String, abort: suspend () -> Boolean) {
            owner.start(ActiveTurnIdentity("run", id))
            val capturedGateway = gateway
            val offer = captureDirectStop(owner, { !closed && gateway == capturedGateway }, { notices++ }) { _, _ -> abort() }
            assertIs<ChatStop.Offered>(offer).press()
            offer.press()
            runCurrent()
        }
        attempt("refused") { false }
        assertEquals(1, notices)
        attempt("throws") { error("abort failure") }
        assertEquals(2, notices)
        attempt("accepted") { true }
        assertEquals(2, notices)
        attempt("closed") { closed = true; false }
        assertEquals(2, notices)
        closed = false
        attempt("gateway") { gateway++; false }
        assertEquals(2, notices)
        attempt("cancelled") { job.cancel(); false }
        assertEquals(2, notices)
    }

    @Test
    fun directRefusalPreservesPendingApproval() = runTest {
        val owner = ActiveTurnCoordinator(ConversationId("c"), AgentId("a"), backgroundScope) { testScheduler.currentTime }
        val turn = ActiveTurnIdentity("run", "T")
        owner.start(turn)
        val offer = assertIs<ChatStop.Offered>(captureDirectStop(owner, { true }, {}) { _, _ -> false })
        val request = ToolApprovalId("request")
        owner.awaitApproval(turn, ActiveTurnApproval(request, ToolCallId("call")) { true })
        offer.press()
        runCurrent()
        assertEquals(ActiveTurnPhase.AwaitingInput, owner.state.value.phase)
        assertEquals(true, owner.submitApproval(turn, request, true))
    }

    @Test
    fun refusalFromDetachedAttemptDoesNotUndoCurrentStop() = runTest {
        val owner = ActiveTurnCoordinator(ConversationId("c"), AgentId("a"), backgroundScope) { testScheduler.currentTime }
        val turn = ActiveTurnIdentity("run", "T")
        val first = CompletableDeferred<Boolean>()
        val second = CompletableDeferred<Boolean>()
        owner.start(turn)
        assertIs<ChatStop.Offered>(captureDirectStop(owner, { true }, {}) { _, _ -> first.await() }).press()
        runCurrent()
        owner.detach(turn)
        owner.start(turn)
        assertIs<ChatStop.Offered>(captureDirectStop(owner, { true }, {}) { _, _ -> second.await() }).press()
        runCurrent()
        first.complete(false)
        runCurrent()
        assertEquals(ActiveTurnPhase.Cancelling, owner.state.value.phase)
    }

    @Test
    fun directOffersCompareByOwnerAndReply() = runTest {
        val owner = ActiveTurnCoordinator(ConversationId("c"), AgentId("a"), backgroundScope) { testScheduler.currentTime }
        owner.start(ActiveTurnIdentity("run", "T"))
        val first = captureDirectStop(owner, { true }, {}) { _, _ -> true }
        assertEquals(first, captureDirectStop(owner, { true }, {}) { _, _ -> true })
        owner.start(ActiveTurnIdentity("run", "U"))
        assertNotEquals(first, captureDirectStop(owner, { true }, {}) { _, _ -> true })
    }

    @Test
    fun directPressDeduplicatesAndCanRetryAfterRefusal() = runTest {
        val owner = ActiveTurnCoordinator(ConversationId("c"), AgentId("a"), backgroundScope) { testScheduler.currentTime }
        owner.start(ActiveTurnIdentity("run", "T"))
        val answer = CompletableDeferred<Boolean>()
        var calls = 0
        fun offer() = assertIs<ChatStop.Offered>(captureDirectStop(owner, { true }, {}) { _, _ ->
            ++calls > 1 || answer.await()
        })
        val first = offer()
        val second = offer()
        first.press()
        second.press()
        assertEquals(ActiveTurnPhase.Cancelling, owner.state.value.phase)
        runCurrent()
        assertEquals(1, calls)
        answer.complete(false)
        runCurrent()
        assertEquals(ActiveTurnPhase.Thinking, owner.state.value.phase)
        offer().press()
        runCurrent()
        assertEquals(2, calls)
    }

    @Test
    fun refreshIsScopedAndNeverRecoversWork() = runTest {
        val syncs = mutableListOf<AppServerCommand.Sync>()
        val observation = object : ServerTurnObservation {
            override val runningServerTurns = MutableStateFlow<Map<AppServerRuntimeScope, ServerTurnState>>(emptyMap())
        }
        val owners = createConversationStops(backgroundScope, observation, { _, _ -> AdminRpcResponse("outer", false) }) {
            syncs += it
        }
        val agent = AgentId("a")
        val conversation = ConversationId("c")
        val owner = owners.owner(agent, conversation)
        val runtime = AppServerRuntimeScope("a", "c")
        runCurrent()
        assertEquals(listOf(AppServerCommand.Sync(runtime, recoverApprovals = false, forceDeviceStatus = false)), syncs)
        assertEquals(ChatStop.Hidden, owner.button.value)
        val other = owners.owner(agent, ConversationId("other"))
        observation.runningServerTurns.value = mapOf(runtime to ServerTurnState.Running(AppServerTurnId("T")))
        runCurrent()
        assertIs<ChatStop.Offered>(owner.button.value)
        assertEquals(ChatStop.Hidden, other.button.value)
        assertSame(owner, owners.owner(agent, conversation))
    }
}

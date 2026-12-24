package ca.oculair.baken.data.transport.appserver.stop

import ca.oculair.baken.data.presence.ActiveTurnCoordinator
import ca.oculair.baken.data.presence.ActiveTurnIdentity
import ca.oculair.baken.data.presence.ActiveTurnPhase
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
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

@OptIn(ExperimentalCoroutinesApi::class)
class ConversationStopsTest {
    @Test
    fun directOffersCompareByOwnerAndReply() = runTest {
        val owner = ActiveTurnCoordinator(ConversationId("c"), AgentId("a"), backgroundScope) { testScheduler.currentTime }
        owner.start(ActiveTurnIdentity("run", "T"))
        val first = captureDirectStop(owner, { true }) { _, _ -> true }
        assertEquals(first, captureDirectStop(owner, { true }) { _, _ -> true })
        owner.start(ActiveTurnIdentity("run", "U"))
        assertNotEquals(first, captureDirectStop(owner, { true }) { _, _ -> true })
    }

    @Test
    fun directPressDeduplicatesAndCanRetryAfterRefusal() = runTest {
        val owner = ActiveTurnCoordinator(ConversationId("c"), AgentId("a"), backgroundScope) { testScheduler.currentTime }
        owner.start(ActiveTurnIdentity("run", "T"))
        val answer = CompletableDeferred<Boolean>()
        var calls = 0
        fun offer() = assertIs<ChatStop.Offered>(captureDirectStop(owner, { true }) { _, _ ->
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

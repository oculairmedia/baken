package ca.oculair.baken.data.transport.appserver.stop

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

package ca.oculair.baken.desktop.chat

import androidx.compose.runtime.SideEffect
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import ca.oculair.baken.data.chat.stop.ChatStop
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.transport.appserver.AppServerChannel
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame.AdminRpcResponse
import ca.oculair.baken.data.transport.appserver.AppServerProtocol
import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import ca.oculair.baken.data.transport.iroh.IrohChannelTransport
import ca.oculair.baken.data.transport.iroh.IrohConnectionHandle
import ca.oculair.baken.desktop.DesktopNowActiveBarHost
import ca.oculair.baken.desktop.NowActiveBarHostActions
import ca.oculair.baken.desktop.NowActiveBarHostState
import ca.oculair.baken.desktop.defaultDesktopBootstrapState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
class DesktopDisplayedStopTest {
    @Test
    fun stoppingRefusesBothSendPaths() = withStop { rig ->
        rig.status(0, "T")
        assertIs<ChatStop.Offered>(rig.port.stop.value).press()
        runCurrent()
        rig.controller.updateComposerText("draft")
        rig.controller.send()
        assertEquals(STOPPING_SEND_BLOCKED_MESSAGE, rig.controller.state.value.composerErrorMessage)
        rig.controller.sendText("direct")
        assertEquals(STOPPING_SEND_BLOCKED_MESSAGE, rig.controller.state.value.errorMessage)
    }

    @Test
    fun retainedOfferStopsDrawnTurn() = withStop { rig ->
        rig.status(0, "T")
        val drawn = assertIs<ChatStop.Offered>(rig.port.stop.value)
        rig.status(0, "U")
        drawn.press()
        runCurrent()
        assertEquals(listOf(StopCommand("agent-0", "conv-1", "T")), rig.server.commands)
        assertIs<ChatStop.Offered>(rig.port.stop.value)
    }

    @Test
    fun unknownTurnHidesOffer() = withStop { rig ->
        rig.status(0, "T")
        assertIs<ChatStop.Offered>(rig.port.stop.value)
        rig.status(0, "T", "UNKNOWN")
        assertEquals(ChatStop.Hidden, rig.port.stop.value)
    }

    @Test
    fun conversationsKeepIndependentOffers() = withStop { rig ->
        rig.status(0, "T")
        rig.status(1, "U")
        val first = assertIs<ChatStop.Offered>(rig.port.stop.value)
        rig.select("conv-2")
        assertIs<ChatStop.Offered>(rig.port.stop.value)
        first.press()
        runCurrent()
        assertEquals(listOf(StopCommand("agent-0", "conv-1", "T")), rig.server.commands)
        assertIs<ChatStop.Offered>(rig.port.stop.value)
        rig.select("conv-1")
        assertEquals(ChatStop.Stopping, rig.port.stop.value)
    }

    @Test
    fun refusalIsShownOncePerPressAcrossPortRebuild() = withStop { rig ->
        rig.status(0, "T")
        assertIs<ChatStop.Offered>(rig.port.stop.value).press()
        runCurrent()
        rig.refuse()
        assertEquals(STOP_REFUSAL, rig.controller.state.value.composerErrorMessage)
        rig.controller.clearComposerError()
        rig.server.answer = CompletableDeferred()
        assertIs<ChatStop.Offered>(rig.port.stop.value).press()
        runCurrent()
        val rebuilt = rig.newPort()
        assertEquals(ChatStop.Stopping, rebuilt.stop.value)
        rig.refuse()
        assertEquals(STOP_REFUSAL, rig.controller.state.value.composerErrorMessage)
        rig.controller.clearComposerError()
        rig.newPort()
        runCurrent()
        assertNull(rig.controller.state.value.composerErrorMessage)
    }

    @Test
    fun refusalIsNotShownInAnotherChat() = withStop { rig ->
        rig.status(0, "T")
        assertIs<ChatStop.Offered>(rig.port.stop.value).press()
        runCurrent()
        rig.select("conv-2")
        rig.refuse()
        assertNull(rig.controller.state.value.composerErrorMessage)
        rig.select("conv-1")
        assertIs<ChatStop.Offered>(rig.port.stop.value)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun nowActiveStopsItsOwnRow() = withStop { rig ->
        rig.status(0, "T")
        rig.status(1, "U")
        val surface = rig.controller.state.value
        assertEquals("conv-1", surface.selectedConversationId)
        runComposeUiTest {
            var stop: ChatStop? = null
            setContent {
                val row = DesktopNowActiveBarHost(
                    rig.controller, surface, ConversationId("conv-2"),
                    NowActiveBarHostState(null, false), NowActiveBarHostActions {},
                )
                SideEffect { stop = row.actions.stop }
            }
            runOnIdle { assertIs<ChatStop.Offered>(stop).press() }
        }
        runCurrent()
        assertEquals(listOf(StopCommand("agent-1", "conv-2", "U")), rig.server.commands)
        assertIs<ChatStop.Offered>(rig.port.stop.value)
    }

    @Test
    fun conversationWithoutAgentHidesOffer() = withStop { rig ->
        rig.status(0, "T")
        assertIs<ChatStop.Offered>(rig.port.stop.value)
        val row = assertNotNull(rig.controller.state.value.selectedConversation)
        rig.controller.presentLocalTranscript(row.copy(agentId = null), emptyList())
        runCurrent()
        assertEquals(ChatStop.Hidden, rig.port.stop.value)
    }

    @Test
    fun controllerCloseRetiresPressAndObservation() = withStop { rig ->
        val seen = mutableListOf<ChatStop>()
        backgroundScope.launch { rig.port.stop.collect { seen.add(it) } }
        rig.status(0, "T")
        val drawn = assertIs<ChatStop.Offered>(rig.port.stop.value)
        drawn.press()
        runCurrent()
        assertEquals(ChatStop.Stopping, rig.port.stop.value)
        rig.controller.close()
        runCurrent()
        val seenAtClose = seen.toList()
        rig.status(0, "U")
        rig.refuse()
        drawn.press()
        runCurrent()
        assertEquals(seenAtClose, seen)
        assertEquals(listOf(StopCommand("agent-0", "conv-1", "T")), rig.server.commands)
        assertEquals(ChatStop.Hidden, rig.port.stop.value)
        assertNull(rig.controller.state.value.composerErrorMessage)
    }

    private fun withStop(block: suspend TestScope.(DesktopStopRig) -> Unit) = runTest {
        val rig = DesktopStopRig(this)
        try {
            rig.server.transport.connect("iroh://ticket", "", "device", "test")
            rig.controller.start()
            runCurrent()
            rig.select("conv-1")
            // Register both routes before drawing the initial controls.
            rig.select("conv-2")
            rig.port.stop.value
            rig.select("conv-1")
            rig.port.stop.value
            runCurrent()
            block(rig)
        } finally {
            rig.controller.close()
            rig.server.transport.close()
        }
    }

    private companion object {
        const val STOP_REFUSAL = "Could not stop this reply."
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
private class DesktopStopRig(private val scope: TestScope) {
    val server = DesktopStopServer(scope.backgroundScope)
    val controller = DesktopChatController(
        bootstrapState = defaultDesktopBootstrapState(),
        scope = scope.backgroundScope,
        gatewayFactory = { FakeDesktopChatGateway(listOf("conv-1", "conv-2")) },
        rosterProvider = TEST_ROSTER,
        conversationChanges = server.transport,
    )
    val port = newPort()

    fun newPort() = DesktopChatSessionPort(controller, scope.backgroundScope)

    fun select(conversation: String) {
        controller.selectConversation(conversation)
        scope.runCurrent()
    }

    suspend fun status(index: Int, turn: String, state: String = "PROCESSING_API_RESPONSE") {
        server.status(index, turn, state)
        scope.runCurrent()
    }

    fun refuse() {
        server.answer.complete("rejected")
        scope.runCurrent()
    }
}

private data class StopCommand(val agent: String, val conversation: String, val turn: String)

private class DesktopStopServer(scope: CoroutineScope) {
    private val frames = MutableSharedFlow<AppServerReceivedFrame>()
    private var sequence = 0L
    val commands = mutableListOf<StopCommand>()
    var answer = CompletableDeferred<String>()
    val transport = IrohChannelTransport(scope = scope, testDialer = { config ->
        IrohConnectionHandle(config, "ticket", "session", adminRpcCall = ::rpc,
            observerStreamFrames = frames, close = {})
    })

    suspend fun status(index: Int, turn: String, state: String) {
        val seq = ++sequence
        frames.emit(AppServerProtocol.decodeFrame(
            """{"type":"update_loop_status","event_seq":$seq,"idempotency_key":"status-$seq",
                "emitted_at":"2026-06-07T01:00:00Z","runtime":{"agent_id":"agent-$index",
                "conversation_id":"conv-${index + 1}"},"loop_status":{"status":"$state","turn_id":"$turn"}}""",
            AppServerChannel.Stream,
        ))
    }

    private suspend fun rpc(method: String, path: String, body: String?): AdminRpcResponse {
        if (method != "turn.command" || path.isNotEmpty()) return AdminRpcResponse("other", false)
        val request = Json.parseToJsonElement(checkNotNull(body)).jsonObject
        fun field(name: String) = request.getValue(name).jsonPrimitive.content
        assertEquals("stop", field("op"))
        commands += StopCommand(field("agent_id"), field("conversation_id"), field("turn"))
        val status = answer.await()
        return AdminRpcResponse("reply", true, buildJsonObject {
            put("status", status)
            put("key", field("key"))
            put("code", "not_stopped")
        })
    }
}

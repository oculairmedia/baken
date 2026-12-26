package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.data.controller.AppServerController
import ca.oculair.baken.data.controller.node.FakeAppServerController
import ca.oculair.baken.data.controller.node.iroh.ServerStartedTurnFixtures.CONVERSATION
import ca.oculair.baken.data.controller.node.iroh.ServerStartedTurnFixtures.RUN
import ca.oculair.baken.data.controller.node.iroh.ServerStartedTurnFixtures.RUNTIME_SCOPE
import ca.oculair.baken.data.controller.node.iroh.ServerStartedTurnFixtures.assistant
import ca.oculair.baken.data.controller.node.iroh.ServerStartedTurnFixtures.decode
import ca.oculair.baken.data.controller.node.iroh.ServerStartedTurnFixtures.idleLoopStatus
import ca.oculair.baken.data.controller.node.iroh.ServerStartedTurnFixtures.loopStatus
import ca.oculair.baken.data.controller.node.iroh.ServerStartedTurnFixtures.turnFinished
import ca.oculair.baken.data.controller.node.iroh.auth.IrohAuthPolicy
import ca.oculair.baken.data.controller.node.link.NodeConnectionWire
import ca.oculair.baken.data.runtime.LoopPhase
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerInputMessage
import ca.oculair.baken.data.transport.appserver.AppServerInputPayload
import ca.oculair.baken.data.transport.appserver.AppServerProtocol
import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import ca.oculair.baken.runtime.RuntimeEventDraft
import ca.oculair.baken.runtime.RuntimeEventPayload
import ca.oculair.baken.runtime.RuntimeEventSource
import ca.oculair.baken.runtime.TurnCommand
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class InitiatorLifecycleTest {
    private enum class Dial { Alone, Admin, Viewing, Closed, Late, LateClosed, Replaced, Reset }

    @Test fun singleConnectionGetsOneTail() = runTest { exercise(Dial.Alone) }
    @Test fun adminDialDoesNotStealTheTail() = runTest { exercise(Dial.Admin) }
    @Test fun replacementViewerAndInitiatorBothGetTheTail() = runTest { exercise(Dial.Viewing) }
    @Test fun disconnectedInitiatorGetsNothingMore() = runTest { exercise(Dial.Closed) }

    @Test fun idleAndFinishAfterCollectorExitReachTheSupersededInitiator() = runTest { exercise(Dial.Late) }
    @Test fun closeAfterCollectorExitRetiresTheLeaseRecipient() = runTest { exercise(Dial.LateClosed) }
    @Test fun anotherInputReplacesALeaseWithNoEnd() = runTest { exercise(Dial.Replaced) }
    @Test fun resetDropsTheOutstandingRecipient() = runTest { exercise(Dial.Reset) }

    private suspend fun TestScope.exercise(dial: Dial) {
        val registry = ConnectionRegistry()
        val host = testTurnHost()
        val controller = ReplyController()
        val frames = MutableSharedFlow<AppServerReceivedFrame>()
        host.relayServerStartedTurns(frames, TurnFanoutDelivery(registry::viewersFor, observerWrites = host.observerWrites))
        val first = Phone()
        val connection = backgroundScope.launch { first.serve(controller, host, registry) }
        runCurrent()
        registry.register(CONVERSATION.value, registry.connections().single())
        first.sendInput(dial)
        runCurrent()
        assertEquals(1, host.liveTurnCount)
        frames.emit(decode(loopStatus(LoopPhase.ProcessingResponse, listOf(RUN))))
        runCurrent()
        assertTrue("PROCESSING_API_RESPONSE" in first.events)
        first.events.clear()

        val second = Phone()
        val successor = ReplyController()
        if (dial != Dial.Alone) {
            backgroundScope.launch { second.serve(successor, host, registry) }
            runCurrent()
            verifyClaim(dial, registry)
            if (dial == Dial.Closed) connection.cancelAndJoin()
        }
        suspend fun finishBody() {
            controller.finish.complete(Unit)
            runCurrent()
            assertEquals(0, host.liveTurnCount)
        }
        if (dial in setOf(Dial.Late, Dial.LateClosed, Dial.Replaced, Dial.Reset)) finishBody()
        val recorded = first.events.toList()
        when (dial) {
            Dial.LateClosed -> connection.cancelAndJoin()
            Dial.Reset -> host.lifecycle.disconnected()
            Dial.Replaced -> {
                second.sendInput(Dial.Admin)
                runCurrent()
                assertEquals(1, host.liveTurnCount)
                frames.emit(decode(loopStatus(LoopPhase.ProcessingResponse, listOf(RUN)).replace("turn-4d1c", "successor")))
                runCurrent()
                assertTrue("PROCESSING_API_RESPONSE" in second.events)
                successor.finish.complete(Unit)
            }
            else -> Unit
        }
        frames.emit(decode(idleLoopStatus()))
        frames.emit(turnFinished())
        runCurrent()
        if (dial in setOf(Dial.LateClosed, Dial.Replaced, Dial.Reset)) {
            assertEquals(recorded, first.events)
            return
        }
        if (dial != Dial.Late) finishBody()
        assertTail(dial, first, second)
        val before = first.events.toList()
        frames.emit(decode(loopStatus(LoopPhase.ProcessingResponse, listOf(RUN))))
        runCurrent()
        if (dial != Dial.Alone) assertEquals(before, first.events)
    }

    private suspend fun verifyClaim(dial: Dial, registry: ConnectionRegistry) {
        assertTrue(registry.viewersFor(CONVERSATION.value).isEmpty())
        if (dial == Dial.Viewing) registry.register(CONVERSATION.value, registry.connections().single())
    }

    private fun assertTail(dial: Dial, first: Phone, second: Phone) {
        val tail = listOf("WAITING_ON_INPUT", "turn_finished")
        if (dial == Dial.Closed) assertTrue(first.events.isEmpty()) else {
            assertEquals(tail, first.lifecycle())
            assertEquals(listOf("stream_delta") + tail, first.events.takeLast(3))
        }
        assertEquals(if (dial == Dial.Viewing) tail else emptyList(), second.lifecycle())
    }

    private class Phone(private val wire: FakeNodeWire = FakeNodeWire("a".repeat(64))) : NodeConnectionWire by wire {
        val events = mutableListOf<String>()
        override suspend fun writePush(frame: String) {
            val event = Json.parseToJsonElement(frame).jsonObject
            val kind = event["loop_status"]?.jsonObject?.text("status") ?: event.text("type")
            if (kind != null) events.add(kind)
        }

        fun lifecycle() = events.filterNot { it == "stream_delta" }

        suspend fun serve(controller: AppServerController, host: NodeTurnHost, registry: ConnectionRegistry) {
            IrohNodeConnection(
                wire = this,
                controller = controller,
                authentication = IrohConnectionAuthentication(
                    authPolicy = IrohAuthPolicy.PeerAllowlist(setOf(peerId)),
                    remoteEndpointId = peerId,
                ),
                connectionRegistry = registry,
                turnHost = host,
            ).serve()
        }

        suspend fun sendInput(dial: Dial) {
            val message = AppServerInputMessage.userText(text = "Start", clientMessageId = "cm-initiator-$dial")
            val input = AppServerCommand.Input(
                runtime = RUNTIME_SCOPE,
                payload = AppServerInputPayload.CreateMessage(listOf(message)),
                requestId = "request-$dial",
            )
            wire.inbound.send(AppServerProtocol.json.encodeToString(AppServerCommand.serializer(), input))
        }
    }

    private class ReplyController : AppServerController by FakeAppServerController() {
        val finish = CompletableDeferred<Unit>()
        override fun runTurn(command: TurnCommand) = flow {
            finish.await()
            val raw = assistant("Final answer")
            emit(
                RuntimeEventDraft(
                    backendId = command.backendId,
                    runtimeId = command.runtimeId,
                    source = RuntimeEventSource.LocalRuntime,
                    payload = RuntimeEventPayload.RemoteStreamFrame(frameId = raw, body = raw),
                ),
            )
        }
    }
}

package ca.oculair.baken.data.transport.iroh

import ca.oculair.baken.data.presence.identity
import ca.oculair.baken.data.runtime.AppServerTurnEngine
import ca.oculair.baken.data.transport.ServerFrame
import ca.oculair.baken.data.transport.appserver.AppServerChannel
import ca.oculair.baken.data.transport.appserver.AppServerClient
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerProtocol
import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.TelemetryRecorder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Stop of an active turn, over a fake App Server whose preconditions match the real one: an
 * `abort_message` is answered on the control lane with `success`/`aborted`, stream frames carry
 * the run id once the server has bound one, and a turn's input stays open until it ends.
 *
 *  - the stopped turn's output stops at once, while another conversation keeps streaming;
 *  - a Stop pressed before the run id exists waits for THAT turn's run id and never sends a
 *    run-less abort (which would stop whatever run the conversation is running);
 *  - an abort the server never answers ends in a synthetic terminal that is reported as such.
 */
class IrohChannelTransportStopTest {
    private val clientScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val recorder = TelemetryRecorder()
    private val recording = Telemetry.installRecorder(recorder)

    @AfterTest
    fun tearDown() {
        recording.close()
        clientScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    @Test
    fun reattachedSessionStopSendsTheHostsExactRunInAbortMessage() = runBlocking {
        val rig = rig(StopClient(abortAnswer = AbortAnswer.Stopped))
        val session = ca.oculair.baken.data.presence.ActiveTurnSession(clientScope)
        val source = rig.transport.activeTurnEvents
        val detach = ca.oculair.baken.data.session.graph.bindSessionTurns(session, source)
        val conversation = ca.oculair.baken.data.model.ConversationId(CONV_A)
        val agent = ca.oculair.baken.data.model.AgentId(AGENT)
        try {
            source.reportHostTurns(
                listOf(
                    ca.oculair.baken.data.transport.api.HostTurnRecord(
                        conversationId = conversation,
                        agentId = agent,
                        logicalRunId = ca.oculair.baken.runtime.RunId("logical-turn"),
                        serverRunId = ca.oculair.baken.runtime.RunId(RUN_A),
                        state = ca.oculair.baken.data.transport.api.HostTurnState.Open,
                    ),
                ),
            )
            val captured = checkNotNull(session.owner(conversation, agent).state.value.identity())
            assertTrue(ca.oculair.baken.data.session.graph.abortSessionTurn(session, source, agent, conversation, captured))
            val abort = rig.client.abortCommands.single()
            assertEquals(CONV_A, abort.runtime.conversationId)
            assertEquals(RUN_A, abort.runId)
        } finally {
            detach()
            session.close()
            rig.close()
        }
    }

    @Test
    fun legacyCancelNamesFirstRunAfterServerMovesToAnotherRun() = runBlocking {
        val rig = rig(StopClient(abortAnswer = AbortAnswer.CurrentRunOnly))
        try {
            rig.start(CONV_A)
            rig.client.emitAssistant(CONV_A, "first-step", RUN_A, seq = 1)
            rig.awaitContent("first-step")
            rig.client.emitAssistant(CONV_A, "next-step", RUN_B, seq = 2)
            rig.awaitContent("next-step")

            val stopped = requireNotNull(rig.transport.cancel(CONV_A)).await()

            assertEquals(RUN_A, rig.client.abortCommands.single().runId)
            kotlin.test.assertIs<ca.oculair.baken.data.transport.api.TurnStopOutcome.NotStopped>(stopped)
        } finally {
            rig.close()
        }
    }

    @Test
    fun framesOfTheStoppedTurnAreNotEmittedAfterStop() = runBlocking {
        val rig = rig(StopClient(abortAnswer = AbortAnswer.Gated))
        rig.start(CONV_A)
        rig.client.emitAssistant(CONV_A, "before", RUN_A, seq = 1)
        rig.awaitContent("before")

        rig.transport.cancel(CONV_A)
        withTimeout(3.seconds) { while (rig.client.abortCommands.isEmpty()) delay(10.milliseconds) }
        // Output already in flight when the server receives the abort still reaches the client.
        rig.client.emitAssistant(CONV_A, "after-stop", RUN_A, seq = 2)
        rig.client.emitAssistant(CONV_A, "after-stop-2", RUN_A, seq = 3)
        delay(300.milliseconds)
        rig.client.abortGate.complete(Unit)
        rig.awaitTerminal(CONV_A)

        assertEquals(listOf("before"), rig.contents(), "the stopped turn rendered output after Stop")
        rig.close()
    }

    @Test
    fun anotherConversationKeepsStreamingWhileAStopWaits() = runBlocking {
        val rig = rig(StopClient(abortAnswer = AbortAnswer.Never), serverTerminalWaitMs = 1_500L)
        rig.start(CONV_A)
        rig.start(CONV_B)
        rig.client.emitAssistant(CONV_A, "a-before", RUN_A, seq = 1)
        rig.awaitContent("a-before")

        rig.transport.cancel(CONV_A)
        rig.client.emitAssistant(CONV_A, "a-after", RUN_A, seq = 2)
        rig.client.emitAssistant(CONV_B, "b-during-wait", RUN_B, seq = 3)
        rig.awaitContent("b-during-wait")
        delay(300.milliseconds)

        // Streamed content accumulates per message, so any rendering of the later delta contains it.
        assertTrue(rig.contents().none { "a-after" in it }, "stopped turn rendered output: ${rig.contents()}")
        assertTrue(rig.client.abortCommands.none { it.runtime.conversationId == CONV_B }, "B must never be aborted")
        rig.close()
    }

    @Test
    fun stopBeforeTheRunIdExistsAbortsOnlyThatTurnsRunOnceItArrives() = runBlocking {
        val rig = rig(StopClient(abortAnswer = AbortAnswer.Stopped), serverTerminalWaitMs = 2_000L)
        rig.start(CONV_A)

        rig.transport.cancel(CONV_A)
        delay(300.milliseconds)
        assertTrue(rig.client.abortCommands.isEmpty(), "no run id yet: a run-less abort would hit any active run")

        rig.client.emitAssistant(CONV_A, "first-token", RUN_A, seq = 1)
        withTimeout(3.seconds) { while (rig.client.abortCommands.isEmpty()) delay(10.milliseconds) }

        val abort = rig.client.abortCommands.single()
        assertEquals(CONV_A, abort.runtime.conversationId)
        assertEquals(RUN_A, abort.runId, "the abort must name the captured turn's own run")
        rig.close()
    }

    @Test
    fun stopWhoseRunIdNeverArrivesSendsNoAbortAndEndsSynthetically() = runBlocking {
        val rig = rig(StopClient(abortAnswer = AbortAnswer.Stopped), serverTerminalWaitMs = 300L)
        rig.start(CONV_A)

        rig.transport.cancel(CONV_A)
        rig.awaitTerminal(CONV_A)
        delay(100.milliseconds)

        assertTrue(rig.client.abortCommands.isEmpty(), "never abort without the captured turn's run id")
        assertSyntheticTerminalReported(rig.turnId(CONV_A))
        rig.close()
    }

    @Test
    fun anAbortTheServerNeverAnswersEndsInASyntheticTerminalFlaggedAsSynthetic() = runBlocking {
        val rig = rig(StopClient(abortAnswer = AbortAnswer.Never), serverTerminalWaitMs = 300L)
        rig.start(CONV_A)
        rig.client.emitAssistant(CONV_A, "before", RUN_A, seq = 1)
        rig.awaitContent("before")

        rig.transport.cancel(CONV_A)
        rig.awaitTerminal(CONV_A)

        assertEquals("cancelled", rig.frames.filterIsInstance<ServerFrame.TurnDone>().single().status)
        assertSyntheticTerminalReported(rig.turnId(CONV_A))
        rig.close()
    }

    private suspend fun assertSyntheticTerminalReported(turnId: String) {
        fun report() = recorder.snapshot().singleOrNull {
            it.tag == "IrohTransport" && it.name == "cancel.terminal" && it.attrs["turnId"].toString() == turnId
        }
        // Reported just after the terminal is published, so give it a moment.
        withTimeoutOrNull(2.seconds) { while (report() == null) delay(10.milliseconds) }
        val terminal = report()
        assertTrue(terminal != null, "cancel must report how the stopped turn ended")
        assertEquals("CancelSynthetic", terminal.attrs["source"].toString())
        assertEquals("false", terminal.attrs["serverConfirmed"].toString())
    }

    private suspend fun rig(client: StopClient, serverTerminalWaitMs: Long = 1_000L): Rig {
        val engine = AppServerTurnEngine(client = client)
        val transport = IrohChannelTransport(
            scope = clientScope,
            activeConfigProvider = { IrohConnectConfig("iroh://ticket", "", "device", "test") },
            testDialer = { config ->
                IrohConnectionHandle(config = config, ticket = "ticket", sessionId = "session", turnEngine = engine, close = {})
            },
            serverTerminalWaitMs = serverTerminalWaitMs,
        )
        val frames = CopyOnWriteArrayList<ServerFrame>()
        val collector = clientScope.async(start = CoroutineStart.UNDISPATCHED) { transport.events.collect { frames.add(it) } }
        return Rig(client, transport, frames) {
            collector.cancel()
            transport.disconnect()
        }
    }

    private class Rig(
        val client: StopClient,
        val transport: IrohChannelTransport,
        val frames: MutableList<ServerFrame>,
        private val teardown: suspend () -> Unit,
    ) {
        suspend fun start(conversationId: String) {
            val subscribersBefore = client.subscribers
            assertTrue(transport.send(AGENT, conversationId, "hi", "otid-$conversationId", null, false))
            withTimeout(5.seconds) { while (conversationId !in client.inputs) delay(10.milliseconds) }
            // The engine subscribes to the stream before it sends input; a frame driven earlier is lost.
            withTimeout(5.seconds) { while (client.subscribers <= subscribersBefore) delay(5.milliseconds) }
        }

        fun contents(): List<String> = frames.filterIsInstance<ServerFrame.AssistantMessage>().map { it.content }

        suspend fun awaitContent(content: String) =
            withTimeout(5.seconds) { while (contents().none { content in it }) delay(10.milliseconds) }

        fun turnId(conversationId: String): String =
            frames.filterIsInstance<ServerFrame.TurnStarted>().first { it.conversationId == conversationId }.turnId

        suspend fun awaitTerminal(conversationId: String) = withTimeout(5.seconds) {
            val turnId = turnId(conversationId)
            while (frames.none { it is ServerFrame.TurnDone && it.turnId == turnId }) delay(10.milliseconds)
        }

        suspend fun close() = teardown()
    }

    private enum class AbortAnswer { Stopped, Gated, Never, CurrentRunOnly }

    /** One App Server: stream frames for every conversation on one lane, aborts answered per [abortAnswer]. */
    private class StopClient(private val abortAnswer: AbortAnswer) : AppServerClient {
        private val stream = MutableSharedFlow<AppServerReceivedFrame>(extraBufferCapacity = 64)
        override val events: Flow<AppServerReceivedFrame> = stream
        val abortCommands = CopyOnWriteArrayList<AppServerCommand.AbortMessage>()
        val inputs: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val subscribers: Int get() = stream.subscriptionCount.value
        val abortGate = CompletableDeferred<Unit>()
        private val currentRuns = ConcurrentHashMap<String, IrohRunId>()

        override suspend fun runtimeStart(command: AppServerCommand.RuntimeStart) =
            AppServerInboundFrame.RuntimeStartResponse(
                requestId = command.requestId,
                success = true,
                runtime = AppServerRuntimeScope(agentId = AGENT, conversationId = requireNotNull(command.conversationId)),
            )

        override suspend fun input(command: AppServerCommand.Input) {
            inputs += command.runtime.conversationId
            awaitCancellation()
        }

        override suspend fun sync(command: AppServerCommand.Sync): AppServerInboundFrame.SyncResponse = error("sync unused")

        override suspend fun abort(command: AppServerCommand.AbortMessage): AppServerInboundFrame.AbortMessageResponse {
            abortCommands += command
            when (abortAnswer) {
                AbortAnswer.Never -> CompletableDeferred<Unit>().await()
                AbortAnswer.Gated -> abortGate.await()
                AbortAnswer.Stopped, AbortAnswer.CurrentRunOnly -> Unit
            }
            return AppServerInboundFrame.AbortMessageResponse(
                requestId = command.requestId ?: "",
                runtime = command.runtime,
                aborted = abortAnswer != AbortAnswer.CurrentRunOnly ||
                    currentRuns[command.runtime.conversationId]?.value == command.runId,
                success = true,
            )
        }

        override suspend fun adminRpc(command: AppServerCommand.AdminRpc): AppServerInboundFrame.AdminRpcResponse =
            error("adminRpc unused")

        override suspend fun sendExternalToolResponse(command: AppServerCommand.ExternalToolCallResponse) = Unit

        suspend fun emitAssistant(conversationId: String, content: String, runId: String, seq: Long) {
            currentRuns[conversationId] = IrohRunId(runId)
            val delta = """{"message_type": "assistant_message", "id": "msg-$content", "content": "$content", "run_id": "$runId"}"""
            val body = """
                {"type": "stream_delta", "runtime": {"agent_id": "$AGENT", "conversation_id": "$conversationId"},
                 "event_seq": $seq, "emitted_at": "2026-12-01T00:00:00Z", "idempotency_key": "evt-$conversationId-$seq",
                 "delta": $delta}
            """.trimIndent()
            stream.emit(AppServerProtocol.decodeFrame(body, AppServerChannel.Stream))
        }
    }

    private companion object {
        const val AGENT = "agent-1"
        const val CONV_A = "conv-a"
        const val CONV_B = "conv-b"
        const val RUN_A = "run-a-real"
        const val RUN_B = "run-b-real"
    }
}

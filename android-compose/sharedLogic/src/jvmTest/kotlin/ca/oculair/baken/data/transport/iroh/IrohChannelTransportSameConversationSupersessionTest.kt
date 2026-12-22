package ca.oculair.baken.data.transport.iroh

import ca.oculair.baken.data.transport.api.SteeringTarget
import ca.oculair.baken.data.transport.iroh.steering.IrohTurnSteeringOutcome

import ca.oculair.baken.data.model.MessageId
import ca.oculair.baken.data.runtime.AppServerTurnEngine
import ca.oculair.baken.runtime.TurnInput
import ca.oculair.baken.data.transport.ServerFrame
import ca.oculair.baken.data.transport.api.ActiveTurnSteeringOutcome
import ca.oculair.baken.data.transport.appserver.AppServerChannel
import ca.oculair.baken.data.transport.appserver.AppServerClient
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerProtocol
import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Acceptance test for letta-mobile-53k65.4:
 * Same-conversation steering lifecycle in [IrohChannelTransport].
 *
 * A second user message for the local turn is offered to its already-active engine lease. It must
 * not create or displace an Iroh turn, and Stop must still target the original server run.
 */
class IrohChannelTransportSameConversationSupersessionTest {

    private val clientScope = CoroutineScope(SupervisorJob())

    @AfterTest
    fun tearDown() {
        clientScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    private fun transportWith(
        client: ScriptedClient,
        capabilities: Set<String>? = setOf(ACTIVE_TURN_INPUT_CAPABILITY),
    ): IrohChannelTransport {
        val engine = AppServerTurnEngine(
            client = client,
            requestIdFactory = { "runtime-start-1" },
        )
        client.engine = engine
        return IrohChannelTransport(
            scope = clientScope,
            activeConfigProvider = { IrohConnectConfig("iroh://ticket", "", "device", "test") },
            testDialer = { config ->
                IrohConnectionHandle(
                    config = config,
                    ticket = "ticket",
                    sessionId = "session-1",
                    turnEngine = engine,
                    serverCapabilities = capabilities,
                    close = {},
                )
            },
            serverTerminalWaitMs = 100L,
        )
    }

    @Test
    fun stopAfterQueuedMoveAbortsOnlyTheDestinationRunEvenIfTheRouteWasReleased(): Unit = runBlocking {
        val primary = ScriptedClient()
        val holder = ScriptedClient()
        val transport = transportWith(primary)
        val destination = transportWith(holder)
        val frames = CopyOnWriteArrayList<ServerFrame>()
        val collector = clientScope.async(start = CoroutineStart.UNDISPATCHED) { transport.events.collect { frames.add(it) } }
        try {
            transport.connect("iroh://ticket", "", "device", "test")
            destination.connect("iroh://ticket", "", "device", "test")
            val pinned = assertNotNull(destination.readyHandle.first())
            // The verified route installed by the queued move only governs future sends.
            val release = transport.turnDispatcher.routeVerified(AGENT, CONV_1) { pinned }
            val turn = startFirstTurn(transport, holder, frames)
            release()
            cancelConversation(transport, holder, turn.id)
            assertTrue(primary.abortCommands.isEmpty())
            assertFalse(primary.firstInputEntered.isCompleted)
        } finally {
            collector.cancel()
            destination.close()
            transport.close()
        }
    }

    @Test
    fun explicitResendStreamsOnlyFromChosenHandleAndNeverRedialsPrimary(): Unit = runBlocking {
        val primary = ScriptedClient()
        val holder = ScriptedClient()
        val transport = transportWith(primary)
        val destination = transportWith(holder)
        val frames = CopyOnWriteArrayList<ServerFrame>()
        val collector = clientScope.async(start = CoroutineStart.UNDISPATCHED) { transport.events.collect { frames.add(it) } }
        try {
            destination.connect("iroh://ticket", "", "device", "test")
            val pinned = assertNotNull(destination.readyHandle.first())
            assertFalse(holder.firstInputEntered.isCompleted)
            val input = IrohTurnSubmission(AGENT, CONV_1, TurnInput.UserMessage("otid-1", "first-message"))
            val send = async { transport.turnDispatcher.attached(input, pinned) }
            withTimeout(5.seconds) {
                holder.firstInputEntered.await()
                assertFalse(transport.turnDispatcher.attached(input, pinned))
                holder.emitAssistant(CONV_1, FIRST_RUN_ID, seq = 1)
                holder.emitStopReason(CONV_1, FIRST_RUN_ID, seq = 2)
                assertTrue(send.await())
                while (frames.none { it is ServerFrame.TurnDone }) delay(10.milliseconds)
            }
            assertFalse(primary.firstInputEntered.isCompleted)
            assertFalse(holder.secondInputEntered.isCompleted)
        } finally {
            collector.cancel()
            destination.close()
            transport.close()
        }
    }

    @Test
    fun steeringDoesNotRetargetASuccessorTurn(): Unit = runBlocking {
        val registry = IrohTurnRegistry()
        val ready = CompletableDeferred<IrohConnectionHandle>()
        val dispatcher = IrohTurnDispatcher(
            IrohTurnDispatcherDependencies(
                scope = clientScope,
                registry = registry,
                ready = { ready.await() },
                emitTurnFrame = { _, _ -> },
                emitDraft = { _, _ -> emptyList() },
                emitBoth = {},
                currentGeneration = { 1L },
            ),
        )
        // Seed ownership directly: only the delayed steering operation should await ready().
        val activeA = (registry.tryStart(
            IrohTurnRequest(
                token = IrohTurnToken(IrohConversationId(CONV_1), 1L, IrohTurnId("turn-a")),
                runId = IrohRunId("run-a"),
                agentId = IrohAgentId(AGENT),
                localMessageId = MessageId("otid-1"),
            ),
        ) as IrohTryStartResult.Started).turn
        val steering = clientScope.async(start = CoroutineStart.UNDISPATCHED) {
            dispatcher.steerActiveTurn(
                SteeringTarget(AGENT, CONV_1, "otid-1"), TurnInput.UserMessage("otid-2", "second-message"),
            )
        }

        assertTrue(registry.finish(activeA.token))
        val activeB = (registry.tryStart(
            IrohTurnRequest(
                token = IrohTurnToken(IrohConversationId(CONV_1), 1L, IrohTurnId("turn-b")),
                runId = IrohRunId("run-b"),
                agentId = IrohAgentId(AGENT),
                localMessageId = MessageId("otid-3"),
            ),
        ) as IrohTryStartResult.Started).turn
        ready.complete(
            IrohConnectionHandle(
                config = IrohConnectConfig("iroh://ticket", "", "device", "test"),
                ticket = "ticket",
                sessionId = "session-1",
                close = {},
            ),
        )
        assertEquals(IrohTurnSteeringOutcome.NotActive("active_turn_is_stale"), steering.await())

        assertEquals("otid-3", activeB.logicalRunId, "the delayed steering send cannot replace successor B")
        assertEquals(activeB, registry.getActiveTurn(IrohConversationId(CONV_1)))
    }

    @Test
    fun legacyHostAndAbsentTurnLeaveOrdinaryAdmissionAvailable(): Unit = runBlocking {
        val client = ScriptedClient()
        val transport = transportWith(client, capabilities = null)
        val frames = CopyOnWriteArrayList<ServerFrame>()
        val collector = clientScope.async(start = CoroutineStart.UNDISPATCHED) { transport.events.collect { frames.add(it) } }
        try {
            val target = SteeringTarget(AGENT, CONV_1, "otid-1")
            assertNull(transport.steerActiveTurn(target, "before", "before-id"))
            val first = startFirstTurn(transport, client, frames)
            assertNull(transport.steerActiveTurn(target, "unsupported", "otid-2"))
            assertFalse(client.secondInputEntered.isCompleted)
            assertFirstTurnOwnershipIsPreserved(transport, first.id)
        } finally {
            collector.cancel()
            transport.disconnect()
        }
    }

    @Test
    fun steeringCapturedForAnEarlierOwnerCannotFollowAReusedConversation(): Unit = runBlocking {
        val client = ScriptedClient()
        val transport = transportWith(client)
        val frames = CopyOnWriteArrayList<ServerFrame>()
        val collector = clientScope.async(start = CoroutineStart.UNDISPATCHED) { transport.events.collect { frames.add(it) } }
        try {
            val first = startFirstTurn(transport, client, frames)
            assertEquals(
                ActiveTurnSteeringOutcome.Rejected,
                transport.steerActiveTurn(SteeringTarget(AGENT, CONV_1, "retired"), "stale input", "otid-2"),
            )
            assertFalse(client.secondInputEntered.isCompleted)
            assertFirstTurnOwnershipIsPreserved(transport, first.id)
        } finally {
            collector.cancel()
            transport.disconnect()
        }
    }

    @Test
    fun steeringReturnsHostRejectionWithoutStartingAnotherTurn(): Unit = runBlocking {
        val client = ScriptedClient()
        val transport = transportWith(client)
        val frames = CopyOnWriteArrayList<ServerFrame>()
        val collector = clientScope.async(start = CoroutineStart.UNDISPATCHED) { transport.events.collect { frames.add(it) } }
        try {
            startFirstTurn(transport, client, frames)
            client.inputAccepted = AppServerInboundFrame.InputAccepted(
                requestId = "steer-2",
                runtime = AppServerRuntimeScope(AGENT, CONV_1),
                accepted = false,
                error = "host rejected input",
            )

            assertEquals(
                ActiveTurnSteeringOutcome.Rejected,
                transport.steerActiveTurn(SteeringTarget(AGENT, CONV_1, "otid-1"), "second-message", "otid-2"),
            )
            assertEquals(1, transport.activeTurnsCount())
        } finally {
            collector.cancel()
            transport.disconnect()
        }
    }

    @Test
    fun verifySameConversationSteeringPreservesActiveTurn(): Unit = runBlocking {
        val client = ScriptedClient()
        val transport = transportWith(client)
        val frames = CopyOnWriteArrayList<ServerFrame>()
        val collector = clientScope.async(start = CoroutineStart.UNDISPATCHED) { transport.events.collect { frames.add(it) } }

        try {
            val firstTurn = startFirstTurn(transport, client, frames)
            steerSecondMessage(transport, client, frames)

            assertFirstTurnOwnershipIsPreserved(transport, firstTurn.id)
            cancelConversation(transport, client, firstTurn.id)
            completeFirstTurn(client, frames, firstTurn)
            assertFinalState(transport, frames, firstTurn.id)
        } finally {
            collector.cancel()
            transport.disconnect()
        }
    }

    private suspend fun startFirstTurn(
        transport: IrohChannelTransport,
        client: ScriptedClient,
        frames: List<ServerFrame>,
    ): RunningTurn {
        transport.send(AGENT, CONV_1, "first-message", "otid-1", null, false)
        withTimeout(3.seconds) {
            client.firstInputEntered.await()
            val turn = requireNotNull(transport.turnRegistry().getActiveTurn(IrohConversationId(CONV_1)))
            val command = IrohTurnDispatch(turn, TurnInput.UserMessage("otid-1", "first-message")).command("session-1")
            while (client.engine.captureActiveTurnInputTarget(command, MessageId("otid-1")) == null ||
                frames.none { it is ServerFrame.TurnStarted }
            ) {
                delay(10.milliseconds)
            }
        }

        val started = frames.filterIsInstance<ServerFrame.TurnStarted>().single()
        val job = assertNotNull(
            transport.turnRegistry().getSendJob(IrohConversationId(CONV_1)),
            "job for turn #1 must be registered in activeSendJobs",
        )
        assertEquals(
            started.turnId,
            transport.activeTurnId(CONV_1),
            "active turn #1 must be registered in activeTurns",
        )
        assertTrue(job.isActive, "job for turn #1 must be active")
        assertTrue(transport.hasActiveChatTurn(CONV_1), "transport must report active chat turn for conv-1")
        return RunningTurn(started.turnId, started.runId, job)
    }

    private suspend fun steerSecondMessage(
        transport: IrohChannelTransport,
        client: ScriptedClient,
        frames: List<ServerFrame>,
    ) {
        val framesBefore = frames.size
        assertFalse(
            transport.send(AGENT, CONV_1, "queued-message", "otid-queued", null, false),
            "ordinary busy sends remain declined for the coordinator queue",
        )
        assertEquals(framesBefore, frames.size, "a declined send publishes no error or terminal")
        assertEquals(
            ActiveTurnSteeringOutcome.Unknown("unsupported"),
            transport.steerActiveTurn(SteeringTarget(AGENT, CONV_1, "otid-1"), "second-message", "otid-2"),
        )
        withTimeout(3.seconds) { client.secondInputEntered.await() }
        assertEquals(framesBefore, frames.size, "steering emits neither a second turn nor a terminal")
    }

    private fun assertFirstTurnOwnershipIsPreserved(transport: IrohChannelTransport, firstTurnId: String) {
        assertEquals(firstTurnId, transport.activeTurnId(CONV_1), "activeTurns must belong to turn #1")
        val job = transport.turnRegistry().getSendJob(IrohConversationId(CONV_1))
        assertNotNull(job, "activeSendJobs[CONV_1] must remain populated with turn #1's job")
        assertTrue(job.isActive, "turn #1's job must remain active")
        assertTrue(
            transport.hasActiveChatTurn(CONV_1),
            "hasActiveChatTurn must remain true while turn #1 is streaming",
        )
    }

    private suspend fun cancelConversation(
        transport: IrohChannelTransport,
        client: ScriptedClient,
        firstTurnId: String,
    ) {
        assertEquals(firstTurnId, transport.activeTurnId(CONV_1), "cancel must target turn #1")
        // A live run has streamed its run id; the Stop aborts exactly that run.
        client.emitAssistant(CONV_1, FIRST_RUN_ID, seq = 1)
        withTimeout(3.seconds) {
            while (transport.turnRegistry().snapshotForTest(IrohConversationId(CONV_1))?.runId?.value != FIRST_RUN_ID) {
                delay(10.milliseconds)
            }
        }
        val cancelResult = transport.cancel(CONV_1)
        assertNotNull(cancelResult, "cancel reports an outcome for the active turn")
        withTimeout(3.seconds) {
            while (client.abortCommands.isEmpty()) delay(10.milliseconds)
        }
        assertEquals(1, client.abortCommands.size, "abort_message was correctly sent targeting turn #1")
        val abortCmd = client.abortCommands.single()
        assertEquals(CONV_1, abortCmd.runtime.conversationId)
        assertEquals(AGENT, abortCmd.runtime.agentId)
        assertEquals(FIRST_RUN_ID, abortCmd.runId, "the abort names turn #1's own run")
    }

    private suspend fun completeFirstTurn(
        client: ScriptedClient,
        frames: List<ServerFrame>,
        firstTurn: RunningTurn,
    ) {
        client.emitStopReason(CONV_1, FIRST_RUN_ID, seq = 2)
        withTimeout(3.seconds) {
            while (frames.filterIsInstance<ServerFrame.TurnDone>().none { it.turnId == firstTurn.id }) {
                delay(10.milliseconds)
            }
        }
        firstTurn.job.join()
        delay(50.milliseconds)
    }

    private fun assertFinalState(
        transport: IrohChannelTransport,
        frames: List<ServerFrame>,
        firstTurnId: String,
    ) {
        assertEquals(0, transport.turnRegistry().activeTurnsCount(), "activeTurns map must be empty after all turns complete")
        assertEquals(0, transport.turnRegistry().activeSendJobsCount(), "activeSendJobs map must be empty after all turns complete")
        assertFalse(transport.hasActiveChatTurn(CONV_1), "hasActiveChatTurn must be false after completion")

        val turnDoneFrames = frames.filterIsInstance<ServerFrame.TurnDone>()
        assertEquals(1, turnDoneFrames.count { it.turnId == firstTurnId }, "turn #1 must receive exactly 1 terminal frame")
        assertEquals(1, turnDoneFrames.size, "the steered send never produced a turn of its own")
        assertTrue(frames.none { it is ServerFrame.Error && it.code == "iroh_turn_engine_busy" })
    }

    private fun IrohChannelTransport.activeTurnId(conversationId: String): String? =
        turnRegistry().snapshotForTest(IrohConversationId(conversationId))?.turnId?.value

    private fun IrohChannelTransport.turnRegistry(): IrohTurnRegistry {
        val field = IrohChannelTransport::class.java.getDeclaredField("turnRegistry")
        field.isAccessible = true
        return field.get(this) as IrohTurnRegistry
    }

    private data class RunningTurn(
        val id: String,
        val runId: String,
        val job: Job,
    )

    private companion object {
        const val AGENT = "agent-1"
        const val CONV_1 = "conv-1"
        const val FIRST_RUN_ID = "run-first-real"
    }

    private class ScriptedClient : AppServerClient {
        val stream = MutableSharedFlow<AppServerReceivedFrame>(extraBufferCapacity = 64)
        override val events: Flow<AppServerReceivedFrame> = stream

        val firstInputEntered = CompletableDeferred<Unit>()
        val secondInputEntered = CompletableDeferred<Unit>()
        lateinit var engine: AppServerTurnEngine
        private val inputCount = java.util.concurrent.atomic.AtomicInteger()

        val abortCommands = CopyOnWriteArrayList<AppServerCommand.AbortMessage>()
        var inputAccepted: AppServerInboundFrame.InputAccepted? = null

        override suspend fun runtimeStart(command: AppServerCommand.RuntimeStart): AppServerInboundFrame.RuntimeStartResponse =
            AppServerInboundFrame.RuntimeStartResponse(
                requestId = command.requestId,
                success = true,
                runtime = AppServerRuntimeScope(
                    agentId = command.agentId ?: AGENT,
                    conversationId = requireNotNull(command.conversationId),
                ),
            )

        override suspend fun input(command: AppServerCommand.Input) {
            secondInputEntered.complete(Unit)
        }

        override suspend fun inputAwaitingAcceptance(command: AppServerCommand.Input): AppServerInboundFrame.InputAccepted {
            if (inputCount.incrementAndGet() == 1) {
                firstInputEntered.complete(Unit)
                return AppServerInboundFrame.InputAccepted(
                    requestId = requireNotNull(command.requestId),
                    runtime = command.runtime,
                    accepted = true,
                    disposition = "started",
                )
            }
            return inputAccepted?.copy(requestId = requireNotNull(command.requestId))
                ?: throw UnsupportedOperationException("input acceptance unsupported")
        }

        override suspend fun sync(command: AppServerCommand.Sync): AppServerInboundFrame.SyncResponse =
            error("sync unused")

        override suspend fun abort(command: AppServerCommand.AbortMessage): AppServerInboundFrame.AbortMessageResponse {
            abortCommands.add(command)
            return AppServerInboundFrame.AbortMessageResponse(
                requestId = command.requestId ?: "",
                runtime = command.runtime,
                aborted = true,
                success = true,
            )
        }

        override suspend fun adminRpc(command: AppServerCommand.AdminRpc): AppServerInboundFrame.AdminRpcResponse =
            error("adminRpc unused")

        override suspend fun sendExternalToolResponse(command: AppServerCommand.ExternalToolCallResponse) = Unit

        suspend fun emitAssistant(conversationId: String, runId: String, seq: Long) = emitDelta(
            conversationId, seq, """{"message_type": "assistant_message", "id": "msg-$seq", "content": "hi", "run_id": "$runId"}""",
        )

        suspend fun emitStopReason(conversationId: String, runId: String, seq: Long) = emitDelta(
            conversationId, seq, """{"message_type": "stop_reason", "stop_reason": "end_turn", "run_id": "$runId"}""",
        )

        private suspend fun emitDelta(conversationId: String, seq: Long, delta: String) {
            val body = """
                {
                  "type": "stream_delta",
                  "runtime": {"agent_id": "$AGENT", "conversation_id": "$conversationId"},
                  "event_seq": $seq,
                  "emitted_at": "2026-08-23T00:00:00Z",
                  "idempotency_key": "evt-$conversationId-$seq",
                  "delta": $delta
                }
            """.trimIndent()
            stream.emit(AppServerProtocol.decodeFrame(body, AppServerChannel.Stream))
        }
    }
}

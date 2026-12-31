package ca.oculair.baken.data.transport.appserver

import app.cash.turbine.test
import ca.oculair.baken.data.controller.reconnect.AppServerClientGeneration
import ca.oculair.baken.data.controller.reconnect.ReconnectingAppServerClient
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import ca.oculair.baken.data.model.RequestId
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.CompactAgentProfile
import ca.oculair.baken.data.runtime.AppServerTurnEngine
import ca.oculair.baken.data.runtime.TurnInputAcknowledgement
import ca.oculair.baken.data.runtime.TurnInputAcknowledgementListener
import ca.oculair.baken.data.transport.appserver.turn.AppServerStopOutcome
import ca.oculair.baken.data.transport.appserver.turn.AppServerTurnId
import ca.oculair.baken.runtime.BackendId
import ca.oculair.baken.runtime.ConversationId
import ca.oculair.baken.runtime.RuntimeId
import ca.oculair.baken.runtime.TurnCommand
import ca.oculair.baken.runtime.TurnInput
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@OptIn(ExperimentalCoroutinesApi::class)
class AppServerClientTest {
    @Test
    fun namedStopRefusesMissingFalseMalformedOrUndiscoveredCapability() = runTest {
        listOf(null, "{}", "{\"turn_authority_v1\":false}", "{\"turn_authority_v1\":\"true\"}").forEach { caps ->
            val transport = FakeAppServerTransport()
            val client = DefaultAppServerClient(transport, parentScope = backgroundScope, requestTimeoutMs = 100)
            transport.answerStopInfo(caps)
            if (caps != null) client.appServerInfo(AppServerCommand.AppServerInfo("info"))
            val result = client.abortTurn(AppServerRuntimeScope("a", "c"), AppServerTurnId("T"), RequestId("stop"))
            assertEquals(AppServerStopOutcome.Unsupported, result)
            assertTrue(transport.sentControlCommands.none { it is AppServerCommand.AbortMessage })
        }
    }

    @Test
    fun namedStopWhileReconnectClientIsNotReadyWasNotSent() = runTest {
        val client = ReconnectingAppServerClient(connect = { error("must not connect") })
        assertEquals(AppServerStopOutcome.Failed("not_sent"), client.stopNamedTurn())
    }

    @Test
    fun namedStopOnFailedRegistryWasNotSent() = runTest {
        val transport = FakeAppServerTransport()
        val client = DefaultAppServerClient(transport, parentScope = backgroundScope)
        discoverStop(client, transport)
        transport.connectedState.value = false
        runCurrent()
        assertEquals(AppServerStopOutcome.Failed("not_sent"), client.stopNamedTurn())
        assertTrue(transport.sentControlCommands.none { it is AppServerCommand.AbortMessage })
    }

    @Test
    fun namedStopDoesNotReuseCapabilityAfterReconnect() = runTest {
        val first = FakeAppServerTransport()
        val second = FakeAppServerTransport()
        val state = MutableStateFlow<AppServerConnectionState>(AppServerConnectionState.Ready)
        val initial = DefaultAppServerClient(first, parentScope = backgroundScope)
        val successor = DefaultAppServerClient(second, parentScope = backgroundScope, requestTimeoutMs = 100)
        discoverStop(initial, first)
        val generations = listOf(
            AppServerClientGeneration(initial, state, {}),
            AppServerClientGeneration(successor, MutableStateFlow(AppServerConnectionState.Ready), {}),
        ).iterator()
        val client = ReconnectingAppServerClient(connect = { generations.next() }, sleep = {})
        client.start(backgroundScope)
        runCurrent()
        assertEquals(true, client.serverInfo.value?.capability("turn_authority_v1"))
        state.value = AppServerConnectionState.Failed(terminal = false, reason = "test disconnect")
        runCurrent()
        assertEquals(null, client.serverInfo.value)
        val routed = DualLaneAppServerClient(runtime = client, admin = initial)
        assertEquals(AppServerStopOutcome.Unsupported, routed.stopNamedTurn())
        assertTrue(first.sentControlCommands.none { it is AppServerCommand.AbortMessage })
        assertEquals(1, second.sentControlCommands.filterIsInstance<AppServerCommand.AppServerInfo>().size)
        assertTrue(second.sentControlCommands.none { it is AppServerCommand.AbortMessage })
    }

    @Test
    fun namedStopAsksAgainAfterALostCapabilityAnswer() = runTest {
        val transport = FakeAppServerTransport()
        val client = DefaultAppServerClient(transport, parentScope = backgroundScope, requestTimeoutMs = 100)
        assertEquals(AppServerStopOutcome.Unsupported, client.stopNamedTurn())
        assertTrue(transport.sentControlCommands.none { it is AppServerCommand.AbortMessage })
        transport.answerStopInfo("""{"turn_authority_v1":true}""")
        assertEquals(AppServerStopOutcome.Pending, client.stopNamedTurn())
        assertEquals(2, transport.sentControlCommands.filterIsInstance<AppServerCommand.AppServerInfo>().size)
        assertEquals(1, transport.sentControlCommands.filterIsInstance<AppServerCommand.AbortMessage>().size)
    }

    private suspend fun AppServerClient.stopNamedTurn() =
        abortTurn(AppServerRuntimeScope("a", "c"), AppServerTurnId("T"), RequestId("stop"))

    @Test
    fun abortTurnChecksRequestAndRuntimeAndReportsOutcome() = runTest {
        val transport = FakeAppServerTransport()
        val client = DefaultAppServerClient(transport, parentScope = backgroundScope, requestTimeoutMs = 1_000)
        val scope = AppServerRuntimeScope("agent", "conv")
        val turn = AppServerTurnId("T")
        val refused = AppServerInboundFrame.AbortMessageResponse("stop", scope, aborted = false, success = true)
        suspend fun stop(reply: AppServerInboundFrame.AbortMessageResponse): AppServerStopOutcome {
            transport.answerStopInfo("""{"turn_authority_v1":true}""")
            val answerInfo = transport.onControlCommand
            transport.onControlCommand = command@{
                if (it is AppServerCommand.AppServerInfo) return@command answerInfo(it)
                assertEquals(AppServerCommand.AbortMessage(scope, "stop", turnId = turn), it)
                transport.emitControl(refused.copy(requestId = "other", aborted = true))
                transport.emitControl(refused.copy(runtime = scope.copy(agentId = "other"), aborted = true))
                transport.emitControl(reply)
            }
            return client.abortTurn(scope, turn, RequestId("stop"))
        }
        assertEquals(AppServerStopOutcome.NotStopped, stop(refused))
        assertEquals(AppServerStopOutcome.NotStopped, stop(refused.copy(reason = "unknown")))
        assertEquals(AppServerStopOutcome.StaleTurn, stop(refused.copy(reason = "stale_turn")))
        assertEquals(AppServerStopOutcome.Stopped, stop(refused.copy(aborted = true)))
        val failed = refused.copy(success = false, reason = "stale_turn", error = "inactive")
        assertEquals(AppServerStopOutcome.Failed("inactive"), stop(failed))
        assertEquals(5, transport.sentControlCommands.filterIsInstance<AppServerCommand.AbortMessage>().size)
        assertEquals(1, transport.sentControlCommands.filterIsInstance<AppServerCommand.AppServerInfo>().size)
    }

    @Test
    fun abortTurnRemainsPendingOnTimeoutOrDisconnect() = runTest {
        val transport = FakeAppServerTransport()
        val client = DefaultAppServerClient(transport, parentScope = backgroundScope, requestTimeoutMs = 1_000)
        discoverStop(client, transport)
        val scope = AppServerRuntimeScope("agent", "conv")
        val turn = AppServerTurnId("T")
        transport.onControlCommand = {}
        assertEquals(AppServerStopOutcome.Pending, client.abortTurn(scope, turn, RequestId("timeout")))
        transport.onControlCommand = { transport.connectedState.value = false }
        assertEquals(AppServerStopOutcome.Pending, client.abortTurn(scope, turn, RequestId("disconnect")))
    }

    @Test
    fun runtimeStartSendsTypedCommandAndCorrelatesControlResponse() = runTest {
        val transport = FakeAppServerTransport()
        val client = DefaultAppServerClient(transport, parentScope = backgroundScope, requestTimeoutMs = 1_000)

        val response = backgroundScope.async {
            client.runtimeStart(
                AppServerCommand.RuntimeStart(
                    requestId = "start-1",
                    agentId = "agent-1",
                ),
            )
        }
        runCurrent()

        val sent = assertIs<AppServerCommand.RuntimeStart>(transport.sentControlCommands.first())
        assertEquals("start-1", sent.requestId)
        transport.emitControl(
            runtimeStartResponse(
                requestId = "unrelated",
                runtime = runtime,
            ),
        )
        transport.emitControl(
            runtimeStartResponse(
                requestId = "start-1",
                runtime = runtime,
            ),
        )

        assertEquals(runtime, response.await().runtime)
    }

    @Test
    fun inputWithRequestIdAwaitsItsInputAcceptedAndIgnoresOthers() = runTest {
        val transport = FakeAppServerTransport()
        val client = DefaultAppServerClient(transport, parentScope = backgroundScope, requestTimeoutMs = 1_000)
        val input = AppServerCommand.Input(
            runtime = runtime,
            payload = AppServerInputPayload.CreateMessage(listOf(AppServerInputMessage.userText("hi"))),
            requestId = "input-1",
        )

        val accepted = backgroundScope.async { client.inputAwaitingAcceptance(input) }
        runCurrent()

        assertEquals("input-1", assertIs<AppServerCommand.Input>(transport.sentControlCommands.single()).requestId)
        transport.emitControl(AppServerInboundFrame.InputAccepted("other", runtime, accepted = true, disposition = "started"))
        transport.emitControl(AppServerInboundFrame.InputAccepted("input-1", runtime, accepted = true, disposition = "queued"))

        val ack = accepted.await()
        assertEquals(true, ack.accepted)
        assertEquals(true, ack.queued)
    }

    @Test
    fun missingProfileDoesNotBlockStart() = runTest {
        val transport = FakeAppServerTransport()
        val client = DefaultAppServerClient(transport, parentScope = backgroundScope, vouchesForRuntimeScope = true)
        val started = backgroundScope.async {
            client.runtimeStart(AppServerCommand.RuntimeStart(requestId = "start", agentId = "agent-1"))
        }
        advanceTimeBy(5_000L)
        runCurrent()
        assertIs<AppServerCommand.RuntimeStart>(transport.sentControlCommands.last())
        transport.emitControl(runtimeStartResponse("start", runtime))
        started.await()
    }

    @Test
    fun slowProfileCannotReplaceNewerRecord() = runTest {
        val policy = CompactProfileRuntimePolicy()
        val current = buildJsonObject {
            put("id", "agent-1")
            put("tags", buildJsonArray { add(CompactAgentProfile.TAG) })
        }
        policy.prepareLocal(AppServerCommand.RuntimeStart(requestId = "start", agentId = "agent-1")) { read ->
            policy.learn(current)
            AppServerInboundFrame.AgentRetrieveResponse(read.requestId, true, buildJsonObject {
                put("id", "agent-1")
                put("tags", buildJsonArray {})
            })
        }
        assertEquals(true, policy.isCompact(AgentId("agent-1")))
    }

    @Test
    fun freshLocalClientsLoadTagsBeforeFirstStartAndInput() = runTest {
        val record = buildJsonObject {
            put("id", "agent-1")
            put("tags", buildJsonArray { add("baken:first-setup:key"); add(CompactAgentProfile.TAG) })
        }
        repeat(2) {
            val transport = FakeAppServerTransport()
            val client = DefaultAppServerClient(transport, parentScope = backgroundScope, vouchesForRuntimeScope = true)
            val started = backgroundScope.async {
                client.runtimeStart(AppServerCommand.RuntimeStart(requestId = "start", agentId = "agent-1"))
            }
            runCurrent()
            val read = assertIs<AppServerCommand.AgentRetrieve>(transport.sentControlCommands.single())
            transport.emitControl(AppServerInboundFrame.AgentRetrieveResponse(read.requestId, true, record))
            runCurrent()
            assertEquals(emptyList(), assertIs<AppServerCommand.RuntimeStart>(transport.sentControlCommands[1]).skillSources)
            transport.emitControl(runtimeStartResponse("start", runtime))
            started.await()
            val message = AppServerInputPayload.CreateMessage(listOf(AppServerInputMessage.userText("hi")))
            client.input(AppServerCommand.Input(runtime = runtime, payload = message))
            val sent = assertIs<AppServerCommand.Input>(transport.sentControlCommands.last())
            assertEquals(CompactAgentProfile.CLIENT_TOOLS, assertIs<AppServerInputPayload.CreateMessage>(sent.payload).clientToolAllowlist)
        }
    }

    /** A compact agent's run drops the skills catalog (a second runtime_start) and its inputs offer only the core tools. */
    @Test
    fun aCompactAgentsRunHasNoSkillsAndItsInputsOnlyTheCoreTools() = runTest {
        val transport = FakeAppServerTransport()
        val client = DefaultAppServerClient(transport, parentScope = backgroundScope, requestTimeoutMs = 1_000)
        val compactAgent = buildJsonObject {
            put("id", "agent-1")
            put("tags", buildJsonArray { add("profile:compact") })
        }

        val started = backgroundScope.async {
            client.runtimeStart(AppServerCommand.RuntimeStart(requestId = "start-1", agentId = "agent-1"))
        }
        runCurrent()
        assertEquals(null, assertIs<AppServerCommand.RuntimeStart>(transport.sentControlCommands.single()).skillSources)
        transport.emitControl(runtimeStartResponse("start-1", runtime).copy(agent = compactAgent))
        runCurrent()
        val followUp = assertIs<AppServerCommand.RuntimeStart>(transport.sentControlCommands[1])
        assertEquals(emptyList(), followUp.skillSources)
        assertEquals("conv-1", followUp.conversationId)
        transport.emitControl(runtimeStartResponse(followUp.requestId, runtime))
        assertEquals(runtime, started.await().runtime)

        client.input(
            AppServerCommand.Input(
                runtime = runtime,
                payload = AppServerInputPayload.CreateMessage(
                    listOf(AppServerInputMessage.userText("hi")),
                    clientToolAllowlist = listOf("Canvas"),
                ),
            ),
        )
        val sent = assertIs<AppServerCommand.Input>(transport.sentControlCommands[2])
        assertEquals(CompactAgentProfile.CLIENT_TOOLS, assertIs<AppServerInputPayload.CreateMessage>(sent.payload).clientToolAllowlist)

        // Known compact now: the next run starts without skills at once.
        val again = backgroundScope.async { client.runtimeStart(AppServerCommand.RuntimeStart(requestId = "start-2", agentId = "agent-1")) }
        runCurrent()
        assertEquals(emptyList(), assertIs<AppServerCommand.RuntimeStart>(transport.sentControlCommands[3]).skillSources)
        transport.emitControl(runtimeStartResponse("start-2", runtime).copy(agent = compactAgent))
        again.await()
        assertEquals(4, transport.sentControlCommands.size)
    }

    // letta-mobile-qygvv.6
    @Test
    fun clientCorrelatesQueueResponsesByRequestId() = runTest {
        val transport = FakeAppServerTransport()
        val client = DefaultAppServerClient(transport, parentScope = backgroundScope, requestTimeoutMs = 1_000)

        val removal = backgroundScope.async {
            client.removeQueueItem(AppServerCommand.RemoveQueueItem("remove-1", runtime, "q-1"))
        }
        val resume = backgroundScope.async { client.resumeQueue(AppServerCommand.ResumeQueue(runtime, "resume-1")) }
        runCurrent()

        assertIs<AppServerCommand.RemoveQueueItem>(transport.sentControlCommands[0])
        assertIs<AppServerCommand.ResumeQueue>(transport.sentControlCommands[1])
        transport.emitControl(AppServerInboundFrame.ResumeQueueResponse("resume-1", runtime, resumed = 1, success = true))
        transport.emitControl(AppServerInboundFrame.RemoveQueueItemResponse("other", success = false, itemId = "q-9"))
        transport.emitControl(AppServerInboundFrame.RemoveQueueItemResponse("remove-1", success = true, itemId = "q-1"))

        assertEquals("q-1", removal.await().itemId)
        assertTrue(removal.await().success)
        assertEquals(1, resume.await().resumed)
    }

    @Test
    fun awaitingAcceptanceRequiresARequestIdAndPlainInputStillSendsWithout() = runTest {
        val transport = FakeAppServerTransport()
        val client = DefaultAppServerClient(transport, parentScope = backgroundScope, requestTimeoutMs = 1_000)
        val input = AppServerCommand.Input(
            runtime = runtime,
            payload = AppServerInputPayload.CreateMessage(listOf(AppServerInputMessage.userText("hi"))),
        )

        assertFailsWith<IllegalArgumentException> { client.inputAwaitingAcceptance(input) }
        client.input(input)
        client.changeDeviceState(
            AppServerCommand.ChangeDeviceState(runtime, AppServerDeviceStatePayload(mode = AppServerPermissionMode.Strict))
        )

        assertEquals(null, assertIs<AppServerCommand.Input>(transport.sentControlCommands[0]).requestId)
        assertIs<AppServerCommand.ChangeDeviceState>(transport.sentControlCommands[1])
    }

    @Test
    fun generationIsNotPoisonedWhenTransportStartsDisconnected() = runTest {
        // Regression: the init disconnect-watcher used `dropWhile { it }`, but the
        // real transport's isConnected StateFlow starts `false`, so the watcher
        // fired failAll() at construction and every request threw "generation
        // already failed" — turns never started after the reconnect layer landed.
        val transport = FakeAppServerTransport(initiallyConnected = false)
        val client = DefaultAppServerClient(transport, parentScope = backgroundScope, requestTimeoutMs = 1_000)

        // The socket comes up after construction.
        transport.connectedState.value = true
        val response = backgroundScope.async {
            client.runtimeStart(AppServerCommand.RuntimeStart(requestId = "start-1", agentId = "agent-1"))
        }
        runCurrent()

        assertIs<AppServerCommand.RuntimeStart>(transport.sentControlCommands.first())
        transport.emitControl(runtimeStartResponse(requestId = "start-1", runtime = runtime))

        // With the bug this threw IllegalStateException("generation already failed").
        assertEquals(runtime, response.await().runtime)
    }

    @Test
    fun parentScopedRouterIsSubscribedBeforeAnImmediateResponse() = runTest {
        val transport = FakeAppServerTransport()
        transport.onControlCommand = { command ->
            if (command is AppServerCommand.RuntimeStart) {
                transport.emitControl(runtimeStartResponse(requestId = command.requestId, runtime = runtime))
            }
        }
        val client = DefaultAppServerClient(
            transport = transport,
            parentScope = backgroundScope,
            requestTimeoutMs = 1_000,
        )

        val response = client.runtimeStart(
            AppServerCommand.RuntimeStart(requestId = "start-immediate", agentId = "agent-1"),
        )

        assertEquals(runtime, response.runtime)
    }

    @Test
    fun connectedGenerationFailsPendingRequestImmediatelyOnDisconnect() = runTest {
        val pending = startPendingRuntimeStart("start-disconnect")
        assertIs<AppServerCommand.RuntimeStart>(pending.transport.sentControlCommands.single())

        pending.transport.connectedState.value = false
        runCurrent()

        assertIs<AppServerRequestFailedException>(pending.failure.await())
    }

    @Test
    fun ownerTeardownFailsPendingRequestImmediately() = runTest {
        val pending = startPendingRuntimeStart("start-close")
        pending.client.failPendingRequests("test generation closed")
        runCurrent()

        assertIs<AppServerRequestFailedException>(pending.failure.await())
    }

    private fun TestScope.startPendingRuntimeStart(requestId: String): PendingRuntimeStart {
        val transport = FakeAppServerTransport(initiallyConnected = true)
        val client = DefaultAppServerClient(
            transport = transport,
            parentScope = backgroundScope,
            requestTimeoutMs = 60_000,
        )
        val failure = backgroundScope.async {
            runCatching {
                client.runtimeStart(AppServerCommand.RuntimeStart(requestId = requestId, agentId = "agent-1"))
            }.exceptionOrNull()
        }
        runCurrent()
        return PendingRuntimeStart(transport, client, failure)
    }

    @Test
    fun syncAndAbortRequireRequestIdsForCorrelation() = runTest {
        val client = DefaultAppServerClient(FakeAppServerTransport(), requestTimeoutMs = 10)

        assertFailsWith<IllegalArgumentException> {
            client.sync(AppServerCommand.Sync(runtime = runtime))
        }
        assertFailsWith<IllegalArgumentException> {
            client.abort(AppServerCommand.AbortMessage(runtime = runtime))
        }
    }

    @Test
    fun timeoutCancelsPendingCorrelation() = runTest {
        val client = DefaultAppServerClient(FakeAppServerTransport(), requestTimeoutMs = 10)

        assertFailsWith<AppServerRequestTimeoutException> {
            client.runtimeStart(
                AppServerCommand.RuntimeStart(
                    requestId = "start-timeout",
                    agentId = "agent-1",
                ),
            )
        }
    }

    @Test
    fun duplicateResponseIsIgnoredAfterFirstCompletion() = runTest {
        val transport = FakeAppServerTransport()
        val client = DefaultAppServerClient(transport, parentScope = backgroundScope, requestTimeoutMs = 1_000)
        val response = backgroundScope.async {
            client.sync(
                AppServerCommand.Sync(
                    runtime = runtime,
                    requestId = "sync-1",
                ),
            )
        }
        runCurrent()

        transport.emitControl(syncResponse(requestId = "sync-1", runtime = runtime, success = true))
        transport.emitControl(syncResponse(requestId = "sync-1", runtime = runtime, success = false))

        assertEquals(true, response.await().success)
    }

    @Test
    fun clientMethodsSerializeCommandsToControlOnly() = runTest {
        val transport = FakeAppServerTransport()
        val client = DefaultAppServerClient(transport, parentScope = backgroundScope, requestTimeoutMs = 1_000)

        client.input(
            AppServerCommand.Input(
                runtime = runtime,
                payload = AppServerInputPayload.CreateMessage(
                    messages = listOf(AppServerInputMessage.userText("hello")),
                ),
            ),
        )
        client.sendExternalToolResponse(
            AppServerCommand.ExternalToolCallResponse(
                requestId = "external-tool-1",
                result = AppServerExternalToolResult(
                    content = listOf(AppServerExternalToolResultContent(type = "text", text = "ok")),
                ),
            ),
        )

        assertIs<AppServerCommand.Input>(transport.sentControlCommands[0])
        assertIs<AppServerCommand.ExternalToolCallResponse>(transport.sentControlCommands[1])
    }

    @Test
    fun eventsMergeControlAndStreamFrames() = runTest {
        val transport = FakeAppServerTransport()
        val client = DefaultAppServerClient(transport, parentScope = backgroundScope, requestTimeoutMs = 1_000)

        client.events.test {
            transport.emitControl(syncResponse(requestId = "sync-1", runtime = runtime))
            transport.emitStream(streamDelta())

            assertIs<AppServerInboundFrame.SyncResponse>(awaitItem().frame)
            assertIs<AppServerInboundFrame.StreamDelta>(awaitItem().frame)
            cancelAndIgnoreRemainingEvents()
        }
    }

    private companion object {
        val runtime = AppServerRuntimeScope("agent-1", "conv-1")
    }
}

/** Both orderings pass through the actual request registry, including its asynchronous sender. */
@OptIn(ExperimentalCoroutinesApi::class)
class AppServerPlacementAdmissionTest {
    private val runtime = AppServerRuntimeScope("agent-1", "conv-1")
    private val transport = FakeAppServerTransport()
    private val acknowledgements = mutableListOf<TurnInputAcknowledgement>()
    private lateinit var engine: AppServerTurnEngine
    private var attempts = 0

    @Test
    fun abortAfterTheRetryCheckButBeforeTheRegistrySenderPreventsEnqueue() = runTest {
        startRefusedTurn {
            // The retry already passed its outer guard. Schedule abort one task ahead of the registry's async send.
            launch { engine.abort(runtime, runId = null) }
        }
        advanceTimeBy(RETRY_DELAY_MS)
        runCurrent()

        assertEquals(2, attempts, "the second request reached the client")
        val sent = transport.sentControlCommands
        assertEquals(2, sent.size, "only the original input and abort reached the wire")
        assertIs<AppServerCommand.Input>(sent.first())
        assertIs<AppServerCommand.AbortMessage>(sent.last())
        assertEquals("placement_unavailable", acknowledgements.single().error)
    }

    @Test
    fun abortWaitsForTheRetryEnqueueButNotForItsAcknowledgement() = runTest {
        startRefusedTurn()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        transport.beforeEnqueue = { command ->
            if (command is AppServerCommand.Input) {
                entered.complete(Unit)
                release.await()
            }
        }
        advanceTimeBy(RETRY_DELAY_MS)
        runCurrent()
        assertTrue(entered.isCompleted, "the retry entered sendControl")
        val abort = async { engine.abort(runtime, runId = null) }
        runCurrent()
        assertEquals(1, transport.sentControlCommands.size, "abort cannot pass a suspended enqueue")

        release.complete(Unit)
        runCurrent()
        assertTrue(abort.isCompleted, "abort must proceed while the retry acknowledgement is withheld")
        assertTrue(abort.await().success)
        assertTrue(acknowledgements.isEmpty())
        val sent = transport.sentControlCommands
        assertEquals(3, sent.size)
        val first = assertIs<AppServerCommand.Input>(sent[0])
        val retry = assertIs<AppServerCommand.Input>(sent[1])
        assertTrue(first.requestId != retry.requestId)
        assertEquals(first.copy(requestId = retry.requestId), retry)
        assertIs<AppServerCommand.AbortMessage>(sent[2])

        transport.emitControl(
            AppServerInboundFrame.InputAccepted(requireNotNull(retry.requestId), runtime, accepted = false, error = "stopped"),
        )
        runCurrent()
        assertEquals("stopped", acknowledgements.single().error)
    }

    private fun TestScope.startRefusedTurn(beforeRetry: () -> Unit = {}) {
        val real = DefaultAppServerClient(transport, parentScope = backgroundScope)
        val observing = object : AppServerClient by real {
            override suspend fun inputAwaitingAcceptance(command: AppServerCommand.Input): AppServerInboundFrame.InputAccepted {
                if (++attempts == 2) beforeRetry()
                return real.inputAwaitingAcceptance(command)
            }
        }
        var request = 0
        engine = AppServerTurnEngine(
            client = observing,
            requestIdFactory = { "request-${++request}" },
            runtimeScopeResolver = { runtime },
            nowMs = { testScheduler.currentTime },
        )
        transport.onControlCommand = { command ->
            if (command is AppServerCommand.AbortMessage) {
                transport.emitControl(
                    AppServerInboundFrame.AbortMessageResponse(
                        requireNotNull(command.requestId), runtime, aborted = false, success = true,
                    ),
                )
            }
        }
        val prompt = TurnCommand(
            backendId = BackendId("app-server"),
            runtimeId = RuntimeId("test-runtime"),
            agentId = AgentId(runtime.agentId),
            conversationId = ConversationId(runtime.conversationId),
            input = TurnInput.UserMessage(localMessageId = "local-1", text = "hello"),
        )
        launch(TurnInputAcknowledgementListener { acknowledgements.add(it) }) { engine.runTurn(prompt).collect() }
        runCurrent()
        val input = assertIs<AppServerCommand.Input>(transport.sentControlCommands.single())
        val refusal = """
            {"type":"input_accepted","request_id":"${input.requestId}",
            "runtime":{"agent_id":"agent-1","conversation_id":"conv-1"},
            "accepted":false,"error":"placement_unavailable","retry_after_ms":$RETRY_DELAY_MS}
        """.trimIndent()
        transport.emitControl(AppServerProtocol.decodeFrame(refusal, AppServerChannel.Control).frame)
        runCurrent()
        assertTrue(acknowledgements.isEmpty())
    }

    private companion object {
        const val RETRY_DELAY_MS = 2_000L
    }
}

private class FakeAppServerTransport(initiallyConnected: Boolean = true) : AppServerTransport {
    override val controlFrames = MutableSharedFlow<AppServerReceivedFrame>(extraBufferCapacity = 16)
    override val streamFrames = MutableSharedFlow<AppServerReceivedFrame>(extraBufferCapacity = 16)
    // Real transports start Disconnected(false) and flip to true once the socket
    // opens; the interface default flowOf(true) hid the init-watcher poison bug.
    val connectedState = kotlinx.coroutines.flow.MutableStateFlow(initiallyConnected)
    override val isConnected = connectedState
    val sentControlCommands = mutableListOf<AppServerCommand>()
    var beforeEnqueue: suspend (AppServerCommand) -> Unit = {}
    var onControlCommand: suspend (AppServerCommand) -> Unit = {}

    override suspend fun sendControl(command: AppServerCommand) {
        beforeEnqueue(command)
        sentControlCommands += command
        onControlCommand(command)
    }

    fun emitControl(frame: AppServerInboundFrame) {
        controlFrames.tryEmit(
            AppServerReceivedFrame(
                channel = AppServerChannel.Control,
                frame = frame,
                raw = kotlinx.serialization.json.buildJsonObject { },
            ),
        )
    }

    fun emitStream(frame: AppServerInboundFrame) {
        streamFrames.tryEmit(
            AppServerReceivedFrame(
                channel = AppServerChannel.Stream,
                frame = frame,
                raw = kotlinx.serialization.json.buildJsonObject { },
            ),
        )
    }
}

private data class PendingRuntimeStart(
    val transport: FakeAppServerTransport,
    val client: DefaultAppServerClient,
    val failure: Deferred<Throwable?>,
)

private fun runtimeStartResponse(
    requestId: String,
    runtime: AppServerRuntimeScope,
): AppServerInboundFrame.RuntimeStartResponse =
    AppServerInboundFrame.RuntimeStartResponse(
        requestId = requestId,
        success = true,
        runtime = runtime,
        created = AppServerCreatedRuntimeEntities(agent = false, conversation = false),
    )

private fun syncResponse(
    requestId: String,
    runtime: AppServerRuntimeScope,
    success: Boolean = true,
): AppServerInboundFrame.SyncResponse =
    AppServerInboundFrame.SyncResponse(
        requestId = requestId,
        runtime = runtime,
        success = success,
    )

private fun streamDelta(): AppServerInboundFrame.StreamDelta =
    AppServerInboundFrame.StreamDelta(
        runtime = AppServerRuntimeScope("agent-1", "conv-1"),
        eventSeq = 1,
        emittedAt = "2026-06-24T00:00:00Z",
        idempotencyKey = "evt-1",
        delta = kotlinx.serialization.json.buildJsonObject {
            put("message_type", "stop_reason")
        },
    )

private suspend fun discoverStop(client: AppServerClient, transport: FakeAppServerTransport) {
    transport.answerStopInfo("""{"turn_authority_v1":true}""")
    client.appServerInfo(AppServerCommand.AppServerInfo("info"))
}

private fun FakeAppServerTransport.answerStopInfo(capabilities: String?) {
    onControlCommand = { command ->
        if (command is AppServerCommand.AppServerInfo && capabilities != null) {
            emitControl(AppServerInboundFrame.AppServerInfoResponse(
                command.requestId, true, capabilities = Json.parseToJsonElement(capabilities).jsonObject,
            ))
        }
    }
}

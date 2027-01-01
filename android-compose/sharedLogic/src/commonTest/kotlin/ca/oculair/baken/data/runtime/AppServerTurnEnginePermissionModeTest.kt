package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import kotlinx.coroutines.flow.first
import ca.oculair.baken.data.transport.appserver.AppServerPermissionMode
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.runtime.BackendId
import ca.oculair.baken.runtime.ConversationId
import ca.oculair.baken.runtime.RuntimeEventPayload
import ca.oculair.baken.runtime.RuntimeId
import ca.oculair.baken.runtime.RuntimeRunStatus
import ca.oculair.baken.runtime.TurnCommand
import ca.oculair.baken.runtime.TurnInput
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.Json

/**
 * letta-mobile-bzvro.13: the permission mode is read per approval (not snapshotted per turn), the
 * mode a runtime is in is reported, and a surfaced approval of any tool parks the turn without
 * letting it hang.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AppServerTurnEnginePermissionModeTest {
    private val frames = TurnEngineTestFrames(runtime)

    @Test
    fun newChatApproveAll() = runTest {
        assertEquals(0, requestsShownInANewChat(AppServerPermissionMode.Unrestricted), "approve-all asks nothing")
    }

    @Test
    fun newChatStandard() = runTest {
        assertEquals(3, requestsShownInANewChat(AppServerPermissionMode.Standard), "one request per waiting call")
    }

    /** Three Bash calls in a chat whose mode only the host knows. */
    private fun TestScope.requestsShownInANewChat(mode: AppServerPermissionMode): Int {
        val modes = PermissionModeRegistry(MutableStateFlow(AppServerPermissionMode.Unrestricted))
        val client = object : TurnEngineTestStreamClient() {
            override suspend fun adminRpc(command: ca.oculair.baken.data.transport.appserver.AppServerCommand.AdminRpc):
                AppServerInboundFrame.AdminRpcResponse {
                assertEquals(PermissionModeRpc.GET, command.method)
                return AppServerInboundFrame.AdminRpcResponse(command.requestId, true, PermissionModeRpc.result(mode))
            }
        }
        val engine = engine(client, AppServerTurnStackSpec().forIroh(modes).permissionModeProvider)
        collect(engine)
        assertEquals(mode, modes.confirmedMode(runtime))
        repeat(3) { index ->
            val frame = frames.approvalRequestMessage("Bash")
            client.emit(frame.copy(delta = Json.parseToJsonElement(frame.delta.toString().replace("tool-call-1", "call-$index"))))
            runCurrent()
        }
        return engine.pendingApprovalDetails.value.size
    }

    @Test
    fun lateApproveAllDoesNotPark() = runTest {
        val modes = PermissionModeRegistry(MutableStateFlow(AppServerPermissionMode.Unrestricted))
        val client = TurnEngineTestStreamClient()
        val engine = engine(client, AppServerTurnStackSpec().forIroh(modes).permissionModeProvider)
        collect(engine)
        client.emit(frames.approvalRequestMessage("Bash"))
        runCurrent()
        assertTrue(engine.pendingApprovalDetails.value.isEmpty())
        modes.observed(runtime, AppServerPermissionMode.Unrestricted)
        runCurrent()
        assertTrue(engine.pendingApprovalDetails.value.isEmpty())
        client.emit(bashRequest("perm-real", "call-real"))
        runCurrent()
        assertEquals(setOf("call-real"), engine.pendingApprovalDetails.value.keys)
    }

    @Test
    fun unknownWaitsForStandardButNotForControl() = runTest {
        val client = object : TurnEngineTestStreamClient() {
            override suspend fun runtimeStart(command: ca.oculair.baken.data.transport.appserver.AppServerCommand.RuntimeStart):
                AppServerInboundFrame.RuntimeStartResponse {
                assertEquals(null, command.mode)
                return super.runtimeStart(command)
            }
        }
        val modes = PermissionModeRegistry(MutableStateFlow(AppServerPermissionMode.Unrestricted))
        val stack = AppServerTurnStackSpec().forIroh(modes)
        val engine = engine(client, stack.permissionModeProvider)
        collect(engine)
        client.emit(frames.approvalRequestMessage("Bash"))
        runCurrent()
        assertTrue(engine.pendingApprovalDetails.value.isEmpty())
        client.emit(bashRequest("perm-real", "call-real"))
        runCurrent()
        assertEquals(setOf("call-real"), engine.pendingApprovalDetails.value.keys)
        modes.observed(runtime, AppServerPermissionMode.Standard)
        runCurrent()
        assertEquals(setOf("call-real", "tool-call-1"), engine.pendingApprovalDetails.value.keys)
    }

    @Test
    fun irohStandardBeforeStartAndOnReplayKeepsOneOpenRequest() = runTest {
        val modes = PermissionModeRegistry(MutableStateFlow(AppServerPermissionMode.Unrestricted))
        modes.observed(runtime, AppServerPermissionMode.Standard)
        val stack = AppServerTurnStackSpec().forIroh(modes)
        val client = TurnEngineTestStreamClient()
        val engine = engine(client, stack.permissionModeProvider)
        collect(engine)
        repeat(2) {
            client.emit(frames.approvalRequestMessage("Bash"))
            runCurrent()
            assertEquals(setOf("tool-call-1"), engine.pendingApprovalDetails.value.keys)
        }
    }

    @Test
    fun irohApproveAllThenStandardDuringTurn() = runTest {
        val modes = PermissionModeRegistry(MutableStateFlow(AppServerPermissionMode.Standard))
        modes.observed(runtime, AppServerPermissionMode.Unrestricted)
        val stack = AppServerTurnStackSpec().forIroh(modes)
        val client = TurnEngineTestStreamClient()
        val engine = engine(client, stack.permissionModeProvider)
        collect(engine)
        client.emit(frames.approvalRequestMessage("Bash"))
        runCurrent()
        assertTrue(engine.pendingApprovalDetails.value.isEmpty())
        modes.observed(runtime, AppServerPermissionMode.Standard)
        client.emit(frames.approvalRequestMessage("Bash"))
        runCurrent()
        assertTrue("tool-call-1" in engine.pendingApprovalDetails.value)
    }

    @Test
    fun aModeTightenedMidTurnStopsAutoApprovingTheNextApproval() = runTest {
        val client = TurnEngineTestStreamClient()
        var mode = AppServerPermissionMode.Unrestricted
        val engine = engine(client, modeProvider = { mode })
        val payloads = collect(engine)

        client.emit(bashRequest("perm-a", "call-a"))
        runCurrent()
        assertEquals(0, payloads.value.count { it is RuntimeEventPayload.ApprovalRequested }, "Unrestricted auto-approves")

        mode = AppServerPermissionMode.Strict // changed from the chip while the turn runs
        client.emit(bashRequest("perm-b", "call-b"))
        runCurrent()

        val surfaced = payloads.value.filterIsInstance<RuntimeEventPayload.ApprovalRequested>().single()
        assertEquals("call-b", surfaced.request.callId.value, "the stricter mode governs the very next approval")
        assertTrue("call-b" in engine.pendingApprovalDetails.value)
    }

    @Test
    fun theModeARuntimeIsInIsReportedWhenItStartsAndWhenTheServerSaysSo() = runTest {
        val client = TurnEngineTestStreamClient()
        val reported = mutableListOf<Pair<AppServerRuntimeScope, AppServerPermissionMode>>()
        val engine = engine(
            client,
            modeProvider = { AppServerPermissionMode.Strict },
            onInForce = { scope, mode -> reported += scope to mode; null },
        )
        collect(engine)
        assertEquals(listOf(runtime to AppServerPermissionMode.Strict), reported, "runtime_start carried Strict")

        client.emit(DeviceStatusFixture.inMode(AppServerPermissionMode.Unrestricted).frame(runtime))
        runCurrent()

        assertEquals(runtime to AppServerPermissionMode.Unrestricted, reported.last(), "the device status is the server's word")
    }

    @Test
    fun aParkedBashApprovalPausesTheWatchdogAndAnAbortReleasesIt() = runTest {
        val client = object : TurnEngineTestStreamClient() {
            override suspend fun abort(command: ca.oculair.baken.data.transport.appserver.AppServerCommand.AbortMessage) =
                AppServerInboundFrame.AbortMessageResponse(
                    requestId = command.requestId ?: "",
                    runtime = command.runtime,
                    success = true,
                    aborted = true,
                )
        }
        val engine = engine(client, modeProvider = { AppServerPermissionMode.Standard }, idleMs = 300)
        val payloads = collect(engine)
        client.emit(bashRequest("perm-a", "call-a"))
        runCurrent()
        assertTrue("call-a" in engine.pendingApprovalDetails.value, "a Bash approval is parked on the person")

        advanceTimeBy(300L * 4)
        runCurrent()
        assertFalse(payloads.value.any { it.failedLifecycle() }, "the watchdog stays paused for the parked approval")

        // The abort is confirmed: nobody can answer the approval any more, so it no longer holds the turn.
        engine.abort(runtime, runId = null)
        assertEquals(emptyMap(), engine.pendingApprovalDetails.value)
        advanceTimeBy(300L * 2)
        runCurrent()
        assertTrue(payloads.value.any { it.failedLifecycle() }, "an aborted turn cannot stay parked forever")
    }

    @Test
    fun aStreamedOnlyApprovalOfAnyToolGetsAGateAndACard() = runTest {
        val client = TurnEngineTestStreamClient()
        val engine = engine(client, modeProvider = { AppServerPermissionMode.Standard })
        collect(engine)

        client.emit(frames.approvalRequestMessage("Bash"))
        runCurrent()

        val parked = engine.pendingApprovalDetails.value.getValue("tool-call-1")
        assertEquals("Bash", parked.toolName)
        assertEquals(parked.approvalId, engine.userInputApprovalId("tool-call-1"), "answerable against the streamed request id")

        client.emit(frames.streamDelta("tool_return_message").let { toolReturn(it) })
        runCurrent()
        assertEquals(emptyMap(), engine.pendingApprovalDetails.value, "the tool returning resolves it")
    }

    @Test
    fun aControlRequestKeepsItsRealIdWhenTheStreamedMessageForTheSameCallFollows() = runTest {
        val client = TurnEngineTestStreamClient()
        val engine = engine(client, modeProvider = { AppServerPermissionMode.Standard })
        collect(engine)

        client.emit(bashRequest("perm-real", "tool-call-1"))
        runCurrent()
        client.emit(frames.approvalRequestMessage("Bash"))
        runCurrent()

        assertEquals("perm-real", engine.userInputApprovalId("tool-call-1"))
        assertEquals("perm-real", engine.pendingApprovalDetails.value.getValue("tool-call-1").approvalId)
    }

    @Test
    fun aChoiceMadeWhileRuntimeStartIsInFlightIsSentOnceItReturns() = runTest {
        val startGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val changes = mutableListOf<AppServerPermissionMode?>()
        val client = object : TurnEngineTestStreamClient() {
            override suspend fun runtimeStart(command: ca.oculair.baken.data.transport.appserver.AppServerCommand.RuntimeStart):
                AppServerInboundFrame.RuntimeStartResponse {
                startGate.await()
                return super.runtimeStart(command)
            }

            override suspend fun changeDeviceState(command: ca.oculair.baken.data.transport.appserver.AppServerCommand.ChangeDeviceState) {
                changes += command.payload.mode
                command.payload.mode?.let { emit(DeviceStatusFixture.inMode(it).frame(runtime)) }
            }
        }
        val modes = PermissionModeSettings(ca.oculair.baken.data.chat.runtime.MapSettingsStore()).modes
        val engine = AppServerTurnEngine(
            client = client,
            permissionModeProvider = { modes.modeFor(AppServerRuntimeScope(it.agentId.value, it.conversationId.value)) },
            onPermissionModeInForce = { scope, mode -> modes.observed(scope, mode) },
            turnIdleTimeoutMs = 600_000,
            nowMs = { testScheduler.currentTime },
        )
        collect(engine) // runtime_start is now waiting on the gate, carrying Unrestricted

        // The person picks Strict while it is in flight: no runtime yet, so nothing is sent.
        modes.change(runtime, AppServerPermissionMode.Strict) { engine.setPermissionMode(runtime, it) }
        assertEquals(emptyList(), changes)

        startGate.complete(Unit)
        runCurrent()

        assertEquals(listOf<AppServerPermissionMode?>(AppServerPermissionMode.Strict), changes, "sent as a change on the started runtime")
        assertEquals(PermissionModeState(AppServerPermissionMode.Strict), modes.observe(runtime).first())
    }

    @Test
    fun aStreamedOnlyApprovalIsGatedUnderStandardButNotUnderAcceptEdits() = runTest {
        val accept = TurnEngineTestStreamClient()
        val acceptEngine = engine(accept, modeProvider = { AppServerPermissionMode.AcceptEdits })
        collect(acceptEngine)
        accept.emit(frames.approvalRequestMessage("Edit"))
        runCurrent()
        assertEquals(emptyMap(), acceptEngine.pendingApprovalDetails.value, "the server decides edits itself there")

        val standard = TurnEngineTestStreamClient()
        val standardEngine = engine(standard, modeProvider = { AppServerPermissionMode.Standard })
        collect(standardEngine)
        standard.emit(frames.approvalRequestMessage("Edit"))
        runCurrent()
        assertTrue("tool-call-1" in standardEngine.pendingApprovalDetails.value)
    }

    @Test
    fun aStreamedApprovalReplayedAfterTheToolReturnedIsNotParkedAgain() = runTest {
        val client = TurnEngineTestStreamClient()
        val engine = engine(client, modeProvider = { AppServerPermissionMode.Standard })
        collect(engine)
        client.emit(frames.approvalRequestMessage("Bash"))
        runCurrent()
        client.emit(frames.streamDelta("tool_return_message").let { toolReturn(it) })
        runCurrent()
        assertEquals(emptyMap(), engine.pendingApprovalDetails.value)

        client.emit(frames.approvalRequestMessage("Bash")) // resync / replay of the old message
        runCurrent()

        assertEquals(emptyMap(), engine.pendingApprovalDetails.value, "finished calls do not pause the watchdog")
        assertFalse(engine.pendingApprovalDetails.value.isNotEmpty())
    }

    private fun toolReturn(base: AppServerInboundFrame.StreamDelta) = base.copy(
        delta = buildJsonObject {
            put("message_type", "tool_return_message")
            put("run_id", "run-1")
            put("tool_call_id", "tool-call-1")
        },
    )

    private fun RuntimeEventPayload.failedLifecycle() =
        this is RuntimeEventPayload.RunLifecycleChanged && status == RuntimeRunStatus.Failed

    private fun bashRequest(requestId: String, callId: String) = AppServerInboundFrame.ControlRequest(
        requestId = requestId,
        request = buildJsonObject {
            put("subtype", "can_use_tool")
            put("tool_name", "Bash")
            put("tool_call_id", callId)
            put("input", buildJsonObject { put("command", "ls") })
        },
        agentId = runtime.agentId,
        conversationId = runtime.conversationId,
    )

    private fun TestScope.engine(
        client: TurnEngineTestStreamClient,
        modeProvider: (TurnCommand) -> AppServerPermissionMode?,
        idleMs: Long = 600_000,
        onInForce: (AppServerRuntimeScope, AppServerPermissionMode) -> AppServerPermissionMode? = { _, _ -> null },
    ) = AppServerTurnEngine(
        client = client,
        permissionModeProvider = modeProvider,
        onPermissionModeInForce = onInForce,
        turnIdleTimeoutMs = idleMs,
        nowMs = { testScheduler.currentTime },
    )

    /** Starts [engine]'s turn and returns everything it emits, once the runtime is started. */
    private fun TestScope.collect(engine: AppServerTurnEngine): MutableStateFlow<List<RuntimeEventPayload>> {
        val payloads = MutableStateFlow<List<RuntimeEventPayload>>(emptyList())
        backgroundScope.launch { engine.runTurn(command).collect { draft -> payloads.update { it + draft.payload } } }
        runCurrent()
        return payloads
    }

    private companion object {
        val runtime = AppServerRuntimeScope("agent-1", "conv-1")
        val command = TurnCommand(
            backendId = BackendId("backend-1"),
            runtimeId = RuntimeId("runtime-1"),
            agentId = AgentId("agent-1"),
            conversationId = ConversationId("conv-1"),
            input = TurnInput.UserMessage(localMessageId = "local-1", text = "hello"),
        )
    }
}

package ca.oculair.baken.data.transport.appserver

import ca.oculair.baken.data.media.OriginalImage
import ca.oculair.baken.data.timeline.TimelineRemotePageRequest
import ca.oculair.baken.data.timeline.TimelineRemotePageResult
import ca.oculair.baken.data.timeline.TimelineContinuation
import ca.oculair.baken.data.timeline.TimelineMessageId
import ca.oculair.baken.data.timeline.TimelineRequestId
import ca.oculair.baken.data.timeline.TimelineSelectionGeneration
import ca.oculair.baken.data.timeline.TimelineRemoteOrder
import ca.oculair.baken.data.timeline.TimelinePageBudget
import ca.oculair.baken.data.timeline.snapshot.TimelineScope
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.AssistantMessage
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.ErrorMessage
import ca.oculair.baken.data.model.MessageCreateRequest
import ca.oculair.baken.data.timeline.TimelineStreamFrame
import ca.oculair.baken.data.timeline.TimelineTransportHttpException
import ca.oculair.baken.runtime.BackendId
import ca.oculair.baken.runtime.RuntimeEventDraft
import ca.oculair.baken.runtime.RuntimeEventPayload
import ca.oculair.baken.runtime.RuntimeEventSource
import ca.oculair.baken.runtime.RuntimeId
import ca.oculair.baken.runtime.RuntimeRunStatus
import ca.oculair.baken.runtime.TurnCommand
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import ca.oculair.baken.data.timeline.signals.TimelineTurnSignal
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** letta-mobile-o4ygk.4.5: the App Server timeline transport the web's chat page runs on. */
@OptIn(ExperimentalCoroutinesApi::class)
class AppServerTimelineTransportTest {
    @Test
    fun listsMessagesOverAdminRpcWithTheConversationsCursors() = runTest {
        val calls = mutableListOf<Pair<AppServerAdminMethod, JsonObject>>()
        val transport = transport(admin = { method, params ->
            calls += method to params
            Json.parseToJsonElement("""{"messages":[$ASSISTANT_ROW]}""")
        })

        val messages = transport.listConversationMessages(ConversationId("conv-1"), limit = 20, after = null, order = "asc")
        val older = transport.listConversationMessagesBefore(ConversationId("conv-1"), limit = 10, before = "msg-9", order = "desc")

        assertEquals("hello", (messages.single() as AssistantMessage).content)
        assertEquals(1, older?.size)
        assertEquals("desc", calls.last().second["order"]?.jsonPrimitive?.content)
        val (method, params) = calls.first()
        assertEquals("message.list", method.value)
        assertEquals("conv-1", params["conversation_id"]?.jsonPrimitive?.content)
        assertEquals("20", params["limit"]?.jsonPrimitive?.content)
        assertEquals("asc", params["order"]?.jsonPrimitive?.content)
        assertEquals("msg-9", calls.last().second["before"]?.jsonPrimitive?.content)
    }

    @Test
    fun aBareArrayAnswerDecodesToo() = runTest {
        val transport = transport(admin = { _, _ -> Json.parseToJsonElement("[$ASSISTANT_ROW]") })

        assertEquals(1, transport.listConversationMessages(ConversationId("conv-1")).size)
    }

    @Test
    fun aFailedListIsATransportFailure() = runTest {
        val transport = transport(admin = { _, _ -> error("message.list timed out") })

        assertFailsWith<TimelineTransportHttpException> { transport.listConversationMessages(ConversationId("conv-1")) }
    }

    @Test
    fun theStreamCarriesThisConversationsFramesOnly() = runTest {
        val events = MutableSharedFlow<AppServerReceivedFrame>()
        val transport = transport(events = events)
        val received = mutableListOf<TimelineStreamFrame>()
        val collector = launch(UnconfinedTestDispatcher(testScheduler)) {
            transport.streamConversation(ConversationId("conv-1")).collect { received += it }
        }
        runCurrent()

        events.emit(streamDelta(ConversationId("conv-other")))
        events.emit(streamDelta(ConversationId("conv-1")))
        runCurrent()
        collector.cancel()

        val message = assertIs<TimelineStreamFrame.Message>(received.single()).message
        assertEquals("hello", (message as AssistantMessage).content)
    }

    @Test
    fun aSendMapsTheTurnsReplyToMessages() = runTest {
        val transport = transport(turns = { command ->
            val frame = RuntimeEventPayload.RemoteStreamFrame(
                frameId = "frame-1", messageType = "assistant_message", body = ASSISTANT_DELTA,
            )
            flowOf(draft(command, frame))
        })

        val messages = transport.sendConversationMessage(ConversationId("conv-1"), MessageCreateRequest(input = "hi")).toList()

        assertTrue(messages.any { it is AssistantMessage && it.content == "hello" })
    }

    @Test
    fun aFailedTurnShowsItsNoticeAndFailsTheSend() = runTest {
        val transport = transport(turns = { command ->
            flowOf(draft(command, RuntimeEventPayload.RunLifecycleChanged(RuntimeRunStatus.Failed, reason = "model unavailable")))
        })
        val emitted = mutableListOf<ca.oculair.baken.data.model.LettaMessage>()

        assertFailsWith<TimelineTransportHttpException> {
            transport.sendConversationMessage(ConversationId("conv-1"), MessageCreateRequest(input = "hi")).collect { emitted += it }
        }
        assertIs<ErrorMessage>(emitted.single())
    }

    @Test
    fun passiveViewerDoesNotProjectChildToolStepsIntoParentTimeline() = runTest {
        val events = MutableSharedFlow<AppServerReceivedFrame>()
        val transport = transport(events = events)
        val received = mutableListOf<TimelineStreamFrame>()
        val collector = launch(UnconfinedTestDispatcher(testScheduler)) {
            transport.streamConversation(ConversationId("conv-1")).collect { received += it }
        }
        runCurrent()
        events.emit(AppServerProtocol.decodeFrame(
            """{"type":"stream_delta","runtime":{"agent_id":"agent-1","conversation_id":"conv-1"},""" +
                """"subagent_id":"child-1","event_seq":1,"emitted_at":"2026-10-02T00:00:00Z",""" +
                """"idempotency_key":"child-tool","delta":{"message_type":"tool_call_message","id":"child-step",""" +
                """"tool_call":{"tool_call_id":"child-call","name":"Read","arguments":"{}"}}}""",
            AppServerChannel.Stream,
        ))
        runCurrent()
        assertTrue(received.isEmpty(), "child tool steps must never become parent rows on a passive viewer")
        events.emit(streamDelta(ConversationId("conv-1")))
        assertEquals(1, received.size, "the parent's own stream must remain visible")
        collector.cancel()
    }

    @Test
    fun foreignTurnRetainsTerminalAndIdentityAcrossDeltas() = runTest {
        val events = MutableSharedFlow<AppServerReceivedFrame>()
        val transport = transport(events = events)
        val received = mutableListOf<TimelineTurnSignal<*>>()
        val collector = launch(UnconfinedTestDispatcher(testScheduler)) {
            transport.turnSignals(ConversationId("conv-1")).collect { received += it }
        }
        runCurrent()
        val delta = streamDelta(ConversationId("conv-1"))
        val raw = delta.raw.toMutableMap()
        raw["run_id"] = kotlinx.serialization.json.JsonPrimitive("foreign")
        events.emit(delta.copy(raw = kotlinx.serialization.json.JsonObject(raw)))
        raw["run_id"] = kotlinx.serialization.json.JsonPrimitive("second-run")
        events.emit(delta.copy(raw = kotlinx.serialization.json.JsonObject(raw)))
        val frame = delta.frame as AppServerInboundFrame.StreamDelta
        events.emit(delta.copy(frame = AppServerInboundFrame.TurnFinished(
            frame.runtime, 2, frame.emittedAt, "end", stopReason = "end_turn", runId = "second-run",
        )))
        events.emit(delta.copy(raw = kotlinx.serialization.json.JsonObject(raw)))
        runCurrent()
        collector.cancel()
        assertEquals(TimelineTurnSignal.Started("foreign"), received.first())
        assertEquals(1, received.filterIsInstance<TimelineTurnSignal.Started>().size)
        assertEquals(TimelineTurnSignal.Finished("foreign", true), received.last())
    }

    @Test fun shortHostPagePreservesCursor() = runTest {
        val host = transport(admin = { _, _ ->
            Json.parseToJsonElement("""{"messages":[$ASSISTANT_ROW],"has_more":true,"next_before":"host-edge"}""")
        })
        val page = host.listConversationMessagePage(window()) as TimelineRemotePageResult.Page
        assertEquals(TimelineContinuation.Before(TimelineMessageId("host-edge")), page.nextContinuation)
        assertEquals(true, page.hasMore)
    }

    /** Without this the viewer shows every picture as a preview whose original is unavailable. */
    @Test fun originalImageIsReadFromItsMessage() = runTest {
        val asked = mutableListOf<Pair<String, JsonObject>>()
        val host = transport(admin = { method, params ->
            asked += method.value to params
            Json.parseToJsonElement("""{"type":"image","source":{"type":"base64","media_type":"image/png","data":"AAAA"}}""")
        })
        val picture = host.originalImage("conv-1", OriginalImage("message-7", 2, 3))
        assertEquals("message.get", asked.single().first)
        assertEquals(listOf("conv-1", "message-7", "2"),
            listOf("conversation_id", "message_id", "part_index").map { asked.single().second.getValue(it).jsonPrimitive.content })
        assertEquals("image/png", picture?.mediaType)
        assertEquals(null, host.originalImage("conv-1", OriginalImage("message-7", 2, 999)), "another picture is not shown for it")
    }

    @Test fun oversizedTailRetriesHalfWindow() = runTest {
        val sizes = mutableListOf<Int>()
        val host = transport(admin = { _, params ->
            val limit = params.getValue("limit").jsonPrimitive.content.toInt()
            sizes += limit
            val content = if (limit == 250) "x".repeat(2048) else "ok"
            Json.parseToJsonElement("[$ASSISTANT_ROW]".replace("hello", content))
        })
        host.listConversationMessagePage(window().copy(budget = TimelinePageBudget(250, 1024)))
        assertEquals(listOf(250, 125), sizes)
    }

    @Test fun equalTimestampPromptsKeepHostOrderAcrossReload() = runTest {
        val date = "2026-12-31T23:27:37.720Z"
        val rows = Json.parseToJsonElement(
            """[{"id":"a","date":"$date","message_type":"user_message","content":"gamma","otid":"z"},""" +
                """{"id":"z","date":"$date","message_type":"user_message","content":"beta","otid":"a"}]""",
        )
        val host = transport(admin = { _, _ -> rows })
        val coordinator = ca.oculair.baken.data.timeline.memory.memoryTimelineCoordinator(host)
        val owner = coordinator.acquire(window().scope)
        repeat(2) {
            coordinator.reconcileRecent(owner)
            coordinator.pendingStorage.read(window().scope) {
                val keys = metadata(ca.oculair.baken.data.timeline.TimelineReadPosition.Tail, 2).rows
                assertEquals(listOf("z", "a"), keys.map { it.key.identity.value })
            }
        }
        coordinator.revoke()
    }

    @Test fun viewerSnapshotRecreatesPausedQueueUntilHostClearsIt() = runTest {
        val events = MutableSharedFlow<AppServerReceivedFrame>()
        val transport = transport(events = events)
        val collector = launch(UnconfinedTestDispatcher(testScheduler)) {
            transport.turnSignals(ConversationId("conv-1")).collect { }
        }
        runCurrent()
        val sample = streamDelta(ConversationId("conv-1"))
        val frame = sample.frame as AppServerInboundFrame.StreamDelta
        val item = Json.parseToJsonElement("""{"id":"q-2","client_message_id":"beta","paused":true}""")
        val snapshot = AppServerInboundFrame.UpdateQueue(
            frame.runtime, 2, frame.emittedAt, "snapshot", listOf(item as kotlinx.serialization.json.JsonObject),
        )
        val raw = Json.parseToJsonElement("""{"viewer_snapshot":true}""") as kotlinx.serialization.json.JsonObject
        events.emit(sample.copy(frame = snapshot, raw = raw))
        runCurrent()
        assertEquals("beta", transport.replayed.value.getValue("conv-1").single().clientMessageId)
        events.emit(sample.copy(frame = snapshot.copy(queue = emptyList())))
        runCurrent()
        assertEquals(true, transport.replayed.value.isEmpty())
        collector.cancel()
    }

    private fun window() = TimelineRemotePageRequest(
        TimelineScope("host", "conv-1"), TimelineRequestId("first"), TimelineSelectionGeneration(1),
        TimelineRemoteOrder.NewestFirst, TimelineContinuation.Initial, TimelinePageBudget(250, 2L * 1024 * 1024),
    )

    private fun transport(
        admin: AppServerAdminCall = AppServerAdminCall { _, _ -> null },
        events: Flow<AppServerReceivedFrame> = MutableSharedFlow(),
        turns: (TurnCommand) -> Flow<RuntimeEventDraft> = { flowOf() },
    ) = AppServerTimelineTransport(
        AppServerTimelineConnection(
            turnEngine = { command -> turns(command) },
            events = events,
            isConnected = flowOf(true),
            admin = admin,
            agentIdFor = { AgentId("agent-1") },
            heartbeatInterval = 60.seconds,
        ),
    )

    private fun draft(command: TurnCommand, payload: RuntimeEventPayload) = RuntimeEventDraft(
        backendId = BackendId("test"),
        runtimeId = RuntimeId("test:conv-1"),
        agentId = command.agentId,
        conversationId = command.conversationId,
        source = RuntimeEventSource.RemoteLetta,
        payload = payload,
    )

    /** A `stream_delta` decoded the way the socket transport decodes it, raw frame included. */
    private fun streamDelta(conversation: ConversationId): AppServerReceivedFrame = AppServerProtocol.decodeFrame(
        """{"type":"stream_delta","runtime":{"agent_id":"agent-1","conversation_id":"${conversation.value}"},""" +
            """"event_seq":1,"emitted_at":"2026-10-02T00:00:00Z","idempotency_key":"frame-${conversation.value}",""" +
            """"delta":$ASSISTANT_DELTA}""",
        AppServerChannel.Stream,
    )

    private companion object {
        const val ASSISTANT_ROW = """{"message_type":"assistant_message","id":"msg-1","content":"hello","date":"2026-10-02T00:00:00Z"}"""
        const val ASSISTANT_DELTA =
            """{"message_type":"assistant_message","id":"msg-1","logical_message_id":"lm-msg-1","content":"hello"}"""
    }
}

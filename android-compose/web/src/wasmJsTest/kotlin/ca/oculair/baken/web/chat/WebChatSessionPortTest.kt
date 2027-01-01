package ca.oculair.baken.web.chat

import ca.oculair.baken.data.context.ContextWindowUsagePolicy
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.Conversation
import ca.oculair.baken.data.model.LlmModel
import ca.oculair.baken.data.transport.appserver.AppServerAdminMethod
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerInputPayload
import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import ca.oculair.baken.data.transport.appserver.AppServerTimelineConnection
import ca.oculair.baken.data.transport.appserver.AppServerTimelineTransport
import ca.oculair.baken.runtime.BackendId
import ca.oculair.baken.runtime.RuntimeEventDraft
import ca.oculair.baken.runtime.RuntimeEventPayload
import ca.oculair.baken.runtime.RuntimeEventSource
import ca.oculair.baken.runtime.RuntimeId
import ca.oculair.baken.runtime.TurnCommand
import ca.oculair.baken.ui.chat.render.ChatUiState
import ca.oculair.baken.ui.chat.render.ConversationState
import ca.oculair.baken.ui.chat.session.ChatApprovalAnswer
import ca.oculair.baken.ui.chat.session.ConversationModelBackend
import ca.oculair.baken.ui.chat.session.TimelineChatRunControls
import ca.oculair.baken.ui.chat.session.TimelineChatTarget
import ca.oculair.baken.ui.chat.session.TimelineChipSources
import ca.oculair.baken.ui.chat.session.TimelineModelSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * letta-mobile-o4ygk.4.5: the web's port against a fake App Server, the way desktop's port tests
 * drive DesktopChatSessionPort: the real App Server timeline transport, shared timeline loop and
 * presenter run; only the socket's answers are canned.
 */
class WebChatSessionPortTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val target = TimelineChatTarget(agentId = "agent-1", agentName = "Nora", conversationId = "conv-1")

    @AfterTest
    fun tearDown() = scope.cancel()

    @Test
    fun hydratesTheConversationIntoTheSharedPageState() = runTest {
        val server = FakeAppServer(history = HISTORY)
        val port = WebChatSessionPort(
            WebChatBinding(target, server.transport(), TimelineChatRunControls(), slashCommands = { null }), scope,
        )

        val state = awaitState(port) { it.conversationState is ConversationState.Ready && it.messages.size == 2 }

        assertEquals("Nora", state.agentName)
        assertEquals(listOf("hi", "hello there"), state.messages.map { it.content })
        port.close()
    }

    private fun openingBinding(start: () -> (() -> Unit)) = WebChatBinding(
        target, FakeAppServer(history = HISTORY).transport(), TimelineChatRunControls(),
        beginHistory = start, slashCommands = { null },
    )

    @Test
    fun unusedBindingDoesNotHoldReads() {
        var held = false
        openingBinding { held = true; { held = false } }
        assertTrue(!held)
    }

    @Test
    fun failedPortConstructionReleasesReads() {
        var held = false
        val binding = openingBinding { held = true; { held = false } }
        kotlin.test.assertFailsWith<IllegalStateException> {
            OpeningHistory.open(binding, scope) { check(held); error("failed construction") }
        }
        assertTrue(!held)
    }

    @Test
    fun cancelledPageWithoutHydrationReleasesReads() {
        var held = false
        val binding = openingBinding { held = true; { held = false } }
        scope.cancel()
        OpeningHistory.open(binding, scope) { Unit }
        assertTrue(!held)
    }

    @Test
    fun failedHistoryReleasesSecondaryReads() = runTest {
        val server = FakeAppServer(history = HISTORY, fail = true)
        val settled = kotlinx.coroutines.CompletableDeferred<Unit>()
        val binding = WebChatBinding(
            target, server.transport(), TimelineChatRunControls(),
            beginHistory = { { settled.complete(Unit) } }, slashCommands = { null },
        )
        val port = WebChatSessionPort(binding, scope)
        withContext(Dispatchers.Default) { withTimeout(TIMEOUT_MS) { settled.await() } }
        val state = awaitState(port) { it.conversationState is ConversationState.Error }
        assertTrue(state.messages.isEmpty())
        port.close()
    }

    @Test
    fun aSendRunsATurnAndItsStreamedReplyLands() = runTest {
        val server = FakeAppServer(history = EMPTY_HISTORY, reply = REPLY_DELTA)
        val port = WebChatSessionPort(
            WebChatBinding(target, server.transport(), TimelineChatRunControls(), slashCommands = { null }), scope,
        )
        awaitState(port) { it.conversationState is ConversationState.Ready }

        port.actions.updateComposerText("ping")
        port.actions.send()

        val state = awaitState(port) { ui -> ui.messages.any { it.content == "pong" } }
        assertTrue(state.messages.any { it.role == "user" && it.content == "ping" })
        assertEquals(1, server.turns.size)
        port.close()
    }

    @Test
    fun theTransportsControlsDecideWhatThePageOffers() = runTest {
        val answers = mutableListOf<ChatApprovalAnswer>()
        val transport = FakeAppServer(history = EMPTY_HISTORY).transport()
        val withControls = WebChatSessionPort(
            WebChatBinding(target, transport, TimelineChatRunControls(answerApproval = { answers += it }), slashCommands = { null }),
            scope,
        )
        val bare = WebChatSessionPort(WebChatBinding(target, transport, TimelineChatRunControls(), slashCommands = { null }), scope)

        assertTrue(withControls.capabilities.value.approvals)
        assertEquals(false, bare.capabilities.value.approvals)
        assertEquals(false, bare.capabilities.value.modelSwitch)
        withControls.close()
        bare.close()
    }

    @Test
    fun theSessionsChipsTurnOnTheModelChip() = runTest {
        val transport = FakeAppServer(history = EMPTY_HISTORY).transport()
        val chips = TimelineChipSources(
            models = TimelineModelSource(
                backend = ConversationModelBackend(
                    list = { listOf(LlmModel(id = "sol", name = "Sol", handle = "openai/sol")) },
                    setModel = { change -> Conversation(id = change.conversationId, agentId = AgentId("agent-1")) },
                ),
                conversation = { id -> Conversation(id = id, agentId = AgentId("agent-1"), model = "openai/sol") },
                agentModel = null,
            ),
            permissionModes = null,
        )
        val port = WebChatSessionPort(WebChatBinding(target, transport, TimelineChatRunControls(), chips, slashCommands = { null }), scope)

        val model = withContext(Dispatchers.Default) {
            withTimeout(TIMEOUT_MS) { port.composer.first { it.model?.currentHandle == "openai/sol" }.model }
        }

        assertEquals("Sol", model?.currentLabel)
        assertTrue(port.capabilities.value.modelSwitch)
        port.close()
    }

    @Test
    fun theShellsContextReadingIsTheComposersMeter() = runTest {
        val transport = FakeAppServer(history = EMPTY_HISTORY).transport()
        val port = WebChatSessionPort(WebChatBinding(target, transport, TimelineChatRunControls(), slashCommands = { null }), scope)
        val reading = ContextWindowUsagePolicy.readTotal(contextTokens = 50_000, windowTokens = 200_000)

        port.updateContextUsage(reading)

        val shown = withContext(Dispatchers.Default) {
            withTimeout(TIMEOUT_MS) { port.composer.first { it.contextUsage != null }.contextUsage }
        }
        assertEquals(50_000, shown?.usage?.usedTokens)
        assertEquals(200_000, shown?.usage?.maxTokens)
        port.close()
    }

    private suspend fun awaitState(port: WebChatSessionPort, predicate: (ChatUiState) -> Boolean) =
        withContext(Dispatchers.Default) { withTimeout(TIMEOUT_MS) { port.uiState.first(predicate) } }

    private companion object {
        const val TIMEOUT_MS = 10_000L
        val EMPTY_HISTORY: JsonElement = JsonArray(emptyList())
        val HISTORY: JsonElement = Json.parseToJsonElement(
            """[{"message_type":"user_message","id":"m-1","date":"2026-10-02T09:00:00Z","content":"hi"},""" +
                """{"message_type":"assistant_message","id":"m-2","date":"2026-10-02T09:00:01Z","content":"hello there"}]""",
        )
        const val REPLY_DELTA = """{"message_type":"assistant_message","id":"m-9",""" +
            """"logical_message_id":"lm-9","text_seq":1,"content":"pong"}"""
    }
}

/**
 * A canned App Server: `message.list` answers [history] (then the sent turn too, as the server
 * would), and a turn streams [reply] as one assistant frame.
 */
private class FakeAppServer(
    private val history: JsonElement,
    private val reply: String? = null,
    private val fail: Boolean = false,
    private val rejectInput: Boolean = false,
    private val release: CompletableDeferred<Unit>? = null,
) {
    val finished = CompletableDeferred<Throwable?>()
    val turns = mutableListOf<TurnCommand>()
    val commands = mutableListOf<String>()
    val followUps = mutableListOf<Pair<String, String>>()
    var refuse = false
    var loseAck = false

    private fun submit(input: AppServerCommand.Input): AppServerInboundFrame.InputAccepted {
        control("input")
        val message = (input.payload as AppServerInputPayload.CreateMessage).messages.single()
        followUps += checkNotNull(message.clientMessageId) to message.content.toString().trim('"')
        if (loseAck) error("connection lost")
        return AppServerInboundFrame.InputAccepted(checkNotNull(input.requestId), input.runtime, !refuse, "queued")
    }

    fun control(type: String) {
        check(type in setOf("auth", "runtime_start", "input", "admin_rpc", "sync", "abort_message", "remove_queue_item", "resume_queue")) {
            "Unknown command type: $type"
        }
        commands += type
    }

    fun transport() = AppServerTimelineTransport(
        AppServerTimelineConnection(
            turnEngine = { command ->
                runTurn(command).onCompletion { if (it == null) release?.await() }.onCompletion { finished.complete(it) }
            },
            events = MutableSharedFlow<AppServerReceivedFrame>(),
            isConnected = flowOf(true),
            admin = { method, _ -> listing(method) },
            agentIdFor = { control("conversation_retrieve"); AgentId("agent-1") },
        ),
        { input -> submit(input) },
    )

    private fun listing(method: AppServerAdminMethod): JsonElement {
        control("admin_rpc")
        check(!fail) { "history unavailable" }
        check(method.value == "message.list") { "unexpected ${method.value}" }
        return if (turns.isEmpty()) history else Json.parseToJsonElement(
            """[{"message_type":"user_message","id":"u-1","date":"2026-10-02T09:01:00Z","content":"ping"},""" +
                """{"message_type":"assistant_message","id":"m-9","date":"2026-10-02T09:01:01Z","content":"pong"}]""",
        )
    }

    private fun runTurn(command: TurnCommand): Flow<RuntimeEventDraft> {
        control("input")
        if (rejectInput) error("Unknown command type: input")
        turns += command
        val frame = reply ?: return flowOf()
        return flowOf(
            RuntimeEventDraft(
                backendId = BackendId("test"),
                runtimeId = RuntimeId("test:conv-1"),
                agentId = command.agentId,
                conversationId = command.conversationId,
                source = RuntimeEventSource.RemoteLetta,
                payload = RuntimeEventPayload.RemoteStreamFrame(frameId = "f-1", messageType = "assistant_message", body = frame),
            ),
        )
    }
}

class WebWrapperControlsTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val target = TimelineChatTarget(agentId = "agent-1", agentName = "Nora", conversationId = "conv-1")

    @AfterTest
    fun tearDown() = scope.cancel()

    @Test
    fun wrapperAcceptsAttachmentWithoutConversationRetrieve() = runTest {
        val server = FakeAppServer(history = EMPTY_HISTORY, reply = REPLY_DELTA)
        val port = WebChatSessionPort(
            WebChatBinding(target, server.transport(), TimelineChatRunControls(), slashCommands = { null }), scope,
        )
        awaitState(port) { it.conversationState is ConversationState.Ready }
        port.actions.attachImage(ca.oculair.baken.data.model.MessageContentPart.Image("YWJj", "image/png"))
        port.actions.updateComposerText("ping")
        port.actions.send()
        awaitState(port) { ui -> ui.messages.any { it.content == "pong" } }
        assertEquals(1, server.commands.count { it == "input" })
        assertEquals("agent-1", server.turns.single().agentId?.value)
        val input = server.turns.single().input as ca.oculair.baken.runtime.TurnInput.UserMessage
        val parts = checkNotNull(input.contentPartsJson)
        assertTrue("image/png" in parts && "YWJj" in parts)
        port.close()
    }

    @Test
    fun followUpsReachHostBeforeFirstReplyEnds() = runTest {
        val release = CompletableDeferred<Unit>()
        val server = FakeAppServer(EMPTY_HISTORY, REPLY_DELTA, release = release)
        val port = streaming(server)
        for (text in listOf("beta", "gamma")) {
            port.actions.updateComposerText(text)
            port.actions.send()
            awaitState(port) { ui -> ui.messages.any { it.content == text } }
            withContext(Dispatchers.Default) { withTimeout(TIMEOUT_MS) { port.composer.first { it.text.isEmpty() } } }
        }
        val shown = awaitState(port) { server.followUps.size == 2 && it.messages.any { row -> row.content == "gamma" } }
        assertEquals(listOf("beta", "gamma"), server.followUps.map { it.second })
        assertEquals(2, server.followUps.map { it.first }.distinct().size)
        assertEquals(1, server.turns.size)
        assertEquals(1, shown.messages.count { it.content == "beta" })
        assertEquals(1, shown.messages.count { it.content == "gamma" })
        release.complete(Unit)
        port.close()
    }

    private suspend fun streaming(server: FakeAppServer): WebChatSessionPort {
        val port = WebChatSessionPort(
            WebChatBinding(target, server.transport(), TimelineChatRunControls(), slashCommands = { null }), scope,
        )
        awaitState(port) { it.conversationState is ConversationState.Ready }
        port.actions.updateComposerText("ping")
        port.actions.send()
        awaitState(port) { ui -> ui.messages.any { it.content == "pong" } }
        return port
    }

    @Test
    fun closingPageDoesNotAbortAcceptedTurn() = runTest {
        val release = CompletableDeferred<Unit>()
        val server = FakeAppServer(EMPTY_HISTORY, REPLY_DELTA, release = release)
        val page = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val binding = WebChatBinding(target, server.transport(), TimelineChatRunControls(), slashCommands = { null })
        val port = WebChatSessionPort(binding, page)
        awaitState(port) { it.conversationState is ConversationState.Ready }
        port.actions.updateComposerText("ping")
        port.actions.send()
        awaitState(port) { ui -> ui.messages.any { it.content == "pong" } }
        port.close()
        page.cancel()
        release.complete(Unit)
        withContext(Dispatchers.Default) { withTimeout(TIMEOUT_MS) { assertEquals(null, server.finished.await()) } }
        binding.coordinator.revoke()
    }

    @Test
    fun refusedFollowUpReturnsDraft() = runTest {
        val server = FakeAppServer(EMPTY_HISTORY, REPLY_DELTA, release = CompletableDeferred())
        val port = streaming(server)
        server.refuse = true
        port.actions.updateComposerText("beta")
        port.actions.send()
        awaitState(port) { it.error != null }
        withContext(Dispatchers.Default) { withTimeout(TIMEOUT_MS) { port.composer.first { it.text == "beta" } } }
        assertEquals("beta", server.followUps.single().second)
        port.close()
    }

    @Test
    fun lostAcknowledgementDefersRetryUntilEchoCheck() = runTest {
        val server = FakeAppServer(EMPTY_HISTORY, REPLY_DELTA, release = CompletableDeferred())
        val port = streaming(server)
        server.loseAck = true
        port.actions.updateComposerText("beta")
        port.actions.send()
        awaitState(port) { it.error != null }
        val key = server.followUps.single().first
        server.loseAck = false
        val presentation = checkNotNull(port.presentation.value)
        repeat(2) { assertEquals(false, presentation.retry(ca.oculair.baken.data.model.MessageId(key))) }
        assertEquals(listOf(key), server.followUps.map { it.first })
        val shown = awaitState(port) { ui -> ui.messages.any { it.content == "beta" } }
        assertEquals(1, shown.messages.count { it.content == "beta" })
        port.close()
    }

    @Test
    fun olderPageUsesWrapperAdminRpc() = runTest {
        val server = FakeAppServer(EMPTY_HISTORY)
        val binding = WebChatBinding(target, server.transport(), TimelineChatRunControls(), slashCommands = { null })
        val messages = binding.transport.listConversationMessagesBefore(
            ca.oculair.baken.data.model.ConversationId(target.conversationId), 64, "oldest", "desc",
        )
        assertEquals(0, messages?.size)
        assertEquals(listOf("admin_rpc"), server.commands)
    }

    @Test
    fun stopWithHostQueuedInputDoesNotResubmitOrResume() = runTest {
        val release = CompletableDeferred<Unit>()
        val server = FakeAppServer(EMPTY_HISTORY, REPLY_DELTA, release = release)
        val approved = CompletableDeferred<Unit>()
        val controls = TimelineChatRunControls(
            stopRun = { server.control("abort_message"); release.complete(Unit) },
            answerApproval = { server.control("admin_rpc"); approved.complete(Unit) },
        )
        val port = WebChatSessionPort(WebChatBinding(target, server.transport(), controls, slashCommands = { null }), scope)
        awaitState(port) { it.conversationState is ConversationState.Ready }
        port.actions.updateComposerText("ping")
        port.actions.send()
        awaitState(port) { ui -> ui.messages.any { it.content == "pong" } }
        port.actions.submitApproval(ChatApprovalAnswer("request", listOf("tool"), true, null))
        withContext(Dispatchers.Default) { withTimeout(TIMEOUT_MS) { approved.await() } }
        port.actions.updateComposerText("beta")
        port.actions.send()
        awaitState(port) { ui -> server.followUps.size == 1 && ui.messages.any { it.content == "beta" } }
        assertTrue(port.uiState.value.isStreaming, "host accepted beta but alpha is still streaming")
        port.actions.stopRun()
        withContext(Dispatchers.Default) { withTimeout(TIMEOUT_MS) { release.await() } }
        awaitState(port) { !it.isRunInFlight }
        assertEquals(listOf("beta"), server.followUps.map { it.second })
        assertEquals(1, server.turns.size)
        assertEquals(0, server.commands.count { it == "resume_queue" || it == "remove_queue_item" })
        assertEquals(1, server.commands.count { it == "abort_message" })
        port.close()
    }

    @Test
    fun refusedInputKeepsDraftAndShowsPlainRetryMessage() = runTest {
        val server = FakeAppServer(EMPTY_HISTORY, rejectInput = true)
        val port = WebChatSessionPort(
            WebChatBinding(target, server.transport(), TimelineChatRunControls(), slashCommands = { null }), scope,
        )
        awaitState(port) { it.conversationState is ConversationState.Ready }
        port.actions.updateComposerText("keep this")
        port.actions.send()
        val state = awaitState(port) { it.error != null }
        assertEquals("Your message was not sent. Try again.", state.error)
        withContext(Dispatchers.Default) { withTimeout(TIMEOUT_MS) { port.composer.first { it.text == "keep this" } } }
        port.close()
    }

    private suspend fun awaitState(port: WebChatSessionPort, predicate: (ChatUiState) -> Boolean) =
        withContext(Dispatchers.Default) { withTimeout(TIMEOUT_MS) { port.uiState.first(predicate) } }

    private companion object {
        const val TIMEOUT_MS = 10_000L
        val EMPTY_HISTORY: JsonElement = JsonArray(emptyList())
        const val REPLY_DELTA = """{"message_type":"assistant_message","id":"m-9",""" +
            """"logical_message_id":"lm-9","text_seq":1,"content":"pong"}"""
    }
}

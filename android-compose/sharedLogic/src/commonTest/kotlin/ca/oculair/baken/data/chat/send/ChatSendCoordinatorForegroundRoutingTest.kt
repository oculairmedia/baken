package ca.oculair.baken.data.chat.send

import ca.oculair.baken.data.model.AssistantMessage
import ca.oculair.baken.data.transport.WsTimelineEvent
import ca.oculair.baken.data.transport.api.ActiveTurnSteeringOutcome
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive

/** Foreground UI follows the current selection; timeline ownership follows the frame. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class ChatSendCoordinatorForegroundRoutingTest : ChatSendCoordinatorConversationFixture() {
    @Test fun retryDuringAcceptedFollowUp() = retryFollowUp(ActiveTurnSteeringOutcome.Accepted)
    @Test fun retryDuringUnknownFollowUp() = retryFollowUp(ActiveTurnSteeringOutcome.Unknown("lost"))
    @Test fun retryDuringRejectedFollowUp() = retryFollowUp(ActiveTurnSteeringOutcome.Rejected)
    @Test fun retryDuringCancelledFollowUp() = retryFollowUp(null)

    private fun retryFollowUp(outcome: ActiveTurnSteeringOutcome?) = runTest {
        val transport = FakeChannelTransport(mutableListOf(true), activeChatTurn = true)
        val chat = coordinator(RecordingTimelineWriter(), RecordingUiSink(), transport, backgroundScope) { CONV_A }
        chat.send("first").join()
        chat.handleEvent(WsTimelineEvent.TurnStarted("turn", AGENT_ID, CONV_A, "run"))
        transport.steeringStarted = CompletableDeferred()
        transport.steeringRelease = CompletableDeferred()
        transport.steeringOutcome = outcome
        var state = ca.oculair.baken.data.chat.runtime.ChatSessionState()
        val draft = ca.oculair.baken.data.chat.runtime.ChatComposerState("follow")
        val id = ca.oculair.baken.data.chat.runtime.SendId(state.draftKey, draft)
        state = id.reserve(state)
        val job = chat.sendTracked(draft.text, emptyList(), { state = id.handOver(state) }, { error("not queued") })
        job.invokeOnCompletion { state = id.settle(state) }
        runCurrent()
        assertTrue(transport.steeringStarted!!.isCompleted)
        chat.retireDrafts()
        if (outcome == null) job.cancel() else transport.steeringRelease!!.complete(Unit)
        job.join()
        assertTrue(state.inFlight.isEmpty() && state.parked.isEmpty())
        assertEquals(if (outcome == ActiveTurnSteeringOutcome.Rejected) "follow" else "", state.composer.text)
        assertEquals(1, transport.steered.size)
    }

    @Test fun acceptedAppendFailureIsReportedNotRestored() = runTest {
        val writer = RecordingTimelineWriter()
        writer.appendRelease = CompletableDeferred<Unit>().also { it.completeExceptionally(IllegalStateException("append")) }
        val ui = RecordingUiSink()
        val sender = coordinator(writer, ui, FakeChannelTransport(mutableListOf(true)), backgroundScope) { CONV_A }
        var visible = false
        sender.sendTracked("mine", emptyList(), { visible = true }, { error("returned") }).join()
        assertTrue(visible)
        assertTrue(ui.currentError()?.contains("accepted") == true)
    }

    @Test fun retireDuringDrainCannotReturnCapturedHead() = runTest {
        val writer = RecordingTimelineWriter()
        val transport = FakeChannelTransport(mutableListOf(true, false, true), activeChatTurn = true)
        val sender = coordinator(writer, RecordingUiSink(), transport, backgroundScope) { CONV_A }
        sender.send("first").join()
        sender.handleEvent(WsTimelineEvent.TurnStarted("turn-a", AGENT_ID, CONV_A, "run-a"))
        var dropped = false
        sender.sendTracked("second", emptyList(), {}, { dropped = true }).join()
        assertEquals(listOf("first", "second"), transport.sentTexts)
        assertTrue(sender.sendQueue.state.value.values.any { !it.isEmpty })
        writer.appendStarted = CompletableDeferred()
        writer.appendRelease = CompletableDeferred()
        transport.activeChatTurn = false
        val status = ca.oculair.baken.data.transport.BridgeTurnStatus.Completed
        backgroundScope.launch { sender.handleEvent(WsTimelineEvent.TurnDone("turn-a", "run-a", status)) }
        runCurrent()
        assertTrue(writer.appendStarted?.isCompleted == true)
        sender.retireDrafts()
        writer.appendRelease?.complete(Unit)
        runCurrent()
        assertEquals(listOf("first", "second", "second"), transport.sentTexts)
        assertFalse(dropped)
    }

    @Test fun replacingCoordinatorCallsDropOnceForQueuedInput() = runTest {
        val old = FakeChannelTransport(mutableListOf(true, false), activeChatTurn = true)
        val sender = coordinator(RecordingTimelineWriter(), RecordingUiSink(), old, backgroundScope) { CONV_A }
        sender.send("first").join()
        sender.handleEvent(WsTimelineEvent.TurnStarted("turn-a", AGENT_ID, CONV_A, "run-a"))
        var drops = 0
        sender.sendTracked("second", emptyList(), {}, { drops++ }).join()
        assertTrue(sender.sendQueue.state.value.values.any { !it.isEmpty })
        sender.retireDrafts()
        sender.retireDrafts()
        val replacement = FakeChannelTransport(mutableListOf(true, false))
        coordinator(RecordingTimelineWriter(), RecordingUiSink(), replacement, backgroundScope) { CONV_A }
        runCurrent()
        assertEquals(1, drops)
        assertEquals(listOf("first", "second"), old.sentTexts)
        assertTrue(replacement.sentTexts.isEmpty())
    }

    @Test fun queueDropsOnlyUndeliveredDrafts() {
        for (reason in listOf("refused", "retired", "removed", "dispatched")) {
            val queue = ChatSendQueue()
            val key = QueuedSendId("otid")
            val item = QueuedChatSend(key, QueueConversationId(CONV_A), "queued")
            var visible = false
            var dropped = 0
            queue.watch(key, { visible = true } to { dropped++; Unit })
            assertFalse(visible)
            queue.enqueue(item)
            assertTrue(visible)
            when (reason) {
                "refused" -> queue.refuse(key)
                "removed" -> { queue.remove(key); queue.forget(key) }
                "dispatched" -> queue.dispatched(key)
                else -> queue.retireDrafts()
            }
            queue.retireDrafts()
            assertEquals(if (reason == "refused" || reason == "retired") 1 else 0, dropped)
        }
    }

    @Test fun noBackendDoesNotAdmitInput() = runTest {
        configAvailable = false
        assertNotAdmitted()
    }

    @Test fun failedCreationDoesNotAdmitInput() = runTest {
        failCreate = true
        assertNotAdmitted(target = null)
    }

    @Test fun failedPreparationDoesNotAdmitInput() = runTest {
        prepareConversation = { error("not ready") }
        assertNotAdmitted()
    }

    @Test fun disconnectedTransportDoesNotAdmitInput() = runTest { assertNotAdmitted(offline = true) }

    private suspend fun kotlinx.coroutines.test.TestScope.assertNotAdmitted(target: String? = CONV_A, offline: Boolean = false) {
        val transport = FakeChannelTransport(mutableListOf(true))
        if (offline) transport.state.value = ca.oculair.baken.data.transport.ChannelTransportState.Disconnected(1000, "drop")
        val sender = coordinator(RecordingTimelineWriter(), RecordingUiSink(), transport, backgroundScope) { target }
        var visible = false
        sender.sendTracked("mine", emptyList(), { visible = true }, { error("never queued") }).join()
        assertFalse(visible)
        assertTrue(transport.sentTexts.isEmpty())
    }

    @Test
    fun observerDoesNotFollowSelectionChangedReentrantlyDuringAdoption() = runTest(UnconfinedTestDispatcher()) {
        val ui = RecordingUiSink()
        var visible: String? = CONV_A
        onSelection = { visible = CONV_B }
        val coordinator = coordinator(
            timeline = RecordingTimelineWriter(), ui = ui,
            transport = FakeChannelTransport(mutableListOf()), scope = backgroundScope,
        ) { visible }
        coordinator.handleEvent(WsTimelineEvent.TurnStarted("turn-a", AGENT_ID, CONV_A, "run-a"))
        assertEquals(listOf(CONV_A), selectedConversations)
        assertEquals(CONV_B, visible)
        assertTrue(observedConversations.isEmpty())
        assertFalse(ui.isStreaming())
    }

    @Test
    fun blankInitialSelectionReceivesPreparationFailureBeforeAdoption() = runTest(UnconfinedTestDispatcher()) {
        val ui = RecordingUiSink()
        val transport = FakeChannelTransport(mutableListOf())
        prepareConversation = { error("prepare failed") }
        val coordinator = coordinator(
            timeline = RecordingTimelineWriter(), ui = ui, transport = transport, scope = backgroundScope,
        ) { "" }
        coordinator.send("first message").join()
        assertEquals("Conversation is not ready: prepare failed", ui.currentError())
        assertTrue(selectedConversations.isEmpty())
        assertTrue(observedConversations.isEmpty())
        assertTrue(transport.sentConversationIds.isEmpty())
        assertEquals(0, composerClears)
    }

    @Test
    fun preparationFailureAfterSelectionSwitchStaysOffTheNewSelection() = runTest(UnconfinedTestDispatcher()) {
        val ui = RecordingUiSink(error = "B error")
        var visible: String? = CONV_A
        val transport = FakeChannelTransport(mutableListOf())
        prepareConversation = { visible = CONV_B; error("prepare failed") }
        val coordinator = coordinator(
            timeline = RecordingTimelineWriter(), ui = ui, transport = transport, scope = backgroundScope,
        ) { visible }
        coordinator.send("send A").join()
        assertEquals("B error", ui.currentError())
        assertTrue(selectedConversations.isEmpty())
        assertTrue(transport.sentConversationIds.isEmpty())
    }

    @Test
    fun backgroundDeltaIngestsWithoutLightingForegroundPresence() = runTest(UnconfinedTestDispatcher()) {
        val timeline = RecordingTimelineWriter()
        val ui = RecordingUiSink(error = "B error")
        val coordinator = coordinator(
            timeline = timeline, ui = ui, transport = FakeChannelTransport(mutableListOf()), scope = backgroundScope,
        ) { CONV_B }
        coordinator.handleEvent(
            WsTimelineEvent.MessageDelta(
                message = AssistantMessage(id = "msg-a", contentRaw = JsonPrimitive("A reply"), runId = "run-a"),
                conversationId = CONV_A,
                turnId = "turn-a",
            ),
        )
        assertEquals(listOf("msg-a"), timeline.ingestedMessages.map { it.id })
        assertEquals("B error", ui.currentError())
        assertFalse(ui.isStreaming())
    }

    @Test
    fun blankInitialSelectionAdoptsCreatedConversationBeforePublishingSend() = runTest(UnconfinedTestDispatcher()) {
        val ui = RecordingUiSink()
        val transport = FakeChannelTransport(mutableListOf())
        val coordinator = coordinator(
            timeline = RecordingTimelineWriter(),
            ui = ui,
            transport = transport,
            scope = backgroundScope,
        ) { selectedConversations.lastOrNull() ?: "" }
        coordinator.send("first message")
        assertEquals(listOf("conv-created"), selectedConversations)
        assertEquals(listOf("conv-created"), observedConversations)
        assertEquals(listOf("conv-created"), transport.sentConversationIds)
        assertEquals(1, composerClears)
        assertTrue(ui.isStreaming())
    }

    @Test
    fun backgroundUsageDoesNotReplaceForegroundCounters() = runTest(UnconfinedTestDispatcher()) {
        val ui = RecordingUiSink()
        var visible: String? = CONV_A
        val coordinator = coordinator(
            timeline = RecordingTimelineWriter(),
            ui = ui,
            transport = FakeChannelTransport(mutableListOf()),
            scope = backgroundScope,
        ) { visible }
        coordinator.handleEvent(WsTimelineEvent.TurnStarted("turn-a", AGENT_ID, CONV_A, "run-a"))
        visible = CONV_B
        coordinator.handleEvent(WsTimelineEvent.TurnStarted("turn-b", AGENT_ID, CONV_B, "run-b"))
        coordinator.handleEvent(WsTimelineEvent.UsageStatistics("turn-a", "run-a", 10, 5, 15, 0, 0))
        coordinator.handleEvent(WsTimelineEvent.UsageStatistics("turn-b", "run-b", 20, 8, 28, 0, 0))
        assertEquals(listOf(Triple(20, 8, 28)), ui.usages)
    }

    @Test
    fun backgroundCursorRepairSuccessDoesNotClearForegroundError() = runTest(UnconfinedTestDispatcher()) {
        val timeline = RecordingTimelineWriter()
        val ui = RecordingUiSink(error = "B error")
        val coordinator = coordinator(
            timeline = timeline,
            ui = ui,
            transport = FakeChannelTransport(mutableListOf()),
            scope = backgroundScope,
        ) { CONV_B }
        coordinator.handleEvent(cursorError(CONV_A))
        assertEquals(listOf(CONV_A), timeline.cursorRepairs)
        assertEquals("B error", ui.currentError())
    }

    @Test
    fun backgroundCursorRepairFailureDoesNotReplaceForegroundError() = runTest(UnconfinedTestDispatcher()) {
        val timeline = RecordingTimelineWriter().apply {
            cursorRepairFailure = IllegalStateException("A repair failed")
        }
        val ui = RecordingUiSink(error = "B error")
        val coordinator = coordinator(
            timeline = timeline,
            ui = ui,
            transport = FakeChannelTransport(mutableListOf()),
            scope = backgroundScope,
        ) { CONV_B }
        coordinator.handleEvent(cursorError(CONV_A))
        assertEquals(listOf(CONV_A), timeline.cursorRepairs)
        assertEquals("B error", ui.currentError())
    }

    @Test
    fun cursorRepairRechecksSelectionAfterItsSuspension() = runTest(UnconfinedTestDispatcher()) {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val timeline = RecordingTimelineWriter().apply {
            cursorRepairStarted = started
            cursorRepairRelease = release
            cursorRepairFailure = IllegalStateException("A repair failed")
        }
        val ui = RecordingUiSink()
        var visible: String? = CONV_A
        val coordinator = coordinator(
            timeline = timeline,
            ui = ui,
            transport = FakeChannelTransport(mutableListOf()),
            scope = backgroundScope,
        ) { visible }
        val repair = backgroundScope.launch { coordinator.handleEvent(cursorError(CONV_A)) }
        started.await()
        visible = CONV_B
        ui.onError("B error")
        release.complete(Unit)
        repair.join()
        assertEquals("B error", ui.currentError())
    }

    @Test
    fun noActiveConversationPreservesPermissiveCursorUiPolicy() = runTest(UnconfinedTestDispatcher()) {
        val ui = RecordingUiSink(error = "old error")
        val coordinator = coordinator(
            timeline = RecordingTimelineWriter(),
            ui = ui,
            transport = FakeChannelTransport(mutableListOf()),
            scope = backgroundScope,
        ) { null }
        coordinator.handleEvent(cursorError(CONV_A))
        assertNull(ui.currentError())
    }

    @Test
    fun backgroundTurnStartedCannotSelectAnotherConversationsScreen() = runTest(UnconfinedTestDispatcher()) {
        val ui = RecordingUiSink(error = "B error")
        val coordinator = coordinator(
            timeline = RecordingTimelineWriter(),
            ui = ui,
            transport = FakeChannelTransport(mutableListOf()),
            scope = backgroundScope,
        ) {
            selectedConversations.lastOrNull() ?: CONV_B
        }
        coordinator.handleEvent(WsTimelineEvent.TurnStarted("turn-a", AGENT_ID, CONV_A, "run-a"))
        assertTrue(selectedConversations.isEmpty())
        assertTrue(observedConversations.isEmpty())
        assertEquals("B error", ui.currentError())
        assertFalse(ui.isStreaming())
    }

    @Test
    fun acceptedSendDoesNotMutateNewSelectionAfterTimelineSuspends() = runTest(UnconfinedTestDispatcher()) {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val timeline = RecordingTimelineWriter().apply { appendStarted = started; appendRelease = release }
        val ui = RecordingUiSink()
        var visible: String? = CONV_A
        val transport = FakeChannelTransport(mutableListOf(true))
        val coordinator = coordinator(
            timeline = timeline,
            ui = ui,
            transport = transport,
            scope = backgroundScope,
        ) { visible }
        val send = coordinator.send("send A")
        started.await()
        visible = CONV_B
        ui.onError("B error")
        release.complete(Unit)
        send.join()
        assertEquals(listOf(CONV_A), transport.sentConversationIds)
        assertEquals(0, composerClears)
        assertEquals("B error", ui.currentError())
        assertFalse(ui.isStreaming())
    }

    @Test
    fun queuedSendRechecksSelectionAfterQueuePublication() = runTest(UnconfinedTestDispatcher()) {
        val ui = RecordingUiSink()
        var visible: String? = CONV_A
        val transport = FakeChannelTransport(mutableListOf(false), activeChatTurn = true)
        val coordinator = coordinator(
            timeline = RecordingTimelineWriter(),
            ui = ui,
            transport = transport,
            scope = CoroutineScope(backgroundScope.coroutineContext + StandardTestDispatcher(testScheduler)),
        ) { visible }
        val switched = backgroundScope.launch {
            coordinator.sendQueue.state.first { queues -> queues.values.any { !it.isEmpty } }
            visible = CONV_B
            ui.onError("B error")
        }
        val send = coordinator.send("queue A")
        runCurrent()
        send.join()
        switched.join()
        assertEquals(0, composerClears)
        assertEquals("B error", ui.currentError())
        assertFalse(ui.isStreaming())
    }

    @Test
    fun globalTransientDisconnectKeepsOnlyVisibleConversationsSendPresence() = runTest(UnconfinedTestDispatcher()) {
        val ui = RecordingUiSink()
        var visible: String? = CONV_A
        val coordinator = coordinator(
            timeline = RecordingTimelineWriter(),
            ui = ui,
            transport = FakeChannelTransport(mutableListOf(true)),
            scope = backgroundScope,
        ) { visible }
        coordinator.send("send A").join()
        visible = CONV_B
        ui.onTurnFinished("B error")
        coordinator.handleEvent(WsTimelineEvent.Disconnected(1006, "retrying", willReconnect = true))
        assertNull(ui.currentError(), "the transport-wide transient callback still clears the visible error")
        assertFalse(ui.isStreaming(), "A's send must not become B's presence")
    }

    @Test
    fun terminalDisconnectRemainsGlobalWhenOnlyBackgroundWorkIsTracked() = runTest(UnconfinedTestDispatcher()) {
        val ui = RecordingUiSink()
        var visible: String? = CONV_A
        val coordinator = coordinator(
            timeline = RecordingTimelineWriter(),
            ui = ui,
            transport = FakeChannelTransport(mutableListOf(true)),
            scope = backgroundScope,
        ) { visible }
        coordinator.send("send A").join()
        visible = CONV_B
        coordinator.handleEvent(WsTimelineEvent.Disconnected(1006, "transport lost"))
        assertEquals("transport lost", ui.currentError())
        assertFalse(ui.isStreaming())
    }

    @Test
    fun turnStartedStillAdoptsWhenNoConversationIsSelected() = runTest(UnconfinedTestDispatcher()) {
        val ui = RecordingUiSink()
        val coordinator = coordinator(
            timeline = RecordingTimelineWriter(),
            ui = ui,
            transport = FakeChannelTransport(mutableListOf()),
            scope = backgroundScope,
        ) { selectedConversations.lastOrNull() }
        coordinator.handleEvent(WsTimelineEvent.TurnStarted("turn-a", AGENT_ID, CONV_A, "run-a"))
        assertEquals(listOf(CONV_A), selectedConversations)
        assertEquals(listOf(CONV_A), observedConversations)
        assertTrue(ui.isStreaming())
    }

    @Test
    fun anotherAgentsTurnStartedDoesNotSelectOrMutateThisChat() = runTest(UnconfinedTestDispatcher()) {
        val ui = RecordingUiSink(error = "B error")
        val coordinator = coordinator(
            timeline = RecordingTimelineWriter(),
            ui = ui,
            transport = FakeChannelTransport(mutableListOf()),
            scope = backgroundScope,
        ) { CONV_B }
        coordinator.handleEvent(WsTimelineEvent.TurnStarted("child-turn", "child-agent", CONV_A, "child-run"))
        assertTrue(selectedConversations.isEmpty())
        assertEquals("B error", ui.currentError())
        assertFalse(ui.isStreaming())
    }

    private fun cursorError(conversationId: String) = WsTimelineEvent.Error(
        code = "cursor_expired",
        message = "expired",
        conversationId = conversationId,
        afterSeq = 4,
        lastSeq = 8,
    )
    private companion object {
        const val AGENT_ID = "agent-1"
        const val CONV_A = "conv-a"
        const val CONV_B = "conv-b"
    }
}

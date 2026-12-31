package ca.oculair.baken.ui.chat.session

import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.MessageContentPart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class TimelineDraftLifetimeTest {
    @Test
    fun onlyReservationClearsHostError() = runTest {
        val port = TimelineChatSessionPort(FakeTimelineChatSession(), target, backgroundScope)
        backgroundScope.launch { port.composer.collect {} }
        port.actions.reportComposerError("unreadable")
        port.actions.send()
        runCurrent()
        assertEquals("unreadable", port.composer.value.error)
        port.actions.updateComposerText("send")
        port.actions.send()
        runCurrent()
        assertEquals(null, port.composer.value.error)
    }

    @Test
    fun closeBeforeQueuedAppendReleasesCallerAndReturnsOnlyDraft() = runTest {
        val loop = ca.oculair.baken.data.timeline.TimelineSyncLoop(
            ca.oculair.baken.data.timeline.EmptyTimelineTransport, "conv-1", backgroundScope, startStreamSubscriber = false,
        )
        val memory = MutableStateFlow(ca.oculair.baken.data.chat.runtime.ChatSessionState())
        val owner = kotlinx.coroutines.Job()
        val scope = kotlinx.coroutines.CoroutineScope(owner + kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler))
        val options = TimelineChatSessionOptions(memory = memory)
        val port = TimelineChatSessionPort(TimelineSyncLoopSession(loop), target, scope, options)
        port.actions.updateComposerText("mine")
        port.actions.send()
        assertTrue(memory.value.inFlight.isNotEmpty())
        loop.close()
        owner.cancel()
        runCurrent()
        assertTrue(owner.isCompleted)
        assertTrue(loop.state.value.events.isEmpty())
        assertTrue(memory.value.inFlight.isEmpty())
        assertTrue(memory.value.parked.isEmpty())
        assertEquals("mine", memory.value.composer.text)
    }

    private val target = TimelineChatTarget("agent-1", "Nora", "conv-1")
    private fun image() = MessageContentPart.Image(base64 = "AAAA", mediaType = "image/png")

    @Test
    fun realPortsKeepEachInputVisibleAcrossSwitchAndFailure() = runTest {
        val memory = MutableStateFlow(ca.oculair.baken.data.chat.runtime.ChatSessionState())
        val options = TimelineChatSessionOptions(memory = memory)
        val random = kotlin.random.Random(3337)
        repeat(100) { n ->
            val typed = "typed-$n"
            val session = FakeTimelineChatSession(sendFailure = if (random.nextBoolean()) null else IllegalStateException("refused"))
            val port = TimelineChatSessionPort(session, target, backgroundScope, options)
            val other = TimelineChatSessionPort(FakeTimelineChatSession(), target.copy(conversationId = "b"), backgroundScope, options)
            port.actions.updateComposerText(typed)
            port.actions.send()
            other.actions.updateComposerText("other")
            runCurrent()
            val parked = memory.value.parked.values.flatten().map { it.text }
            assertTrue(typed in parked || session.sends.any { it.first == typed })
            assertEquals("other", memory.value.composer.text)
            assertTrue(memory.value.inFlight.isEmpty())
        }
    }

    @Test
    fun sharedImageBudgetIncludesParkedChats() = runTest {
        val memory = MutableStateFlow(ca.oculair.baken.data.chat.runtime.ChatSessionState())
        val full = ca.oculair.baken.data.chat.runtime.ChatComposerState(pendingImageAttachments = List(32) { image() })
        memory.value = memory.value.copy(composer = full)
        val port = TimelineChatSessionPort(FakeTimelineChatSession(), target, backgroundScope, TimelineChatSessionOptions(memory = memory))
        port.actions.attachImage(image())
        assertTrue(memory.value.composer.pendingImageAttachments.isEmpty())
    }

    @Test
    fun previewingOtherPortsDoesNotStealTheActiveDraft() = runTest {
        val memory = MutableStateFlow(ca.oculair.baken.data.chat.runtime.ChatSessionState())
        val options = TimelineChatSessionOptions(memory = memory)
        fun open(id: String) = TimelineChatSessionPort(
            FakeTimelineChatSession(), target.copy(conversationId = id), backgroundScope, options,
        )
        val active = open("a")
        active.actions.updateComposerText("first")
        val before = memory.value
        val other = open("b")
        open("c")
        assertEquals(before, memory.value)
        active.actions.updateComposerText("second")
        other.actions.updateComposerText("other")
        assertEquals("second", open("a").composer.value.text)
        assertEquals("other", open("b").composer.value.text)
    }

    @Test
    fun refusalReturnsTypedTextWithoutAppContext() = runTest {
        val memory = MutableStateFlow(ca.oculair.baken.data.chat.runtime.ChatSessionState())
        val options = TimelineChatSessionOptions(memory = memory)
        val session = FakeTimelineChatSession(sendFailure = IllegalArgumentException("refused"))
        val port = TimelineChatSessionPort(session, target, backgroundScope, options)
        port.actions.updateComposerText("my words")
        assertTrue(port.actions.send("<system-reminder>hidden</system-reminder>"))
        runCurrent()
        assertEquals("my words", memory.value.composer.text)
        val retry = FakeTimelineChatSession()
        TimelineChatSessionPort(retry, target, backgroundScope, options).actions.send()
        runCurrent()
        assertEquals("<system-reminder>hidden</system-reminder>\nmy words", retry.sends.single().first)
        assertTrue(memory.value.inFlight.isEmpty())
    }

    @Test
    fun forwardedCommandPreservesRecoveredSelection() = runTest {
        val session = FakeTimelineChatSession()
        val port = TimelineChatSessionPort(session, target, backgroundScope)
        port.updateDraft { it.copy(state = it.state.copy(text = "/help", appContext = "selected")) }
        port.actions.send()
        runCurrent()
        port.actions.updateComposerText("prompt")
        port.actions.send()
        runCurrent()
        assertEquals(listOf("/help", "selected\nprompt"), session.sends.map { it.first })
    }

    @Test
    fun typingDoesNotConsumeParkedFailure() = runTest {
        val memory = MutableStateFlow(ca.oculair.baken.data.chat.runtime.ChatSessionState())
        val port = TimelineChatSessionPort(FakeTimelineChatSession(), target, backgroundScope, TimelineChatSessionOptions(memory = memory))
        port.actions.updateComposerText("first")
        memory.value = memory.value.copy(parked = mapOf(memory.value.draftKey to listOf(memory.value.composer)))
        port.actions.updateComposerText("")
        port.actions.updateComposerText("second")
        assertEquals("first", memory.value.parked[memory.value.draftKey]?.firstOrNull()?.text)
    }

    @Test
    fun cancelledBeforeStartReleasesAndRestores() = runTest {
        val memory = MutableStateFlow(ca.oculair.baken.data.chat.runtime.ChatSessionState())
        val job = kotlinx.coroutines.Job()
        val scope = kotlinx.coroutines.CoroutineScope(backgroundScope.coroutineContext + job)
        val port = TimelineChatSessionPort(FakeTimelineChatSession(), target, scope, TimelineChatSessionOptions(memory = memory))
        port.actions.updateComposerText("reserved")
        port.actions.send("<system-reminder>hidden</system-reminder>")
        job.cancel()
        runCurrent()
        assertTrue(memory.value.inFlight.isEmpty())
        assertEquals("reserved", memory.value.composer.text)
    }

    @Test
    fun cancelledInsideSendBeforeAppendRestores() = runTest {
        val memory = MutableStateFlow(ca.oculair.baken.data.chat.runtime.ChatSessionState())
        val job = kotlinx.coroutines.Job()
        val scope = kotlinx.coroutines.CoroutineScope(backgroundScope.coroutineContext + job)
        val session = object : TimelineChatSession by FakeTimelineChatSession() {
            override suspend fun sendTracked(
                send: TimelineSend,
                receipt: kotlinx.coroutines.CompletableDeferred<Unit>,
                handedOver: () -> Unit,
            ) = kotlinx.coroutines.awaitCancellation()
        }
        val port = TimelineChatSessionPort(session, target, scope, TimelineChatSessionOptions(memory = memory))
        port.actions.updateComposerText("accepted")
        port.actions.send("<system-reminder>hidden</system-reminder>")
        runCurrent()
        job.cancel()
        runCurrent()
        assertEquals("accepted", memory.value.composer.text)
        assertTrue(memory.value.inFlight.isEmpty())
    }

    @Test
    fun imageBudgetWaitsForTransportAfterAppend() = runTest {
        val memory = MutableStateFlow(ca.oculair.baken.data.chat.runtime.ChatSessionState())
        val job = kotlinx.coroutines.Job()
        val portScope = kotlinx.coroutines.CoroutineScope(backgroundScope.coroutineContext + job)
        val transport = object : ca.oculair.baken.data.timeline.TimelineTransport by ca.oculair.baken.data.timeline.EmptyTimelineTransport {
            override suspend fun sendConversationMessage(
                conversationId: ConversationId,
                request: ca.oculair.baken.data.model.MessageCreateRequest,
            ) = kotlinx.coroutines.flow.flow<ca.oculair.baken.data.model.LettaMessage> { kotlinx.coroutines.awaitCancellation() }
        }
        val loop = ca.oculair.baken.data.timeline.TimelineSyncLoop(transport, "conv-1", backgroundScope, startStreamSubscriber = false)
        val options = TimelineChatSessionOptions(memory = memory)
        val port = TimelineChatSessionPort(TimelineSyncLoopSession(loop), target, portScope, options)
        port.actions.attachImage(image())
        port.actions.send("<system-reminder>hidden</system-reminder>")
        runCurrent()
        assertTrue(memory.value.inFlight.isNotEmpty())
        job.cancel()
        runCurrent()
        assertTrue(memory.value.inFlight.isNotEmpty())
        loop.close()
        runCurrent()
        assertTrue(memory.value.inFlight.isEmpty())
        assertTrue(memory.value.composer.pendingImageAttachments.isEmpty())
    }

    @Test
    fun completionDuringPictureSaveDoesNotRestore() = pictureSaveRace(false)

    @Test
    fun cancellationDuringPictureSaveDoesNotRestore() = pictureSaveRace(true)

    private fun pictureSaveRace(cancel: Boolean) = runTest {
        val memory = MutableStateFlow(ca.oculair.baken.data.chat.runtime.ChatSessionState())
        val job = kotlinx.coroutines.Job()
        val owner = kotlinx.coroutines.CoroutineScope(backgroundScope.coroutineContext + job)
        var posts = 0
        val saving = kotlinx.coroutines.CompletableDeferred<Unit>()
        val store = object : ca.oculair.baken.data.timeline.PendingLocalStore by ca.oculair.baken.data.timeline.NoOpPendingLocalStore {
            override suspend fun save(record: ca.oculair.baken.data.timeline.PendingLocalRecord) {
                saving.complete(Unit)
                kotlinx.coroutines.awaitCancellation()
            }
        }
        val transport = object : ca.oculair.baken.data.timeline.TimelineTransport by ca.oculair.baken.data.timeline.EmptyTimelineTransport {
            override suspend fun sendConversationMessage(
                conversationId: ConversationId,
                request: ca.oculair.baken.data.model.MessageCreateRequest,
            ) = kotlinx.coroutines.flow.flow<ca.oculair.baken.data.model.LettaMessage> {
                posts++
                if (cancel) kotlinx.coroutines.awaitCancellation()
                error("definitive refusal")
            }
        }
        val loop = ca.oculair.baken.data.timeline.TimelineSyncLoop(
            transport, "conv-1", backgroundScope, pendingLocalStore = store, startStreamSubscriber = false,
        )
        val port = TimelineChatSessionPort(TimelineSyncLoopSession(loop), target, owner, TimelineChatSessionOptions(memory = memory))
        port.actions.updateComposerText("picture")
        port.actions.attachImage(image())
        port.actions.send()
        runCurrent()
        assertTrue(saving.isCompleted)
        if (cancel) job.cancel()
        runCurrent()
        assertEquals(cancel, memory.value.inFlight.isNotEmpty())
        assertTrue(!memory.value.composer.hasPayload)
        if (!cancel) {
            val row = loop.state.value.events.single() as ca.oculair.baken.data.timeline.TimelineEvent.Local
            val message = requireNotNull(ca.oculair.baken.data.chat.projection.timelineEventToUiMessage(row))
            assertTrue(message.isSendFailed)
            assertEquals("picture", message.content)
            assertEquals(image().base64, message.attachments.single().base64)
            assertEquals(1, posts)
            loop.retry(row.otid)
            runCurrent()
            assertEquals(2, posts)
            assertTrue(!memory.value.composer.hasPayload)
        }
        job.cancel()
        loop.close()
    }

    @Test
    fun commandCannotClearAnEdit() = runTest {
        lateinit var port: TimelineChatSessionPort
        val branch = object : ChatBranchingSource by FakeBranching() {
            override fun runBranchCommand(text: String): Boolean {
                port.actions.updateComposerText("edit")
                return true
            }
        }
        val memory = MutableStateFlow(ca.oculair.baken.data.chat.runtime.ChatSessionState())
        val options = TimelineChatSessionOptions(memory = memory, branching = branch)
        port = TimelineChatSessionPort(FakeTimelineChatSession(), target, backgroundScope, options)
        port.actions.updateComposerText("/fork")
        port.actions.send()
        assertEquals("edit", memory.value.composer.text)
    }
}

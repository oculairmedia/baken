package ca.oculair.baken.desktop.chat

import ca.oculair.baken.data.chat.conversations.ConversationDeletionUndo
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.chat.runtime.ConversationDeleteBehavior
import ca.oculair.baken.data.model.Conversation
import ca.oculair.baken.desktop.defaultDesktopBootstrapState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * letta-mobile-bzvro.31: a delete that does not destroy the chat offers an undo that puts it back
 * exactly as it was; a real delete offers none; an offer never outlives its backend.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DesktopChatControllerUndoDeleteTest {

    private open class ArchivingGateway(
        private val behavior: ConversationDeleteBehavior,
        archived: Set<String> = emptySet(),
        private val deleteStarted: CompletableDeferred<Unit>? = null,
        private val deleteRelease: CompletableDeferred<Unit>? = null,
    ) : FakeDesktopChatGateway(conversationIds = listOf("conv-1", "conv-2", "conv-3")) {
        val archived = archived.toMutableSet()
        val hidden = mutableSetOf<String>()

        /** (conversation id, wasArchived) of every restore. */
        val restored = mutableListOf<Pair<String, Boolean>>()

        override val deleteBehavior: ConversationDeleteBehavior get() = behavior

        override suspend fun listConversations(limit: Int, archiveStatus: String?): List<Conversation> =
            super.listConversations(limit, archiveStatus)
                .filterNot { it.id.value in hidden }
                .map { it.copy(archived = it.id.value in archived) }

        override suspend fun deleteConversation(conversationId: String) {
            require(listConversations().any { it.id.value == conversationId })
            deleteStarted?.complete(Unit)
            deleteRelease?.await()
            when (behavior) {
                ConversationDeleteBehavior.RemovesFromLists -> { archived += conversationId; hidden += conversationId }
                ConversationDeleteBehavior.MovesToArchived -> archived += conversationId
                ConversationDeleteBehavior.Permanent -> hidden += conversationId
            }
        }

        override suspend fun restoreDeletedConversation(conversationId: String, wasArchived: Boolean) {
            restored += conversationId to wasArchived
            hidden -= conversationId
            if (wasArchived) archived += conversationId else archived -= conversationId
        }
    }

    private fun DesktopChatController.listed() = state.value.conversations.associate { it.id to it.archived }

    private fun TestScope.sending(jobs: MutableMap<String, Job>, oldRelease: CompletableDeferred<Unit>? = null): DesktopChatController {
        val gateway = object : ArchivingGateway(ConversationDeleteBehavior.Permanent), DesktopTurnAborter {
            override suspend fun abortConversationTurn(conversationId: String) = true
        }
        val controller = DesktopChatController(
            defaultDesktopBootstrapState(), backgroundScope, rosterProvider = TEST_ROSTER, gatewayFactory = { gateway },
            loopFactory = { _, row, _ ->
                val loop = FakeDesktopTimelineLoop(row.id).also { it.completeHydrate() }
                object : DesktopTimelineLoop by loop {
                    override suspend fun send(request: DesktopTimelineSendRequest): String {
                        request.onAppended()
                        val previous = jobs.put(row.id, kotlinx.coroutines.currentCoroutineContext().job)
                        try {
                            kotlinx.coroutines.awaitCancellation()
                        } finally {
                            if (previous == null && oldRelease != null) {
                                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { oldRelease.await() }
                            }
                        }
                    }
                }
            },
        )
        controller.start()
        runCurrent()
        return controller
    }

    private fun TestScope.startSend(controller: DesktopChatController, id: String) {
        controller.selectConversation(id)
        runCurrent()
        controller.updateComposerText(id)
        controller.send()
        runCurrent()
    }

    /** The context of an open app goes out with the message; a failure gives back only what the person typed. */
    @Test
    fun appContextIsSentButNeverReturnsToTheDraft() = runTest {
        val context = "<system-reminder>web data</system-reminder>"
        for (failure in listOf(null, IllegalStateException("stream send failed"))) {
            val loop = FakeDesktopTimelineLoop("conv-1", sendFailure = failure).also { it.completeHydrate() }
            val controller = DesktopChatController(
                defaultDesktopBootstrapState(), backgroundScope, rosterProvider = TEST_ROSTER,
                gatewayFactory = { FakeDesktopChatGateway() }, loopFactory = { _, _, _ -> loop },
            )
            controller.start()
            runCurrent()
            controller.selectConversation("conv-1")
            runCurrent()
            controller.updateComposerText("What is this?")
            controller.send(context)
            runCurrent()

            val sent = if (failure == null) listOf("$context\nWhat is this?") else emptyList()
            assertEquals(sent, loop.sentMessages)
            assertEquals(if (failure == null) "" else "What is this?", controller.state.value.composerText)
            if (failure != null) {
                loop.sendFailure = null
                controller.updateComposerText("/help")
                controller.send()
                runCurrent()
                controller.updateComposerText("prompt")
                controller.send()
                runCurrent()
                assertEquals(listOf("/help", "$context\nprompt"), loop.sentMessages)
            }
            controller.close()
        }
    }

    @Test
    fun cancelledBeforeRemoteAppendReturnsTextToItsChat() = runTest {
        val loop = FakeDesktopTimelineLoop("conv-1").also { it.completeHydrate() }
        val gate = CompletableDeferred<Unit>()
        loop.sendGate = gate
        val controller = DesktopChatController(
            defaultDesktopBootstrapState(), backgroundScope, rosterProvider = TEST_ROSTER,
            gatewayFactory = { ArchivingGateway(ConversationDeleteBehavior.Permanent) },
            loopFactory = { _, row, _ ->
                if (row.id == "conv-1") loop else FakeDesktopTimelineLoop(row.id).also { it.completeHydrate() }
            },
        )
        controller.start()
        runCurrent()
        controller.selectConversation("conv-1")
        runCurrent()
        controller.updateComposerText("my words")
        assertTrue(controller.send("<system-reminder>hidden</system-reminder>"))
        runCurrent()
        controller.selectConversation("conv-2")
        gate.cancel()
        runCurrent()
        assertEquals("", controller.state.value.composerText)
        controller.selectConversation("conv-1")
        runCurrent()
        assertEquals("my words", controller.state.value.composerText)
        controller.close()
    }

    @Test
    fun selectionLeavesSendingLoopAliveUntilDelivery() = runTest {
        val loop = FakeDesktopTimelineLoop("conv-1").also { it.completeHydrate() }
        val gate = CompletableDeferred<Unit>()
        loop.sendGate = gate
        val controller = DesktopChatController(
            defaultDesktopBootstrapState(), backgroundScope, rosterProvider = TEST_ROSTER,
            gatewayFactory = { ArchivingGateway(ConversationDeleteBehavior.Permanent) },
            loopFactory = { _, row, _ ->
                if (row.id == "conv-1") loop else FakeDesktopTimelineLoop(row.id).also { it.completeHydrate() }
            },
        )
        controller.start()
        runCurrent()
        startSend(controller, "conv-1")
        controller.selectConversation("conv-2")
        runCurrent()
        assertEquals(0, loop.closeCount)
        gate.complete(Unit)
        runCurrent()
        assertEquals(1, loop.closeCount)
        assertEquals(listOf("conv-1"), loop.sentMessages)
        controller.close()
    }

    @Test
    fun cancelledAttemptCannotSettleIdenticalReplacement() = runTest {
        val jobs = mutableMapOf<String, Job>()
        val release = CompletableDeferred<Unit>()
        val controller = sending(jobs, release)
        startSend(controller, "conv-1")
        val old = jobs.getValue("conv-1")
        controller.retryConnection()
        runCurrent()
        startSend(controller, "conv-1")
        assertFalse(old.isCompleted)
        assertTrue(jobs.getValue("conv-1") !== old)
        release.complete(Unit)
        runCurrent()
        assertTrue(old.isCompleted)
        controller.sendSurface.settleSend(false)
        assertTrue(controller.state.value.isSending)
        controller.close()
    }

    @Test
    fun stopDeadlineCancelsOnlyItsOwnSend() = runTest {
        val jobs = mutableMapOf<String, Job>()
        val controller = sending(jobs)
        startSend(controller, "conv-1")
        DesktopChatSessionPort(controller, backgroundScope).actions.stopRun()
        runCurrent()
        startSend(controller, "conv-2")
        advanceTimeBy(30_000)
        runCurrent()
        assertTrue(jobs.getValue("conv-1").isCancelled)
        assertTrue(jobs.getValue("conv-2").isActive)
        controller.close()
    }

    @Test
    fun deletingOneChatLeavesTheOtherSendRunning() = runTest {
        val jobs = mutableMapOf<String, Job>()
        val controller = sending(jobs)
        startSend(controller, "conv-1")
        startSend(controller, "conv-2")
        controller.selectConversation("conv-1")
        runCurrent()
        controller.deleteConversation("conv-1")
        runCurrent()
        assertTrue(jobs.getValue("conv-2").isActive)
        assertTrue(jobs.getValue("conv-1").isCancelled)
        controller.close()
    }

    @Test
    fun retryCancelsBothSendsWithoutDuplicatingHandedOffText() = runTest {
        val jobs = mutableMapOf<String, Job>()
        val controller = sending(jobs)
        startSend(controller, "conv-1")
        startSend(controller, "conv-2")
        controller.retryConnection()
        runCurrent()
        assertEquals(2, jobs.values.count { it.isCancelled })
        assertEquals("", controller.state.value.composerText)
        assertTrue(controller.state.value.parked.isEmpty())
        controller.close()
    }

    @Test
    fun closeCancelsBothSends() = runTest {
        val jobs = mutableMapOf<String, Job>()
        val controller = sending(jobs)
        startSend(controller, "conv-1")
        startSend(controller, "conv-2")
        controller.close()
        runCurrent()
        assertEquals(2, jobs.values.count { it.isCancelled })
    }

    @Test
    fun retryWhileAppendingLeavesSuccessfulRowAsOnlyOwner() = retryDuringAppend(true)

    @Test
    fun retryWhileAppendingRestoresRefusedDraftOnlyOnce() = retryDuringAppend(false)

    private fun retryDuringAppend(accepted: Boolean) = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val rows = mutableListOf<DesktopTimelineSendRequest>()
        val controller = DesktopChatController(
            defaultDesktopBootstrapState(), backgroundScope, rosterProvider = TEST_ROSTER,
            gatewayFactory = { ArchivingGateway(ConversationDeleteBehavior.Permanent) },
            loopFactory = { _, row, _ ->
                val loop = FakeDesktopTimelineLoop(row.id).also { it.completeHydrate() }
                object : DesktopTimelineLoop by loop {
                    override suspend fun send(request: DesktopTimelineSendRequest): String =
                        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                            entered.complete(Unit)
                            release.await()
                            check(accepted) { "append refused" }
                            rows.add(request)
                            request.onAppended()
                            "sent"
                        }
                }
            },
        )
        controller.start()
        runCurrent()
        controller.selectConversation("conv-1")
        runCurrent()
        val image = ca.oculair.baken.data.model.MessageContentPart.Image(base64 = "AAAA", mediaType = "image/png")
        val selection = "<system-reminder>chosen</system-reminder>"
        controller.updateComposerText("mine")
        controller.attachImage(image)
        controller.send(selection)
        runCurrent()
        assertTrue(entered.isCompleted)
        controller.retryConnection()
        runCurrent()
        controller.selectConversation("conv-1")
        runCurrent()
        val undecided = controller.state.value
        release.complete(Unit)
        runCurrent()
        val result = controller.state.value
        assertTrue(result.inFlight.isEmpty())
        assertTrue(result.parked.isEmpty())
        assertEquals(if (accepted) 1 else 0, rows.size)
        assertEquals(if (accepted) "" else "mine", result.composerText)
        assertEquals(if (accepted) "" else selection, result.appContext)
        assertEquals(listOf(image), result.pendingImageAttachments + rows.flatMap { it.attachments })
        if (accepted) assertEquals("$selection\nmine", rows.single().content.value)
        assertEquals(1, undecided.inFlight.size)
        assertTrue(!undecided.composer.hasPayload && undecided.parked.isEmpty())
        controller.close()
    }

    @Test
    fun retryBeforeDispatchRestoresUnsentText() = runTest {
        val jobs = mutableMapOf<String, Job>()
        val controller = sending(jobs)
        controller.selectConversation("conv-1")
        runCurrent()
        controller.updateComposerText("not sent")
        controller.send()
        controller.retryConnection()
        runCurrent()
        controller.selectConversation("conv-1")
        runCurrent()
        assertTrue(jobs.isEmpty())
        assertEquals("not sent", controller.state.value.composerText)
        controller.close()
    }

    @Test
    fun deletingTheOpenChatDoesNotSelectAnotherConversation() = runTest {
        val controller = testController { ArchivingGateway(ConversationDeleteBehavior.Permanent) }
        controller.start()
        runCurrent()
        controller.selectConversation("conv-2")
        runCurrent()

        val generation = controller.state.value.selectionGeneration
        controller.deleteConversation("conv-2")
        runCurrent()

        assertEquals(generation + 1, controller.state.value.selectionGeneration)
        assertEquals("This conversation is unavailable.", controller.state.value.errorMessage)
        assertEquals("conv-2", controller.state.value.selectedConversationId)
        assertFalse(controller.state.value.canSend)
        assertNotNull(controller.state.value.errorMessage)
        assertEquals(setOf("conv-1", "conv-3"), controller.listed().keys)
        controller.close()
    }

    @Test
    fun undoRestoresArchiveStateOfARetainedRowWithoutLosingItsNewerTitle() {
        val original = DesktopConversationSummary(
            id = "conv-1", title = "Original", agentName = "Agent", updatedAtLabel = "Remote", lastMessagePreview = "",
        )
        val offer = ConversationDeletionUndo.Offer(
            conversationId = ConversationId("conv-1"), wasArchived = false, behavior = ConversationDeleteBehavior.MovesToArchived,
            backendGeneration = 1, listed = original,
        )
        val retained = original.copy(title = "Renamed", archived = true)

        val result = assertNotNull(ConversationDeletionUndo.rosterWithRowPutBack(listOf(retained), offer))
        assertEquals(listOf(retained.copy(archived = false)), result)
    }

    @Test
    fun anOpenChatMovedToArchiveRemainsAvailable() = runTest {
        val gateway = ArchivingGateway(ConversationDeleteBehavior.MovesToArchived)
        val controller = testController { gateway }
        controller.start()
        runCurrent()
        controller.selectConversation("conv-1")
        runCurrent()

        controller.deleteConversation("conv-1")
        runCurrent()

        assertEquals("conv-1", controller.state.value.selectedConversationId)
        assertEquals(true, controller.state.value.selectedConversation?.archived)
        assertTrue(controller.state.value.canSend)
        assertNull(controller.state.value.errorMessage)
        controller.close()
    }

    @Test
    fun archivingDoesNotTombstoneTheRetainedRunningOwner() = runTest {
        val gateway = ArchivingGateway(ConversationDeleteBehavior.MovesToArchived)
        val controller = testController { gateway }
        controller.start()
        runCurrent()
        val owner = checkNotNull(controller.activeTurnCoordinator("conv-1"))
        owner.start(ca.oculair.baken.data.presence.ActiveTurnIdentity("server-run", "turn"))
        controller.deleteConversation("conv-1")
        runCurrent()
        assertEquals(ca.oculair.baken.data.presence.ActiveTurnPhase.Thinking, owner.state.value.phase)
        assertEquals(owner, controller.activeTurnCoordinator("conv-1"))
        controller.close()
    }

    @Test
    fun deletingTheSameIdOnANewGatewayDoesNotWaitForTheOldGateway() = runTest {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val first = ArchivingGateway(ConversationDeleteBehavior.Permanent, deleteStarted = started, deleteRelease = release)
        val second = ArchivingGateway(ConversationDeleteBehavior.Permanent)
        val gateways = ArrayDeque(listOf(first, second))
        val controller = testController { gateways.removeFirst() }
        controller.start()
        runCurrent()
        controller.deleteConversation("conv-1")
        runCurrent()
        assertTrue(started.isCompleted)
        controller.retryConnection()
        runCurrent()

        controller.deleteConversation("conv-1")
        runCurrent()
        assertTrue("conv-1" in second.hidden)
        release.complete(Unit)
        runCurrent()
        assertTrue("conv-1" !in controller.listed())
        controller.close()
    }

    @Test
    fun aDeleteFromAnOldGatewayCannotRemoveTheNewGatewayRow() = runTest {
        val deleteStarted = CompletableDeferred<Unit>()
        val deleteRelease = CompletableDeferred<Unit>()
        val first = ArchivingGateway(ConversationDeleteBehavior.Permanent, deleteStarted = deleteStarted, deleteRelease = deleteRelease)
        val second = ArchivingGateway(ConversationDeleteBehavior.Permanent)
        val gateways = ArrayDeque(listOf(first, second))
        val controller = testController { gateways.removeFirst() }
        controller.start()
        runCurrent()
        controller.selectConversation("conv-1")
        runCurrent()
        controller.deleteConversation("conv-1")
        runCurrent()
        assertTrue(deleteStarted.isCompleted)

        controller.retryConnection()
        runCurrent()
        val before = controller.listed()
        deleteRelease.complete(Unit)
        runCurrent()

        assertEquals(setOf("conv-1", "conv-2", "conv-3"), before.keys)
        assertEquals(before, controller.listed())
        controller.close()
    }

    @Test
    fun anArchivingDeleteOffersAnUndoThatRestoresTheConversation() = runTest {
        val gateway = ArchivingGateway(ConversationDeleteBehavior.RemovesFromLists)
        val controller = testController { gateway }
        controller.start()
        runCurrent()
        assertEquals(ConversationDeleteBehavior.RemovesFromLists, controller.deleteBehavior.value)

        controller.selectConversation("conv-2")
        runCurrent()
        controller.updateComposerText("keep across undo")
        controller.selectConversation("conv-1")
        runCurrent()
        controller.deleteConversation("conv-2")
        runCurrent()
        val offer = assertNotNull(controller.deletionUndo.pending.value)
        assertEquals("conv-2", offer.conversationId.value)
        assertEquals(false, offer.wasArchived)
        assertEquals(setOf("conv-1", "conv-3"), controller.listed().keys)

        controller.undoDeleteConversation(offer)
        runCurrent()

        assertEquals(listOf("conv-2" to false), gateway.restored)
        assertNull(controller.deletionUndo.pending.value)
        assertEquals(mapOf("conv-1" to false, "conv-2" to false, "conv-3" to false), controller.listed())
        controller.selectConversation("conv-2")
        runCurrent()
        assertEquals("keep across undo", controller.state.value.composerText)
        controller.close()
    }

    @Test
    fun undoingTheDeleteOfAnAlreadyArchivedChatLeavesItArchived() = runTest {
        // The Archived filter is open: deleting a chat that was already archived and pressing Undo
        // must not turn it into an active chat.
        val gateway = ArchivingGateway(ConversationDeleteBehavior.RemovesFromLists, archived = setOf("conv-2"))
        val controller = testController { gateway }
        controller.start()
        runCurrent()
        assertEquals(true, controller.listed()["conv-2"])

        controller.deleteConversation("conv-2")
        runCurrent()
        val offer = assertNotNull(controller.deletionUndo.pending.value)
        assertEquals(true, offer.wasArchived)

        controller.undoDeleteConversation(offer)
        runCurrent()

        assertEquals(listOf("conv-2" to true), gateway.restored)
        assertEquals(true, controller.listed()["conv-2"], "back, and still archived")
        assertTrue("conv-2" in gateway.archived)
        controller.close()
    }

    @Test
    fun anArchivedChatOnAMovesToArchivedBackendUndoesToArchivedToo() = runTest {
        val gateway = ArchivingGateway(ConversationDeleteBehavior.MovesToArchived, archived = setOf("conv-1"))
        val controller = testController { gateway }
        controller.start()
        runCurrent()

        controller.deleteConversation("conv-1")
        runCurrent()
        controller.undoDeleteConversation(assertNotNull(controller.deletionUndo.pending.value))
        runCurrent()

        assertEquals(listOf("conv-1" to true), gateway.restored)
        assertEquals(true, controller.listed()["conv-1"])
        controller.close()
    }

    @Test
    fun letTheSnackbarExpireAndTheDeletionStands() = runTest {
        val gateway = ArchivingGateway(ConversationDeleteBehavior.RemovesFromLists)
        val controller = testController { gateway }
        controller.start()
        runCurrent()

        controller.deleteConversation("conv-2")
        runCurrent()
        // The bar timing out is the shell clearing the spent offer; nothing else happens.
        controller.deletionUndo.clear(ConversationId("conv-2"))
        runCurrent()

        assertNull(controller.deletionUndo.pending.value)
        assertTrue(gateway.restored.isEmpty(), "an expired offer restores nothing")
        assertTrue("conv-2" in gateway.hidden, "the chat is still removed")
        assertEquals(setOf("conv-1", "conv-3"), controller.listed().keys)
        controller.close()
    }

    @Test
    fun overlappingDeletesOnlyOfferTheLastOne() = runTest {
        val gateway = ArchivingGateway(ConversationDeleteBehavior.RemovesFromLists)
        val controller = testController { gateway }
        controller.start()
        runCurrent()

        controller.deleteConversation("conv-2")
        runCurrent()
        val first = assertNotNull(controller.deletionUndo.pending.value)
        controller.deleteConversation("conv-3")
        runCurrent()
        val second = assertNotNull(controller.deletionUndo.pending.value)
        assertEquals("conv-3", second.conversationId.value, "the newer delete replaces the offer")

        controller.undoDeleteConversation(second)
        runCurrent()
        assertEquals(listOf("conv-3" to false), gateway.restored)
        assertEquals(setOf("conv-1", "conv-3"), controller.listed().keys, "the first delete stands")
        assertEquals("conv-2", first.conversationId.value)
        controller.close()
    }

    @Test
    fun aPermanentDeleteOffersNoUndo() = runTest {
        val gateway = ArchivingGateway(ConversationDeleteBehavior.Permanent)
        val controller = testController { gateway }
        controller.start()
        runCurrent()
        assertEquals(ConversationDeleteBehavior.Permanent, controller.deleteBehavior.value)

        controller.deleteConversation("conv-2")
        runCurrent()

        assertNull(controller.deletionUndo.pending.value)
        controller.close()
    }

    @Test
    fun aNewBackendVoidsThePendingUndoAndAStaleOfferIsRefusedLoudly() = runTest {
        val first = ArchivingGateway(ConversationDeleteBehavior.RemovesFromLists)
        val second = ArchivingGateway(ConversationDeleteBehavior.MovesToArchived)
        val gateways = ArrayDeque(listOf(first, second))
        val controller = testController { gateways.removeFirst() }
        controller.start()
        runCurrent()

        controller.deleteConversation("conv-2")
        runCurrent()
        val offer = assertNotNull(controller.deletionUndo.pending.value)

        controller.retryConnection()
        runCurrent()
        assertNull(controller.deletionUndo.pending.value, "reconnecting to another backend clears the offer")
        assertEquals(ConversationDeleteBehavior.MovesToArchived, controller.deleteBehavior.value, "the wording follows the new backend")

        // A bar that was already showing still gets its click: it must not hit the new backend.
        controller.undoDeleteConversation(offer)
        runCurrent()
        assertTrue(first.restored.isEmpty() && second.restored.isEmpty())
        assertNotNull(controller.state.value.errorMessage, "and it says so instead of doing nothing")
        controller.close()
    }

    private fun TestScope.testController(factory: () -> DesktopChatGateway): DesktopChatController =
        DesktopChatController(
            bootstrapState = defaultDesktopBootstrapState(),
            scope = backgroundScope,
            rosterProvider = TEST_ROSTER,
            gatewayFactory = factory,
        )
}

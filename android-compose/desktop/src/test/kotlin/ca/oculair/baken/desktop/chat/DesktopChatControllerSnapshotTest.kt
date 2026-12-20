package ca.oculair.baken.desktop.chat

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.LettaMessage
import ca.oculair.baken.data.model.UserMessage
import ca.oculair.baken.data.timeline.snapshot.TimelineScope
import ca.oculair.baken.desktop.defaultDesktopBootstrapState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class DesktopChatControllerSnapshotTest {

    @Test
    fun gatedCanonicalOpeningNeverStartsLegacyHydrationAndCloseCancelsIt() = runTest {
        val gateway = GatedHydrationGateway(CompletableDeferred())
        val opened = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val controller = DesktopChatController(
            bootstrapState = defaultDesktopBootstrapState(), scope = this,
            rosterProvider = TEST_ROSTER,
            gatewayFactory = { gateway },
        )
        controller.canonicalEligible = { true }
        controller.canonicalOpen = {
            opened.complete(Unit)
            try { kotlinx.coroutines.awaitCancellation() }
            finally { cancelled.complete(Unit) }
        }
        controller.start()
        runCurrent()
        controller.selectConversation("conv-1")
        runCurrent()
        assertTrue(opened.isCompleted)
        kotlin.test.assertFalse(gateway.hydrationStarted.isCompleted)
        controller.close()
        runCurrent()
        assertTrue(cancelled.isCompleted)
    }

    @Test
    fun canonicalOpenFailureDoesNotFallBackToLegacyHydration() = runTest {
        val gateway = GatedHydrationGateway(CompletableDeferred())
        val controller = DesktopChatController(
            bootstrapState = defaultDesktopBootstrapState(), scope = this,
            rosterProvider = TEST_ROSTER,
            gatewayFactory = { gateway },
        )
        controller.canonicalEligible = { true }
        controller.canonicalOpen = { error("Canonical unavailable") }
        controller.start()
        runCurrent()
        controller.selectConversation("conv-1")
        runCurrent()
        kotlin.test.assertEquals("Canonical unavailable", controller.state.value.errorMessage)
        kotlin.test.assertFalse(controller.state.value.isLoading)
        kotlin.test.assertFalse(gateway.hydrationStarted.isCompleted)
        controller.close()
    }

    @Test
    fun rapidConversationSwitchClosesOnlyTheDetachedCanonicalOpen() = runTest {
        val gateway = FakeDesktopChatGateway(conversationIds = listOf("conv-1", "conv-2"))
        val coordinator = ca.oculair.baken.data.timeline.CanonicalTimelineCoordinator(
            PresentationStore(),
            object : ca.oculair.baken.data.timeline.TimelineTransport {
                override suspend fun listConversationMessagePage(
                    request: ca.oculair.baken.data.timeline.TimelineRemotePageRequest,
                    progress: ca.oculair.baken.data.timeline.TimelinePageProgress?,
                ) = error("Presentation must not eagerly fetch")
                override suspend fun sendConversationMessage(
                    conversationId: ConversationId,
                    request: ca.oculair.baken.data.model.MessageCreateRequest,
                ) = error("No send")
                override suspend fun streamConversation(conversationId: ConversationId) = error("No stream")
                override suspend fun listConversationMessages(
                    conversationId: ConversationId, limit: Int?, after: String?, order: String?,
                ) = error("No legacy hydration")
                override suspend fun listAgentMessages(
                    agentId: AgentId, limit: Int?, order: String?, conversationId: ConversationId?,
                ) = error("No legacy hydration")
            },
        )
        val owners = mutableMapOf<String, ca.oculair.baken.data.timeline.CanonicalTimelineCoordinator.Owner>()
        val controller = DesktopChatController(
            bootstrapState = defaultDesktopBootstrapState(), scope = this,
            rosterProvider = TEST_ROSTER,
            gatewayFactory = { gateway },
        )
        controller.canonicalEligible = { true }
        controller.canonicalOpen = { request ->
            val owner = coordinator.acquire(
                TimelineScope("backend", request.conversationId, request.agentId),
            )
            owners[request.conversationId] = owner
            ca.oculair.baken.desktop.data.openDesktopCanonicalPresentation(coordinator, owner, request.scope)
        }
        controller.start()
        runCurrent()
        controller.selectConversation("conv-1")
        runCurrent()
        val first = checkNotNull(owners["conv-1"])
        kotlin.test.assertFalse(coordinator.retire(first))
        kotlin.test.assertEquals(emptyList<String>(), gateway.conversationMessageRequests)
        controller.selectConversation("conv-2")
        runCurrent()
        kotlin.test.assertTrue(coordinator.retire(first))
        val second = checkNotNull(owners["conv-2"])
        kotlin.test.assertFalse(coordinator.retire(second))
        kotlin.test.assertEquals(emptyList<String>(), gateway.conversationMessageRequests)
        controller.close()
        runCurrent()
        kotlin.test.assertTrue(coordinator.retire(second))
    }

    private class PresentationStore : ca.oculair.baken.data.timeline.TimelineBoundedStore {
        private val reader = object : ca.oculair.baken.data.timeline.TimelineStoreTransaction {
            override suspend fun toolCall(callId: String) = null
            override suspend fun unresolvedTools(afterCallId: String?, maxRows: Int) = emptyList<ca.oculair.baken.data.timeline.TimelineToolIndexEntry>()
            override suspend fun toolSweepGeneration() = 0L
            override suspend fun putToolCall(entry: ca.oculair.baken.data.timeline.TimelineToolIndexEntry) = Unit
            override suspend fun setToolSweepGeneration(next: Long) = Unit
            override suspend fun checkpoint() = ca.oculair.baken.data.timeline.TimelineDurableCheckpoint(0, null, false)
            override suspend fun locate(identity: ca.oculair.baken.data.timeline.TimelineMessageId) = null
            override suspend fun metadata(
                position: ca.oculair.baken.data.timeline.TimelineReadPosition,
                maxRows: Int,
            ) = ca.oculair.baken.data.timeline.TimelineMetadataPage(emptyList(), null, null, 0)
            override suspend fun body(
                pointer: ca.oculair.baken.data.timeline.TimelineBodyPointer,
                offset: Long,
                maxBytes: Int,
            ) = error("No body")
            override suspend fun evidence(key: String, maxBytes: Int) = null
            override suspend fun put(record: ca.oculair.baken.data.timeline.TimelineStoredRecord) = error("Unexpected write")
            override suspend fun putEvidence(key: String, value: ByteArray) = Unit
            override suspend fun deleteEvidence(key: String) = Unit
            override suspend fun cursor(continuation: ca.oculair.baken.data.timeline.TimelineContinuation?, hasMore: Boolean) = Unit
            override suspend fun nextRevision() = 1L
            override suspend fun delete(
                identity: ca.oculair.baken.data.timeline.TimelineMessageId,
                reason: ca.oculair.baken.data.timeline.TimelineDurableDeleteReason,
            ) = Unit
        }
        override suspend fun <T> read(
            scope: TimelineScope,
            block: suspend ca.oculair.baken.data.timeline.TimelineStoreReader.() -> T,
        ) = block(reader)
        override suspend fun <T> transaction(
            scope: TimelineScope,
            block: suspend ca.oculair.baken.data.timeline.TimelineStoreTransaction.() -> T,
        ) = block(reader)
    }

    private class GatedHydrationGateway(
        private val remoteGate: CompletableDeferred<Unit>,
    ) : FakeDesktopChatGateway() {
        val hydrationStarted = CompletableDeferred<Unit>()

        override suspend fun listConversationMessages(
            conversationId: ConversationId,
            limit: Int?,
            after: String?,
            order: String?,
        ): List<LettaMessage> {
            hydrationStarted.complete(Unit)
            remoteGate.await()
            return listOf(
                UserMessage(
                    id = "fresh-remote-user",
                    contentRaw = JsonPrimitive("Fresh remote history"),
                    date = "2026-08-24T10:00:00Z",
                ),
            )
        }
    }
}

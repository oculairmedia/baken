package ca.oculair.baken.ui.chat.surface.timeline

import androidx.paging.ItemSnapshotList
import ca.oculair.baken.data.model.UiToolCall
import ca.oculair.baken.data.runtime.PendingApprovalDetails
import ca.oculair.baken.ui.chat.session.TimelineHostApprovals
import ca.oculair.baken.ui.chat.session.withHostApprovals
import ca.oculair.baken.data.chat.send.ConversationSendQueue
import ca.oculair.baken.data.chat.send.QueuedChatSend
import ca.oculair.baken.data.chat.send.QueuedSendId
import ca.oculair.baken.data.chat.send.QueueConversationId
import ca.oculair.baken.data.chat.projection.ChatRenderItem
import kotlin.test.assertTrue
import kotlin.test.assertFalse
import ca.oculair.baken.data.model.UiMessage
import ca.oculair.baken.data.timeline.CanonicalTimelinePresentation
import ca.oculair.baken.data.timeline.TimelineMessageId
import ca.oculair.baken.ui.common.GroupPosition
import ca.oculair.baken.ui.chat.render.ChatUiState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

/** Cached lazy providers must keep count, key, type, content and neighbours in one generation. */
class PagedTimelineRowsTest {
    @Test
    fun parkedBashFollowsLiveAndReloadedRowsUntilAnswered() {
        val call = UiToolCall(name = "Bash", arguments = "{}", result = null, status = null, toolCallId = "call")
        val message = UiMessage("tool", "assistant", "", "", toolCalls = listOf(call))
        val single = ChatRenderItem.Single(message, GroupPosition.None)
        val run = ChatRenderItem.RunBlock("r", listOf(message to GroupPosition.None))
        val parked = PendingApprovalDetails("perm-call", "call", "Bash")
        val state = ChatUiState().withHostApprovals(TimelineHostApprovals(details = mapOf("call" to parked)))
        val stored = CanonicalTimelinePresentation.Row(TimelineMessageId("tool"), 1, single)
        val live = PagedRowSources(listOf(run), ItemSnapshotList(0, 0, emptyList()))
        val history = PagedRowSources(emptyList(), ItemSnapshotList(0, 0, listOf(stored)))
        for (source in listOf(live, history)) {
            val waiting = pagedRowsOf(source, 0, approvals = state.parkedApprovals)
            val answered = pagedRowsOf(source, 0)
            assertEquals(parked, waiting.itemAt(0)?.messagesInOrder()?.single()?.approvalRequest?.details)
            assertEquals(waiting.key(0), answered.key(0))
            assertNull(answered.itemAt(0)?.messagesInOrder()?.single()?.approvalRequest)
        }
    }

    @Test
    fun heldAndServerQueuedPromptsHaveOnlyTheirQueueRepresentation() {
        val send = QueuedChatSend(QueuedSendId("held-prompt"), QueueConversationId("conv-held"), "waiting input")
        val local = UiMessage("local-row", "user", "waiting input", "", clientMessageId = send.id.value)
        val held = ChatUiState(sendQueue = ConversationSendQueue(items = listOf(send), heldByOtherClient = true))
            .queuedPromptIdentities()
        val parked = ChatUiState(sendQueue = ConversationSendQueue(queuedOnServer = send)).queuedPromptIdentities()
        assertTrue(held.containsQueuedPrompt(local), "held optimistic prompt must not also draw a transcript bubble")
        assertTrue(parked.containsQueuedPrompt(local), "server-queued optimistic prompt must stay in the queue panel only")
        assertFalse(ChatUiState().queuedPromptIdentities().containsQueuedPrompt(local), "dispatch restores the transcript bubble")
        assertFalse(held.containsQueuedPrompt(local.copy(clientMessageId = "different-prompt")))
        assertFalse(held.containsQueuedPrompt(local.copy(role = "assistant")))
    }

    @Test
    fun fiveToFourKeepsCachedSlotAndItsNeighbourInTheOriginalSnapshot() {
        val original = List(5) { row("old-$it") }
        val cached = rows(ItemSnapshotList(0, 0, original))
        val replacement = rows(ItemSnapshotList(0, 0, List(4) { row("new-$it") }))

        assertEquals(5, cached.size)
        assertEquals(original[4].item.key, cached.key(4))
        assertEquals("message", cached.contentType(4))
        assertSame(original[4], cached.settledRowAt(4))
        assertSame(original[4].item, cached.itemAt(4))
        assertSame(original[4].item, cached.itemAt(3 + 1))
        assertNull(cached.itemAt(5))
        assertEquals(4, cached.indexOf("old-4"))
        assertEquals(4, replacement.size)
        assertNull(replacement.itemAt(4))
        assertNull(replacement.indexOf("old-4"))
    }

    @Test
    fun sameSizeReplacementDoesNotRenderANewTypeUnderACachedKey() {
        val old = row("old")
        val new = row("new", run = true)
        val cached = rows(ItemSnapshotList(0, 0, listOf(old)))
        val replacement = rows(ItemSnapshotList(0, 0, listOf(new)))

        assertEquals(cached.size, replacement.size)
        assertEquals(old.item.key, cached.key(0))
        assertEquals("message", cached.contentType(0))
        assertSame(old.item, cached.itemAt(0))
        assertEquals(new.item.key, replacement.key(0))
        assertEquals("run", replacement.contentType(0))
        assertSame(new.item, replacement.itemAt(0))
    }

    @Test
    fun oneToZeroAndPlaceholderReplacementKeepTheirOwnSlotContracts() {
        val only = row("only")
        val cached = rows(ItemSnapshotList(0, 0, listOf(only)))
        val empty = rows(ItemSnapshotList(0, 0, emptyList()))
        val loading = rows(ItemSnapshotList(0, 1, emptyList()))

        assertEquals(only.item.key, cached.key(0))
        assertSame(only.item, cached.itemAt(0))
        assertEquals(0, empty.size)
        assertNull(empty.itemAt(0))
        assertEquals(1, loading.size)
        assertEquals("settled-slot-0", loading.key(0))
        assertNull(loading.contentType(0))
        assertNull(loading.itemAt(0))
        assertNull(loading.indexOf("only"))
    }

    @Test
    fun liveHandoverAndPlaceholderOffsetsUseTheSameCapturedAssembly() {
        val resident = row("settled")
        val live = row("live").item
        val captured = rows(
            snapshot = ItemSnapshotList(1, 1, listOf(resident)),
            live = listOf(live, resident.item),
            leading = 1,
        )

        assertEquals(1, captured.liveCount)
        assertEquals(5, captured.size)
        assertEquals(live.key, captured.key(1))
        assertSame(live, captured.itemAt(1))
        assertNull(captured.settledRowAt(1))
        assertEquals("settled-slot-1", captured.key(2))
        assertNull(captured.itemAt(2))
        assertNull(captured.contentType(2))
        assertSame(resident.item, captured.itemAt(3))
        assertEquals(resident.item.key, captured.key(3))
        assertEquals("message", captured.contentType(3))
        assertNull(captured.itemAt(4))
        assertEquals(1, captured.indexOf("live"))
        assertEquals(3, captured.indexOf("settled"))
    }

    @Test
    fun aQueuedSettledPromptLeavesTheRowsWithoutMovingAnyOtherRowsKey() {
        val older = row("older")
        val prompt = userRow("prompt", clientMessageId = "queued-send")
        val newer = row("newer")
        val snapshot = ItemSnapshotList(1, 0, listOf(older, prompt, newer))
        val all = pagedRowsOf(PagedRowSources(emptyList(), snapshot), leading = 0)
        val queued = pagedRowsOf(PagedRowSources(emptyList(), snapshot), leading = 0, queued = setOf("queued-send"))

        assertEquals(all.size - 1, queued.size)
        assertEquals(listOf("settled-slot-0", older.item.key, newer.item.key), (0 until queued.size).map(queued::key))
        assertSame(newer, queued.settledRowAt(2))
        assertEquals(3, queued.snapshotPosition(2), "the hint for the row after a hidden one names its own page slot")
        assertEquals(2, queued.indexOf("newer"))
        assertNull(queued.indexOf("prompt"))
        // Dispatch puts it back, between the same rows, under its own key.
        assertEquals(listOf("settled-slot-0", older.item.key, prompt.item.key, newer.item.key), (0 until all.size).map(all::key))
    }

    @Test
    fun aRowsReusePoolIsWhatItDrawsNotItsClass() {
        val lone = row("lone-reply")
        val runKeyed = CanonicalTimelinePresentation.Row(
            TimelineMessageId("keyed"),
            1,
            ChatRenderItem.Single(
                UiMessage("keyed", "assistant", "keyed", "2026-10-26T10:00:00Z", runId = "r"),
                GroupPosition.None,
                stableRunKey = "run-r",
                stableRunId = "r",
            ),
        )
        val captured = rows(ItemSnapshotList(0, 0, listOf(lone, runKeyed, row("block", run = true))))
        // A lone message holding its run's key draws as the run block it becomes: one pool, so the slot is reused.
        assertEquals(listOf("message", "run", "run"), (0 until captured.size).map(captured::contentType))
    }

    private fun userRow(id: String, clientMessageId: String): CanonicalTimelinePresentation.Row {
        val message = UiMessage(id, "user", id, "2026-10-26T10:00:00Z", clientMessageId = clientMessageId)
        return CanonicalTimelinePresentation.Row(TimelineMessageId(id), 1, ChatRenderItem.Single(message, GroupPosition.None))
    }

    private fun rows(
        snapshot: ItemSnapshotList<CanonicalTimelinePresentation.Row>,
        live: List<ChatRenderItem> = emptyList(),
        leading: Int = 0,
    ) = PagedRows(
        leading = leading,
        assembly = CanonicalTimelinePresentation.assemble(live, snapshot),
        identity = live to snapshot,
    )

    private fun row(id: String, run: Boolean = false): CanonicalTimelinePresentation.Row {
        val message = UiMessage(id = id, role = "assistant", content = id, timestamp = "2026-10-26T10:00:00Z")
        val item = if (run) {
            ChatRenderItem.RunBlock(runId = id, messages = listOf(message to GroupPosition.None))
        } else {
            ChatRenderItem.Single(message, GroupPosition.None)
        }
        return CanonicalTimelinePresentation.Row(identity = TimelineMessageId(id), revision = 1, item = item)
    }
}

package ca.oculair.baken.data.timeline

import ca.oculair.baken.data.model.AssistantMessage
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.LettaMessage
import ca.oculair.baken.data.timeline.memory.memoryTimelineCoordinator
import ca.oculair.baken.data.timeline.snapshot.TimelineScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals

class MemoryChatPagingTest {
    @Test fun newest250ThenEveryOlderMessageExactlyOnce() = runTest {
        val transport = History()
        val coordinator = memoryTimelineCoordinator(transport)
        val scope = TimelineScope("browser", "conversation", "agent")
        val owner = coordinator.acquire(scope)
        coordinator.reconcileRecent(owner)
        assertEquals(250, transport.requests.single().size)
        owner.session.loadOlder(owner.selection)
        assertEquals((300 downTo 1).toList(), transport.requests.flatten())
        coordinator.pendingStorage.read(scope) {
            assertEquals(false, checkpoint().hasMore)
            repeat(300) { checkNotNull(locate(TimelineMessageId("row-${it + 1}"))) }
        }
        coordinator.revoke()
    }

    private class History : TimelineTransport by EmptyTimelineTransport {
        val requests = mutableListOf<List<Int>>()
        override suspend fun listConversationMessages(
            conversationId: ConversationId, limit: Int?, after: String?, order: String?,
        ) = page(300, checkNotNull(limit))

        override suspend fun listConversationMessagesBefore(
            conversationId: ConversationId, limit: Int, before: String, order: String,
        ) = page(before.removePrefix("row-").toInt() - 1, limit)

        private fun page(last: Int, limit: Int): List<LettaMessage> {
            val numbers = (last downTo 1).take(limit)
            requests.add(numbers)
            return numbers.map { number ->
                val minute = (number / 60).toString().padStart(2, '0')
                val second = (number % 60).toString().padStart(2, '0')
                AssistantMessage(
                    id = "row-$number", logicalMessageId = "row-$number", contentRaw = JsonPrimitive("$number"),
                    date = "2026-10-02T09:$minute:${second}Z",
                )
            }
        }
    }
}

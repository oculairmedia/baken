package ca.oculair.baken.data.node.carrier

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.RequestId
import ca.oculair.baken.data.node.core.CoreNodeId

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

internal class HolderTurnWireTest {
    @Test
    fun chatRequestPreservesConversationAndClientEchoId(): Unit {
        val request = HolderTurnFrame.Request(
            RequestId("stable"), AgentId("agent"), ConversationId("default"), 1uL,
            CoreNodeId("ab".repeat(32)), "hello\nthere", 100L, RequestId("client-1"),
        )
        assertEquals(request, HolderTurnWire.decode(HolderTurnWire.encode(request)))
    }

    @Test
    fun answerChunksPreserveUnicodeAndFailBeforeTruncating(): Unit {
        val request = RequestId("a")
        val text = "x".repeat(15_999) + "\uD83D\uDE00".repeat(20_000)
        val frames = holderTurnAnswer(request, text)
        val chunks = frames.filterIsInstance<HolderTurnFrame.Answer>()
        assertEquals(text, chunks.joinToString("") { it.text })
        for (frame in frames) assertEquals(frame, HolderTurnWire.decode(HolderTurnWire.encode(frame)))
        assertEquals(HolderTurnFrame.Completed(request), frames.last())
        assertEquals(listOf(HolderTurnFrame.Failed(request, "answer too large")), holderTurnAnswer(request, "x".repeat(262_145)))
    }

    @Test
    fun roundTripsEveryFrame(): Unit {
        val id = RequestId("a-1")
        val frames = listOf(
            HolderTurnFrame.Request(id, AgentId("agent-a"), ConversationId("default"), 7uL, CoreNodeId("ab".repeat(32)), "Hi\nthere", 123L),
            HolderTurnFrame.Accepted(id), HolderTurnFrame.Answer(id, "Hello\nback"),
            HolderTurnFrame.Completed(id), HolderTurnFrame.Failed(id, "failed"),
            HolderTurnFrame.Refused(id, "wrong epoch"),
        )
        for (frame in frames) assertEquals(frame, HolderTurnWire.decode(HolderTurnWire.encode(frame)))
    }

    @Test
    fun rejectsInvalidFrames(): Unit {
        for (text in listOf("future\na-1", "accepted\na-1\nextra", "refused\na-1\n", "accepted\n../a")) {
            assertNull(HolderTurnWire.decode(text.encodeToByteArray()))
        }
        assertNull(HolderTurnWire.decode(byteArrayOf(0xff.toByte())))
        assertNull(HolderTurnWire.decode(ByteArray(HolderTurnWire.MAX_FRAME_BYTES + 1)))
        assertFailsWith<IllegalArgumentException> {
            HolderTurnWire.encode(HolderTurnFrame.Answer(RequestId("a"), "x".repeat(HolderTurnWire.MAX_FRAME_BYTES)))
        }
    }
}

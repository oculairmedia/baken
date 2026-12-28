package ca.oculair.baken.data.node.carrier

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

internal class HolderTurnWireTest {
    @Test
    fun roundTripsEveryFrame(): Unit {
        val id = "a-1"
        val frames = listOf(
            HolderTurnFrame.Request(id, "agent-a", "default", 7uL, "ab".repeat(32), "Hi\nthere"),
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
            HolderTurnWire.encode(HolderTurnFrame.Answer("a", "x".repeat(HolderTurnWire.MAX_FRAME_BYTES)))
        }
    }
}

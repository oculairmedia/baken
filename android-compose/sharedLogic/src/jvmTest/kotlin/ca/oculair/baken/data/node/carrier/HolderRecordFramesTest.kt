package ca.oculair.baken.data.node.carrier

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

internal class HolderRecordFramesTest {
    @Test
    fun largePayloadRoundTripsInBoundedFrames() = runTest {
        val payload = "a\uD83D\uDE03".repeat(40_000)
        val frames = ArrayDeque<String>()
        writeHolderPayload(payload) { frames.addLast(it) }
        assertTrue(frames.size > 2)
        assertTrue(frames.all { it.encodeToByteArray().size <= HOLDER_RECORD_FRAME_BYTES })
        assertEquals(payload, readHolderPayload { frames.removeFirstOrNull() })
        assertTrue(frames.isEmpty())
    }
}

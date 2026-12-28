package ca.oculair.baken.data.node.managed

import ca.oculair.baken.data.model.RequestId
import ca.oculair.baken.data.node.carrier.HolderTurnFrame
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class HolderTurnsTest {
    private val id = RequestId("request")

    @Test fun collectsAnswerChunks() = runTest {
        val frames = listOf(HolderTurnFrame.Accepted(id), HolderTurnFrame.Answer(id, "hello "),
            HolderTurnFrame.Answer(id, "world"), HolderTurnFrame.Completed(id)).iterator()
        assertEquals(HolderTurnResult.Answer("hello world"), collectHolderAnswer(id) {
            if (frames.hasNext()) frames.next() else null
        })
    }
}

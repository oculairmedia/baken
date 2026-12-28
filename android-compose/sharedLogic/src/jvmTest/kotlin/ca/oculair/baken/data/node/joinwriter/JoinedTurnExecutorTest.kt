package ca.oculair.baken.data.node.joinwriter

import ca.oculair.baken.data.model.RequestId
import ca.oculair.baken.data.node.carrier.HolderTurnFrame
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class JoinedTurnExecutorTest {
    @Test
    fun interruptedReservationIsNotSubmittedAgain() {
        val dir = Files.createTempDirectory("joined-turn")
        try {
            val id = RequestId("interrupted")
            assertNull(JoinedTurnJournal(dir).reserve(id))
            assertEquals(HolderTurnFrame.Failed(id, "unknown outcome"), JoinedTurnJournal(dir).reserve(id))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}

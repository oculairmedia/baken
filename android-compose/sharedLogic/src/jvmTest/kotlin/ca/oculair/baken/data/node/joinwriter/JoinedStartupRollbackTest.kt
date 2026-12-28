package ca.oculair.baken.data.node.joinwriter

import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.test.runTest

class JoinedStartupRollbackTest {
    @Test
    fun rollbackPreservesCancellationAndCleanupFailure(): Unit = runTest {
        val original = CancellationException("activation canceled")
        val cleanup = IllegalStateException("cleanup failed")
        val caught = assertFailsWith<CancellationException> {
            rollbackJoinedStart({
                assertTrue(currentCoroutineContext().isActive)
                throw cleanup
            }) { throw original }
        }
        assertSame(original, caught)
        assertSame(cleanup, caught.suppressed.single())
    }
}

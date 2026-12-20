package ca.oculair.baken.data.timeline

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame

class TimelinePresentationLifetimeTest {
    @Test
    fun supersededViewportIsClosedWithoutPublication() = runTest {
        val closed = mutableListOf<String>()
        val failure = holdTimelinePresentation(
            open = { "old" },
            isCurrent = { false },
            publish = { error("stale publication") },
            close = { closed += it },
        )
        assertNull(failure)
        assertEquals(listOf("old"), closed)
    }

    @Test
    fun failureIsFilteredAfterClosing() = runTest {
        var current = true
        val failure = holdTimelinePresentation(
            open = { Unit },
            isCurrent = { current },
            publish = { error("lost route") },
            close = { current = false },
        )
        assertNull(failure)
        assertEquals(false, current)
    }

    @Test
    fun cancellationAndFatalErrorsAreNotRenderedAsFailures() = runTest {
        suspend fun failWith(cause: Throwable) = holdTimelinePresentation<Unit>(
            open = { throw cause },
            isCurrent = { true },
            publish = { error("nothing opened") },
            close = { error("nothing opened") },
        )
        val failure = IllegalArgumentException()
        assertSame(failure, failWith(failure))
        assertFailsWith<CancellationException> { failWith(CancellationException("closed")) }
        assertFailsWith<AssertionError> { failWith(AssertionError()) }
    }
}

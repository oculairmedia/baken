package ca.oculair.baken.ui.chat.surface.timeline

import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest

class OpeningPresentationTest {
    @Test
    fun aNewOpenCancelsPendingWorkButPreservesVisibleContent() {
        val visible = Job()
        val pending = Job()
        try {
            cancelSupersededOpening(visible, visible)
            assertTrue(visible.isActive)
            cancelSupersededOpening(pending, visible)
            assertFalse(pending.isActive)
            assertTrue(visible.isActive)
        } finally {
            visible.cancel()
            pending.cancel()
        }
    }

    @Test
    fun cancellationReleasesThePreviousCollectorExactlyOnce() = runTest {
        var closed = 0
        val previous = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                closed++
            }
        }
        val replacement = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                releaseOpeningPresentation(previous)
            }
        }
        replacement.cancel()
        replacement.join()
        releaseOpeningPresentation(previous)
        assertEquals(1, closed)
    }

    @Test
    fun retainsOnlyTheBoundConversation() {
        val content = listOf("cached row")
        assertSame(content, retainOpeningPresentation(content, "a", "a"))
        assertNull(retainOpeningPresentation(content, "a", "b"))
        assertNull(retainOpeningPresentation(content, null, "a"))
        assertNull(retainOpeningPresentation<List<String>>(null, "a", "a"))
    }
}

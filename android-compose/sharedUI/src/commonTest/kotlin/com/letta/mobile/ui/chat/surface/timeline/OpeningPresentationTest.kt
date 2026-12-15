package com.letta.mobile.ui.chat.surface.timeline

import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertEquals
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest

class OpeningPresentationTest {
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

package ca.oculair.baken.web.chat

import ca.oculair.baken.data.model.MessageContentPart
import ca.oculair.baken.data.timeline.Timeline
import ca.oculair.baken.data.timeline.TimelineSyncEvent
import ca.oculair.baken.ui.chat.session.TimelineChatSession
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/** When the page's lists may start while a chat opens. */
@OptIn(ExperimentalCoroutinesApi::class)
class OpeningHistoryTest {
    @Test
    fun listsStartWithTheFirstMessagesNotWithTheRecoveryAfterThem() = runTest {
        val session = OpeningSession()
        var released = 0
        val opening = launch { OpeningHistory(session) { released++ }.hydrate() }
        runCurrent()
        assertEquals(0, released)

        session.events.emit(TimelineSyncEvent.Hydrated(2))
        runCurrent()
        assertTrue(released > 0)
        assertFalse(opening.isCompleted, "the recovery is still running")

        session.recovery.complete(Unit)
        opening.join()
    }

    @Test
    fun aFailureBeforeTheFirstMessagesReleasesTheListsAndIsReported() = runTest {
        val session = OpeningSession()
        var released = 0
        session.recovery.completeExceptionally(IllegalStateException("history unavailable"))
        assertFailsWith<IllegalStateException> { OpeningHistory(session) { released++ }.hydrate() }
        assertTrue(released > 0)
    }

    @Test
    fun loadingThatEndsWithoutAnEventReleasesTheLists() = runTest {
        val session = OpeningSession()
        var released = 0
        session.recovery.complete(Unit)
        OpeningHistory(session) { released++ }.hydrate()
        assertTrue(released > 0)
    }

    private class OpeningSession : TimelineChatSession {
        val recovery = CompletableDeferred<Unit>()
        override val timeline = MutableStateFlow(Timeline("conv-1"))
        override val events = MutableSharedFlow<TimelineSyncEvent>(replay = 1)

        override suspend fun hydrate() = recovery.await()

        override suspend fun send(text: String, attachments: List<MessageContentPart.Image>) = Unit
    }
}

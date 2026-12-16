package com.letta.mobile.runtime

import com.letta.mobile.data.timeline.*
import com.letta.mobile.data.timeline.snapshot.TimelineScope
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class CanonicalChatSessionBindingTest {
    private val scope = TimelineScope("backend", "conversation", "agent")

    @Test fun transportFailureIsObservableWithoutCancellingViewModelOwner() = runTest {
        val session = mockk<CanonicalTimelineSession>()
        val transport = mockk<TimelineTransport>()
        val selection = TimelineEngineSelection(scope, TimelineSelectionGeneration(1), null)
        val fence = TimelineLiveFence(selection, TimelineRequestId("live"))
        val failure = IllegalStateException("transport disconnected")
        coEvery { session.open(null) } returns TimelineEngineOpen.Opened(selection)
        coEvery { session.beginLive(selection) } returns fence
        coEvery { session.close(selection) } returns Unit
        coEvery { transport.streamConversation(scope.conversationId) } throws failure
        val binding = CanonicalChatSessionBinding(session, transport, scope, backgroundScope)
        binding.open()
        runCurrent()
        assertSame(failure, binding.failure.value)
        assertTrue(checkNotNull(backgroundScope.coroutineContext[kotlinx.coroutines.Job]).isActive)
        coVerify(atLeast = 1) { session.close(selection) }
        binding.closeAndJoin()
    }

    @Test fun backendReplacementCancelsStreamAndRejectsOldBinding() = runTest {
        val configurations = kotlinx.coroutines.flow.MutableStateFlow("backend")
        val owner = com.letta.mobile.di.backendSessionOwner(backgroundScope, configurations, "backend")
        val session = mockk<CanonicalTimelineSession>()
        val transport = mockk<TimelineTransport>()
        val selection = TimelineEngineSelection(scope, TimelineSelectionGeneration(1), null)
        val fence = TimelineLiveFence(selection, TimelineRequestId("live"))
        val cancelled = CompletableDeferred<Unit>()
        coEvery { session.open(null) } returns TimelineEngineOpen.Opened(selection)
        coEvery { session.beginLive(selection) } returns fence
        coEvery { session.close(selection) } returns Unit
        coEvery { transport.streamConversation(scope.conversationId) } returns flow {
            try { awaitCancellation() } finally { cancelled.complete(Unit) }
        }
        val binding = CanonicalChatSessionBinding(session, transport, scope, owner)
        binding.open()
        configurations.value = "replacement"
        runCurrent()
        assertTrue(cancelled.isCompleted)
        assertTrue(runCatching { binding.loadOlder() }.isFailure)
        coVerify(exactly = 0) { session.loadOlder(any()) }
        binding.closeAndJoin()
    }

    @Test fun alreadyCancelledBackendDoesNotHangOpen() = runTest {
        val configurations = kotlinx.coroutines.flow.MutableStateFlow("replacement")
        val owner = com.letta.mobile.di.backendSessionOwner(backgroundScope, configurations, "backend")
        val session = mockk<CanonicalTimelineSession>()
        val transport = mockk<TimelineTransport>()
        val binding = CanonicalChatSessionBinding(session, transport, scope, owner)
        assertTrue(runCatching { binding.open() }.isFailure)
        coVerify(exactly = 0) { session.open(any()) }
        binding.closeAndJoin()
    }

    @Test fun disabledSessionNeverSubscribesOrReadsStore() = runTest {
        val store = mockk<TimelineBoundedStore>()
        val transport = mockk<TimelineTransport>()
        val session = CanonicalTimelineSession(store, transport, scope)
        val binding = CanonicalChatSessionBinding(session, transport, scope, backgroundScope)
        assertEquals(TimelineEngineOpen.Disabled, binding.open())
        binding.closeAndJoin()
        coVerify(exactly = 0) { transport.streamConversation(any()) }
    }

    @Test fun closingCancelsPendingHistoryAndReleasesSelection() = runTest {
        val session = mockk<CanonicalTimelineSession>()
        val transport = mockk<TimelineTransport>()
        val selection = TimelineEngineSelection(scope, TimelineSelectionGeneration(1), null)
        val fence = TimelineLiveFence(selection, TimelineRequestId("live"))
        val subscribed = CompletableDeferred<Unit>()
        val loading = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        coEvery { session.open(null) } returns TimelineEngineOpen.Opened(selection)
        coEvery { session.beginLive(selection) } returns fence
        coEvery { session.close(selection) } returns Unit
        coEvery { transport.streamConversation(scope.conversationId) } returns flow {
            subscribed.complete(Unit)
            awaitCancellation()
        }
        coEvery { session.loadOlder(selection) } coAnswers {
            assertTrue(subscribed.isCompleted)
            loading.complete(Unit)
            try { awaitCancellation() } finally { cancelled.complete(Unit) }
        }
        val binding = CanonicalChatSessionBinding(session, transport, scope, backgroundScope)
        binding.open()
        val request = async { runCatching { binding.loadOlder() } }
        runCurrent()
        assertTrue(loading.isCompleted)
        binding.closeAndJoin()
        assertTrue(cancelled.isCompleted)
        assertTrue(request.await().isFailure)
        coVerify(atLeast = 1) { session.close(selection) }
    }

    @Test fun doneRetainsTerminalUntilExplicitCloseAndIgnoresLaterFrames() = runTest {
        val session = mockk<CanonicalTimelineSession>()
        val transport = mockk<TimelineTransport>()
        val selection = TimelineEngineSelection(scope, TimelineSelectionGeneration(1), null)
        val fence = TimelineLiveFence(selection, TimelineRequestId("live"))
        coEvery { session.open(null) } returns TimelineEngineOpen.Opened(selection)
        coEvery { session.beginLive(selection) } returns fence
        coEvery { session.ingest(fence, TimelineStreamFrame.Done) } returns true
        coEvery { session.close(selection) } returns Unit
        coEvery { transport.streamConversation(scope.conversationId) } returns flow {
            emit(TimelineStreamFrame.Done)
            emit(TimelineStreamFrame.Heartbeat)
        }
        val binding = CanonicalChatSessionBinding(session, transport, scope, backgroundScope)
        binding.open()
        runCurrent()
        coVerify(exactly = 0) { session.close(any()) }
        coVerify(exactly = 0) { session.ingest(any(), TimelineStreamFrame.Heartbeat) }
        binding.closeAndJoin()
        coVerify(atLeast = 1) { session.close(selection) }
    }
}

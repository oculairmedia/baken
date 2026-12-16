package com.letta.mobile.runtime

import com.letta.mobile.data.timeline.CanonicalTimelineSession
import com.letta.mobile.data.timeline.TimelineEngineOpen
import com.letta.mobile.data.timeline.TimelineEngineSelection
import com.letta.mobile.data.timeline.TimelineMessageId
import kotlinx.coroutines.awaitCancellation
import com.letta.mobile.data.timeline.TimelineTransport
import com.letta.mobile.data.timeline.paging
import com.letta.mobile.data.timeline.snapshot.TimelineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.takeWhile
import com.letta.mobile.data.timeline.TimelineStreamFrame
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Owns transport jobs, not timeline policy. A replacement must closeAndJoin before opening. */
class CanonicalChatSessionBinding(
    val session: CanonicalTimelineSession,
    private val transport: TimelineTransport,
    private val timelineScope: TimelineScope,
    private val owner: CoroutineScope,
    private val onClose: () -> Unit = {},
) {
    private val lifecycle = Mutex()
    private val history = Mutex()
    private var lifetime: Job? = null
    private var selection: TimelineEngineSelection? = null
    private var closed = false
    private val mutableFailure = kotlinx.coroutines.flow.MutableStateFlow<Throwable?>(null)
    val failure: kotlinx.coroutines.flow.StateFlow<Throwable?> = mutableFailure

    suspend fun open(target: TimelineMessageId? = null): TimelineEngineOpen = lifecycle.withLock {
        check(!closed && lifetime == null) { "Binding is single-use" }
        val opened = CompletableDeferred<TimelineEngineOpen>()
        lifetime = owner.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                currentCoroutineContext().ensureActive()
                val result = session.open(target)
                if (result is TimelineEngineOpen.Opened) selection = result.selection
                opened.complete(result)
                if (result is TimelineEngineOpen.Opened) {
                    // Subscribe before requesting history; history and live merge through the shared mutex.
                    val fence = session.beginLive(result.selection)
                    transport.streamConversation(timelineScope.conversationId).takeWhile { frame ->
                        currentCoroutineContext().ensureActive()
                        check(session.ingest(fence, frame)) { "Live fence rejected; reopen after settlement" }
                        frame != TimelineStreamFrame.Done
                    }.collect {}
                    // Keep terminal ownership until the renderer acknowledges it or the scope closes.
                    awaitCancellation()
                }
            } catch (failure: Throwable) {
                opened.completeExceptionally(failure)
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                mutableFailure.value = failure
            } finally {
                withContext(NonCancellable) {
                    selection?.let { session.close(it) }
                    onClose()
                }
            }
        }
        lifetime?.invokeOnCompletion { failure ->
            if (failure != null) opened.completeExceptionally(failure)
        }
        try {
            opened.await()
        } catch (failure: Throwable) {
            lifetime?.cancel()
            throw failure
        }
    }

    fun paging() = session.paging(checkNotNull(selection))

    /** Serialize requests so two UI hints cannot supersede the same durable continuation. */
    suspend fun loadOlder() = history.withLock {
        coroutineScope {
            val result = CompletableDeferred<com.letta.mobile.data.timeline.TimelineEnginePageOutcome>()
            val activeLifetime = checkNotNull(lifetime)
            val task = CoroutineScope(owner.coroutineContext + activeLifetime).launch {
                try {
                    val active = checkNotNull(selection)
                    check(lifetime?.isActive == true && !closed)
                    result.complete(session.loadOlder(active))
                } catch (failure: Throwable) {
                    result.completeExceptionally(failure)
                }
            }
            val cancelWithSession = checkNotNull(lifetime).invokeOnCompletion { task.cancel() }
            task.invokeOnCompletion { failure -> if (failure != null) result.completeExceptionally(failure) }
            try { result.await() } finally {
                task.cancel()
                cancelWithSession.dispose()
            }
        }
    }

    suspend fun closeAndJoin() = lifecycle.withLock {
        closed = true
        withContext(NonCancellable) {
            lifetime?.cancelAndJoin()
            selection?.let { session.close(it) }
            selection = null
            onClose()
        }
    }
}

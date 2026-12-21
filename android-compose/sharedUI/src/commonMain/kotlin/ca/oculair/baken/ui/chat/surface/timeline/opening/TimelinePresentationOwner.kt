package ca.oculair.baken.ui.chat.surface.timeline.opening

import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.timeline.holdTimelinePresentation
import ca.oculair.baken.ui.chat.surface.timeline.cancelSupersededOpening
import ca.oculair.baken.ui.chat.surface.timeline.releaseOpeningPresentation
import ca.oculair.baken.ui.chat.surface.timeline.retainOpeningPresentation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** A selection generation may change without changing the conversation on screen. */
data class TimelineSelection(val conversation: ConversationId, val generation: Long)

/** The captured backend opener and its matching viewport binding. */
class TimelineOpening<P : Any>(
    val open: suspend CoroutineScope.() -> P,
    val bind: (P) -> Unit,
)

/**
 * Owns the opening job and the collector supplying visible rows. A same-chat replacement
 * retains the latter until publication, even if a third opening supersedes the second.
 * The platform binding captures its backend under the switch lock; actual opening runs outside it.
 */
abstract class TimelinePresentationOwner<P : Any>(private val scope: CoroutineScope) {
    private val switch = Mutex()
    private var selection: TimelineSelection? = null
    private var opening: Job? = null
    private var visible: Job? = null
    private var replace = false
    private val displayed = MutableStateFlow<P?>(null)
    val presentation: StateFlow<P?> = displayed

    protected abstract fun needsFreshCollection(current: P?): Boolean
    protected abstract fun isBound(current: P): Boolean
    protected abstract fun capture(conversation: ConversationId): TimelineOpening<P>
    protected abstract fun status(conversation: ConversationId, error: String?): P
    protected abstract fun close(value: P)
    protected abstract fun resetBinding()

    /** Force a new collection on the next selection, for retry or return to tail. */
    fun requestReplacement() {
        replace = true
    }

    /** Read the selection inside the mutex to avoid opening a generation superseded during cleanup. */
    suspend fun select(read: () -> TimelineSelection) {
        switch.withLock {
            val next = read()
            val force = replace.also { replace = false }
            val collecting = selection == next && opening?.isActive == true
            val fresh = needsFreshCollection(displayed.value)
            val restart = force || fresh
            if (collecting && !restart) return
            val retained = retainOpeningPresentation(
                displayed.value?.takeIf(::isBound), selection?.conversation?.value, next.conversation.value,
            )
            val retainedJob = visible.takeIf { retained != null }
            val previous = opening
            if (retained == null) stopLocked()
            val open = capture(next.conversation)
            selection = next
            if (retained == null) displayed.value = status(next.conversation, null)
            opening = openingJob(next.conversation, retainedJob, open)
            cancelSupersededOpening(previous, visible)
        }
        opening?.start()
    }

    private fun openingJob(conversation: ConversationId, retained: Job?, request: TimelineOpening<P>): Job =
        scope.launch(start = CoroutineStart.LAZY) {
            val job = coroutineContext[Job]
            val current = { opening === job }
            try {
                holdTimelinePresentation(
                    open = { request.open(this) },
                    isCurrent = current,
                    publish = { value ->
                        request.bind(value)
                        displayed.value = value
                        visible = job
                        releaseOpeningPresentation(retained)
                    },
                    close = { close(it) },
                )?.let { failure ->
                    displayed.value = status(conversation, failure.message ?: "Could not open conversation")
                }
            } finally {
                if (current()) releaseOpeningPresentation(retained)
            }
        }

    /** Join the opening and retained collectors before retiring the captured runtime. */
    suspend fun stop() = switch.withLock { stopLocked() }

    private suspend fun stopLocked() {
        selection = null
        val job = opening
        opening = null
        displayed.value = null
        resetBinding()
        job?.cancelAndJoin()
        releaseOpeningPresentation(visible)
        visible = null
    }

    /** Final disposal when the owning scope cannot launch any more work. */
    fun abandon() {
        selection = null
        opening?.cancel()
        visible?.cancel()
        visible = null
        opening = null
        displayed.value = null
        resetBinding()
    }
}

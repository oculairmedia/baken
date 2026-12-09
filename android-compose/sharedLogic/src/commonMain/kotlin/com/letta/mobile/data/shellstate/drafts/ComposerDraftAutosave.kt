package com.letta.mobile.data.shellstate.drafts

import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.shellstate.HostComposerDrafts
import com.letta.mobile.data.shellstate.ShellStateEditOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Keeps one conversation's composer draft on the host ([HostComposerDrafts]) while the person types, so a crash or a
 * reload brings it back. The composer's in-memory text stays the truth; this only mirrors it.
 *
 * Writes are debounced by [WRITE_DEBOUNCE_MS]: each keystroke restarts the wait, so a burst of typing is one write.
 *
 * Every local intent (an edit, a send, a clear) advances a generation counter, and a write goes out only if the
 * generation it was issued under is still the latest when its turn comes. Writes run one at a time, so a slower write
 * that started earlier always lands before a later one. Together that means a cleared or sent draft can never be
 * brought back by a save that was still waiting or in flight, and a send that succeeds after the person started the
 * next draft never wipes that next draft.
 */
class ComposerDraftAutosave(
    private val drafts: HostComposerDrafts,
    private val conversationId: ConversationId,
    private val scope: CoroutineScope,
) {
    private val generation = MutableStateFlow(INITIAL_GENERATION)
    private val writes = Mutex()
    private var pending: Job? = null

    /** Whether nothing was typed, sent or cleared yet: only then may a saved draft be restored into the composer. */
    val untouched: Boolean get() = generation.value == INITIAL_GENERATION

    /** The host's saved draft for this conversation, once its document is known; null when there is none. */
    suspend fun saved(): String? = drafts.saved(conversationId).first()

    /** The composer's text is now [text]: saved after the debounce, unless something newer happens first. */
    fun onTextChanged(text: String) {
        val issued = advance()
        pending = scope.launch {
            delay(WRITE_DEBOUNCE_MS)
            launchWrite(issued) { drafts.save(conversationId, text) }
        }
    }

    /**
     * The draft was taken by a send. Any save still waiting is dropped; the returned token goes to [onSendSucceeded]
     * once the send went out.
     */
    fun onSent(): Long = advance()

    /** The send that [onSent] returned [token] for went out: the saved draft is removed unless the person typed since. */
    fun onSendSucceeded(token: Long) = launchWrite(token) { drafts.clear(conversationId) }

    /** The draft was emptied without a send (a command consumed it): the saved draft is removed. */
    fun clear() {
        val issued = advance()
        launchWrite(issued) { drafts.clear(conversationId) }
    }

    /** Only the debounce wait is cancellable; a write that started runs to its end, so lock order stays intent order. */
    private fun advance(): Long {
        pending?.cancel()
        pending = null
        return generation.updateAndGet { it + 1 }
    }

    private fun launchWrite(issued: Long, write: suspend () -> ShellStateEditOutcome) {
        scope.launch { writeIfCurrent(issued, write) }
    }

    private suspend fun writeIfCurrent(issued: Long, write: suspend () -> ShellStateEditOutcome) {
        writes.withLock {
            if (generation.value != issued) return@withLock
            try {
                write()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // A failed write leaves the host's copy as it was; the next edit writes again.
            }
        }
    }

    /** Timing shared by every autosave: the debounce a burst of typing waits out before one write. */
    companion object {
        /** How long typing must pause before the draft is written to the host. */
        const val WRITE_DEBOUNCE_MS: Long = 250L

        private const val INITIAL_GENERATION = 0L
    }
}

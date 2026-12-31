package ca.oculair.baken.web.chat

import ca.oculair.baken.data.timeline.TimelineSyncEvent
import ca.oculair.baken.data.timeline.TimelineSyncLoop
import ca.oculair.baken.ui.chat.session.TimelineChatSession
import ca.oculair.baken.ui.chat.session.TimelineSyncLoopSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/** Releases the graph once the first messages are shown, or when loading them ends in any other way. */
internal class OpeningHistory(
    private val history: TimelineChatSession,
    private val settled: () -> Unit,
) : TimelineChatSession by history {
    constructor(loop: TimelineSyncLoop, settled: () -> Unit) : this(TimelineSyncLoopSession(loop), settled)

    override suspend fun hydrate() {
        try {
            coroutineScope {
                // Loading goes on after the messages are there (it looks for lost tool results); the lists need not wait.
                val shown = launch(start = CoroutineStart.UNDISPATCHED) {
                    history.events.first { it is TimelineSyncEvent.Hydrated }
                    settled()
                }
                history.hydrate()
                shown.cancel()
            }
        } finally {
            settled()
        }
    }

    companion object {
        /** Acquire before chip construction, but only for a port that has a page lifetime. */
        fun <T> open(binding: WebChatBinding, scope: CoroutineScope, construct: (() -> Unit) -> T): T {
            val owner = scope.coroutineContext.job
            val release = binding.beginHistory()
            val cleanup = owner.invokeOnCompletion { release() }
            val settle = { cleanup.dispose(); release() }
            return runCatching { construct(settle) }.onFailure { settle() }.getOrThrow()
        }
    }
}

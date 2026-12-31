package ca.oculair.baken.web.chat

import ca.oculair.baken.data.timeline.TimelineSyncLoop
import ca.oculair.baken.ui.chat.session.TimelineChatSession
import ca.oculair.baken.ui.chat.session.TimelineSyncLoopSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.job

/** Release the graph on completion of the first hydrate, including failure or cancellation. */
internal class OpeningHistory(
    private val history: TimelineChatSession,
    private val settled: () -> Unit,
) : TimelineChatSession by history {
    constructor(loop: TimelineSyncLoop, settled: () -> Unit) : this(TimelineSyncLoopSession(loop), settled)

    override suspend fun hydrate() {
        try {
            history.hydrate()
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

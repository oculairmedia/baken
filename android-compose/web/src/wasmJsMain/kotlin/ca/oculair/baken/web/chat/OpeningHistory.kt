package ca.oculair.baken.web.chat

import ca.oculair.baken.data.timeline.TimelineSyncLoop
import ca.oculair.baken.ui.chat.session.TimelineChatSession
import ca.oculair.baken.ui.chat.session.TimelineSyncLoopSession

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
}

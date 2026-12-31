package ca.oculair.baken.data.timeline.signals

import ca.oculair.baken.data.model.LettaMessage

/** Conversation-scoped transport events, retaining the host turn's identity. */
internal sealed interface TimelineTurnSignal {
    data class Started(val key: String) : TimelineTurnSignal
    data class Delta(val message: LettaMessage, val key: String) : TimelineTurnSignal
    data class Finished(val key: String, val clean: Boolean) : TimelineTurnSignal
    data object Reconnected : TimelineTurnSignal
}

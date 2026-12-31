package ca.oculair.baken.data.timeline.signals

/** Conversation-scoped transport events, retaining the host turn's identity. */
internal sealed interface TimelineTurnSignal<out T> {
    data class Started(val key: String) : TimelineTurnSignal<Nothing>
    data class Delta<T>(val message: T, val key: String) : TimelineTurnSignal<T>
    data class Finished(val key: String, val clean: Boolean) : TimelineTurnSignal<Nothing>
    data object Reconnected : TimelineTurnSignal<Nothing>
}

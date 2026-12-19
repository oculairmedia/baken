package ca.oculair.baken.data.stream

import ca.oculair.baken.data.model.LettaMessage

sealed interface SseFrame {
    data class Message(val message: LettaMessage) : SseFrame
    data class RawEvent(
        val event: String? = null,
        val data: String,
        val id: String? = null,
    ) : SseFrame
    data object Heartbeat : SseFrame
    data object Done : SseFrame
}

package ca.oculair.baken.data.timeline

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

internal actual val timelineIoDispatcher: CoroutineDispatcher = Dispatchers.Default

internal actual fun isTimelineNetworkFailure(t: Throwable): Boolean {
    val message = generateSequence(t) { it.cause }
        .mapNotNull(Throwable::message)
        .joinToString(" ")
        .lowercase()
    return NETWORK_FAILURE_MARKERS.any(message::contains)
}

private val NETWORK_FAILURE_MARKERS = listOf(
    "connection closed",
    "connection failed",
    "connection refused",
    "connection reset",
    "disconnected",
    "network error",
    "network request failed",
    "timed out",
    "timeout",
    "websocket closed",
    "websocket connection",
)

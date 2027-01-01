package ca.oculair.baken.data.timeline

expect class TimelineInstant

internal expect fun timelineNow(): TimelineInstant

internal expect fun timelineCurrentTimeMillis(): Long

expect fun parseTimelineInstant(value: String): TimelineInstant

internal fun parseTimelineInstantOrNull(value: String): TimelineInstant? =
    runCatching { parseTimelineInstant(value) }.getOrNull()

internal expect fun compareTimelineInstants(left: TimelineInstant, right: TimelineInstant): Int

internal expect fun timelineInstantDurationMillis(start: TimelineInstant, end: TimelineInstant): Long

internal expect fun newTimelineClientId(): String

/** Per-tab proof that this browser submitted the given scoped client message ID. */
internal expect fun queueReceipt(key: String, stamp: String?): String?

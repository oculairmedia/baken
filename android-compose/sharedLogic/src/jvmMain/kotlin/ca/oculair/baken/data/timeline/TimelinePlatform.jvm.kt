package ca.oculair.baken.data.timeline

import java.time.Instant
import java.util.UUID

actual typealias TimelineInstant = Instant

internal actual fun timelineNow(): TimelineInstant = Instant.now()

internal actual fun timelineCurrentTimeMillis(): Long = Instant.now().toEpochMilli()

actual fun parseTimelineInstant(value: String): TimelineInstant = Instant.parse(value)

internal actual fun parseTimelineInstantOrNull(value: String): TimelineInstant? =
    runCatching { Instant.parse(value) }.getOrNull()

internal actual fun compareTimelineInstants(left: TimelineInstant, right: TimelineInstant): Int =
    left.compareTo(right)

internal actual fun timelineInstantDurationMillis(start: TimelineInstant, end: TimelineInstant): Long =
    java.time.Duration.between(start, end).toMillis()

internal actual fun newTimelineClientId(): String = UUID.randomUUID().toString()

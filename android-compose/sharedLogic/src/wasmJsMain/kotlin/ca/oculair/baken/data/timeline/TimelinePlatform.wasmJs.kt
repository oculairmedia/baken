package ca.oculair.baken.data.timeline

import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Instant

actual typealias TimelineInstant = Instant

internal actual fun timelineNow(): TimelineInstant = Clock.System.now()

internal actual fun timelineCurrentTimeMillis(): Long = Clock.System.now().toEpochMilliseconds()

actual fun parseTimelineInstant(value: String): TimelineInstant = Instant.parse(value)

internal actual fun compareTimelineInstants(left: TimelineInstant, right: TimelineInstant): Int =
    left.compareTo(right)

internal actual fun timelineInstantDurationMillis(start: TimelineInstant, end: TimelineInstant): Long =
    (end - start).inWholeMilliseconds

internal actual fun newTimelineClientId(): String {
    val random = Random.Default
    return listOf(4, 2, 2, 2, 6)
        .joinToString("-") { group ->
            buildString(group * 2) {
                repeat(group) {
                    append(random.nextInt(0, 256).toString(16).padStart(2, '0'))
                }
            }
        }
}

internal actual fun queueReceipt(key: String, stamp: String?): String? = js("""(() => {
    try {
        const name = 'baken.queued.' + key;
        if (stamp !== null) sessionStorage.setItem(name, stamp);
        return sessionStorage.getItem(name);
    } catch (_) { return null; }
})()""")

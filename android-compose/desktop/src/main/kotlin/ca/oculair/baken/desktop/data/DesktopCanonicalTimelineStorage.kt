package ca.oculair.baken.desktop.data

import ca.oculair.baken.data.timeline.CanonicalTimelineCoordinator
import ca.oculair.baken.data.timeline.TimelineDurableCheckpoint
import ca.oculair.baken.data.timeline.TimelineDurableCheckpointCodec
import ca.oculair.baken.data.timeline.TimelineTransport
import java.nio.file.Path

/** Construction performs no disk IO and does not acquire a conversation. */
fun createDesktopCanonicalTimelineCoordinator(
    ledgerDirectory: Path,
    transport: TimelineTransport,
): CanonicalTimelineCoordinator {
    val codec = object : DesktopTimelineCheckpointCodec {
        override fun encode(value: TimelineDurableCheckpoint): ByteArray = TimelineDurableCheckpointCodec.encode(value)
        override fun decode(bytes: ByteArray): TimelineDurableCheckpoint = TimelineDurableCheckpointCodec.decode(bytes)
    }
    return CanonicalTimelineCoordinator(DesktopTimelineBoundedStore(ledgerDirectory, codec), transport)
}

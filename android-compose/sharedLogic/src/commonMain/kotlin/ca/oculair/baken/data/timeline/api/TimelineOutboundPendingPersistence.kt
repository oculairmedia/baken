package ca.oculair.baken.data.timeline.api

import ca.oculair.baken.data.timeline.PendingLocalScope
import ca.oculair.baken.data.timeline.PendingLocalStore

/** Persistence and the backend/agent scope owning every optimistic row from this sender. */
internal class TimelineOutboundPendingPersistence(
    val store: PendingLocalStore,
    val scope: PendingLocalScope,
)

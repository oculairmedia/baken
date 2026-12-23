package ca.oculair.baken.data.controller.node.iroh.feed.history

internal const val FEED_HISTORY_PENDING_REASON = "feed_history_pending"

internal object FeedHistoryPendingObservation : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    object Key : kotlin.coroutines.CoroutineContext.Key<FeedHistoryPendingObservation>
}

package ca.oculair.baken.data.transport.api

import kotlinx.coroutines.Job

private tailrec fun RuntimeTurnEventSource.tap(): ChannelTurnEventTap? = when (this) {
    is ChannelTurnEventTap -> this
    is AttachedFeeds -> events.tap()
    else -> null
}

internal actual fun RuntimeTurnEventSource.reportFeedTurns(reporter: Job, records: List<HostTurnRecord>) {
    tap()?.reportOwnedTurns(reporter, records) ?: reportHostTurns(records)
}

internal actual fun RuntimeTurnEventSource.retireFeedTurns(reporter: Job) {
    tap()?.retireOwnedTurns(reporter)
}

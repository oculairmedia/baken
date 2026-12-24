package ca.oculair.baken.data.transport.api

import kotlinx.coroutines.Job

internal actual fun RuntimeTurnEventSource.reportFeedTurns(reporter: Job, records: List<HostTurnRecord>) = reportHostTurns(records)

internal actual fun RuntimeTurnEventSource.retireFeedTurns(reporter: Job) = Unit

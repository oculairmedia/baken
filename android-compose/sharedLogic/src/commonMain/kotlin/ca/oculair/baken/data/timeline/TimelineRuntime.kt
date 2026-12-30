package ca.oculair.baken.data.timeline

import kotlinx.coroutines.CoroutineDispatcher

internal expect val timelineIoDispatcher: CoroutineDispatcher

internal expect fun isTimelineNetworkFailure(t: Throwable): Boolean

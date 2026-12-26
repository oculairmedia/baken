package ca.oculair.baken.data.timeline

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

actual val timelineIoDispatcher: CoroutineDispatcher = Dispatchers.Default

internal actual fun isTimelineNetworkFailure(t: Throwable): Boolean = false

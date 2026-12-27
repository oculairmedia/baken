package ca.oculair.baken.data.timeline

import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

internal actual val timelineIoDispatcher: CoroutineDispatcher = Dispatchers.IO

internal actual fun isTimelineNetworkFailure(t: Throwable): Boolean = t is IOException

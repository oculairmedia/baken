package ca.oculair.baken.data.timeline

import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

actual val timelineIoDispatcher: CoroutineDispatcher = Dispatchers.IO

internal actual fun isTimelineNetworkFailure(t: Throwable): Boolean = t is IOException

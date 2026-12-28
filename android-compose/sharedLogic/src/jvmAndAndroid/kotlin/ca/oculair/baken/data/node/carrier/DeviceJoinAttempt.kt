package ca.oculair.baken.data.node.carrier

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

internal const val DEVICE_JOIN_ATTEMPT_MS = 30_000L

internal class DeviceJoinAttempt : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<DeviceJoinAttempt>

    val active = CompletableDeferred<Unit>()
}

internal suspend fun withinDeviceJoinAttempt(exchange: suspend () -> String): String = coroutineScope {
    val attempt = DeviceJoinAttempt()
    val result = async(attempt) { exchange() }
    val settled = withTimeoutOrNull(DEVICE_JOIN_ATTEMPT_MS) {
        select {
            result.onAwait { false }
            attempt.active.onAwait { true }
        }
    }
    if (settled == null) {
        result.cancel()
        "PENDING"
    } else {
        result.await()
    }
}

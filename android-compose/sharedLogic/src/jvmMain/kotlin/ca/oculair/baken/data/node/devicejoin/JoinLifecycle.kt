package ca.oculair.baken.data.node.devicejoin

import ca.oculair.baken.data.node.carrier.DEVICE_JOIN_ATTEMPT_MS
import ca.oculair.baken.data.node.carrier.DeviceJoinAttempt
import ca.oculair.baken.data.node.carrier.DeviceJoinChannel
import ca.oculair.baken.data.node.carrier.DeviceJoinWireFailure
import ca.oculair.baken.data.node.core.device.JoinDenied
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

internal class JoinLifecycle(
    val onActive: () -> Unit,
    val onClose: () -> Unit,
    val finish: suspend () -> Unit = {},
    val prepare: suspend () -> Unit = {},
)

internal suspend fun runDeviceJoin(
    wire: DeviceJoinChannel,
    shell: String,
    lifecycle: JoinLifecycle,
    negotiate: suspend () -> Unit,
): String = coroutineScope {
    if (wire.peer != shell) {
        wire.close()
        return@coroutineScope "CONFLICT"
    }
    val lost = async { wire.awaitClosed() }
    val exchange = async { exchangeOutcome(negotiate) }
    try {
        val attempt = currentCoroutineContext()[DeviceJoinAttempt]
        val result = awaitJoinOutcome(attempt) {
            select {
                lost.onAwait { "PENDING" }
                exchange.onAwait { it ?: "ACTIVE" }
            }
        }
        if (result != "ACTIVE") return@coroutineScope result
        currentCoroutineContext().ensureActive()
        if (lost.isCompleted) return@coroutineScope "PENDING"
        // The acknowledgement is through: a slow core start no longer counts against the attempt.
        attempt?.active?.complete(Unit)
        lifecycle.prepare()
        currentCoroutineContext().ensureActive()
        if (lost.isCompleted) return@coroutineScope "PENDING"
        try { lifecycle.onActive() } catch (refusal: JoinDenied) { return@coroutineScope refusal.outcome }
        try { lifecycle.finish() } catch (_: DeviceJoinWireFailure) { return@coroutineScope DEVICE_DISCONNECTED }
        lost.await()
        DEVICE_DISCONNECTED
    } finally {
        exchange.cancel()
        try { lifecycle.onClose() } finally { wire.close() }
        lost.cancel()
    }
}

private suspend fun exchangeOutcome(negotiate: suspend () -> Unit): String? = try {
    negotiate()
    currentCoroutineContext().ensureActive()
    null
} catch (refusal: JoinDenied) {
    refusal.outcome
} catch (failure: DeviceJoinWireFailure) {
    if (failure.malformed || failure.oversized) "UNSUPPORTED" else "PENDING"
}

private suspend fun awaitJoinOutcome(attempt: DeviceJoinAttempt?, race: suspend () -> String): String =
    if (attempt != null) race() else withTimeoutOrNull(DEVICE_JOIN_ATTEMPT_MS) { race() } ?: "PENDING"

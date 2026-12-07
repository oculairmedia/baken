package com.letta.mobile.data.push

import com.letta.mobile.util.Telemetry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/** Keeps callback order and owns work after the connector unbinds its short-lived service. */
class PushCallbackQueue {
    private val callbacks = Channel<suspend () -> Unit>(CAPACITY)

    fun start(scope: CoroutineScope) {
        scope.launch { for (event in callbacks) receive(event) }
    }

    fun enqueue(dispatch: suspend () -> Unit) {
        if (callbacks.trySend(dispatch).isFailure) Telemetry.event("WebPush", "callbackOverflow")
    }

    private suspend fun receive(event: suspend () -> Unit) {
        try {
            event()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            Telemetry.event("WebPush", "callbackFailed")
        }
    }

    private companion object {
        const val CAPACITY = 64
    }
}

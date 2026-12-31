package ca.oculair.baken.data.pairing.journey.approve

import ca.oculair.baken.data.pairing.join.NearbyJoinAdminWire
import ca.oculair.baken.data.transport.ServerFrame
import ca.oculair.baken.data.transport.api.IChannelTransport
import kotlin.time.Duration
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal suspend fun JoinRequestWatcher.watchConnected(transport: IChannelTransport) {
    val features = transport.hostCapabilities
    if (NearbyJoinAdminWire.CAPABILITY !in features) return
    unsupported = false
    try {
        if (NearbyJoinAdminWire.PUSH_CAPABILITY in features) {
            watchPushes(transport.events.mapNotNull { frame ->
                if (frame is ServerFrame.Unknown && frame.type == NearbyJoinAdminWire.PUSH_FRAME) Unit else null
            })
        } else {
            watch()
        }
    } finally {
        dropEnded(connected = false)
    }
}

/** Subscribe before the snapshot; keep a pending invalidation while a claim or decision is in flight. */
internal suspend fun JoinRequestWatcher.watchPushes(pushes: Flow<Unit>) = coroutineScope {
    val changes = Channel<Unit>(Channel.CONFLATED)
    val subscription = launch(start = CoroutineStart.UNDISPATCHED) {
        pushes.collect { changes.trySend(Unit) }
    }
    try {
        followRequests(changes)
    } finally {
        subscription.cancel()
    }
}

/** Looks once, then again after each decision, after each of [changes], and after a read that failed. */
private suspend fun JoinRequestWatcher.followRequests(changes: Channel<Unit>) {
    var retry = interval
    awaitNoCard()
    while (lookOnce()) {
        // After a decision, look again at once: another request may have waited behind this one without a new push.
        if (card.value.open()) awaitDecision() else retry = awaitChange(changes, retry)
        awaitNoCard()
    }
}

/**
 * Waits for the next of [changes], and returns the pause to use after the next failure. A read that failed may have
 * hidden a request whose push will not come twice, so then the wait ends after [retry] at the latest.
 */
private suspend fun JoinRequestWatcher.awaitChange(changes: Channel<Unit>, retry: Duration): Duration {
    if (lastFailure == null) {
        changes.receive()
        return interval
    }
    withTimeoutOrNull(retry) { changes.receive() }
    return minOf(retry * 2, JoinRequestWatcher.IDLE_INTERVAL)
}

private suspend fun JoinRequestWatcher.awaitNoCard() {
    card.first { it == JoinRequestCard.None }
}

private suspend fun JoinRequestWatcher.awaitDecision() {
    while (card.value.open()) {
        delay(interval)
        dropEnded()
    }
}

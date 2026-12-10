package com.letta.mobile.data.voice.backend.legacy

import com.letta.mobile.data.voice.backend.port.BackendCall
import com.letta.mobile.data.voice.backend.wire.BackendEndReason
import com.letta.mobile.data.voice.backend.wire.BackendEvent
import com.letta.mobile.data.voice.backend.wire.BackendEventType
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow

/** A backend call the test scripts: [push] is the plugin speaking, [sent] is everything the host wrote. */
internal class FakeBackendCall(
    override val extensions: Set<String> = setOf("tools", "playback_feedback", "barge_in_resume"),
) : BackendCall {
    private val incoming = Channel<BackendEvent>(Channel.UNLIMITED)

    /** What the host sent, in order. */
    val sent = CopyOnWriteArrayList<BackendEvent>()

    @Volatile var closed = false
        private set

    override val events: Flow<BackendEvent> = incoming.receiveAsFlow()

    override suspend fun send(event: BackendEvent) {
        sent += event
    }

    override suspend fun end(reason: BackendEndReason) {
        sent += BackendEvent(type = BackendEventType.END, reason = reason)
    }

    override fun close() {
        closed = true
        incoming.close()
    }

    fun push(event: BackendEvent) {
        incoming.trySend(event)
    }
}

/** A clock that advances one millisecond per reading, so stamps are distinct and ordered. */
internal class TickClock {
    private var now = 0L

    fun tick(): Long = now++
}

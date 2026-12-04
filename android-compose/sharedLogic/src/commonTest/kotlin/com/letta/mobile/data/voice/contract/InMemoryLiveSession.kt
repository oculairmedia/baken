package com.letta.mobile.data.voice.contract

import com.letta.mobile.data.voice.host.v2.base.VoiceCallId
import com.letta.mobile.data.voice.host.v2.live.ClientEndReason
import com.letta.mobile.data.voice.host.v2.live.LiveEvent
import com.letta.mobile.data.voice.host.v2.live.LiveEventType
import com.letta.mobile.data.voice.host.v2.live.LiveSession
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow

/** A [LiveSession] that talks to a test instead of a stream; the reference implementation the contract spec is run against. */
internal class InMemoryLiveSession(override val callId: VoiceCallId = VoiceCallId("call-1")) : LiveSession {
    private val inbound = Channel<LiveEvent>(Channel.UNLIMITED)
    private val wire = mutableListOf<LiveEvent>()
    private var endSent = false

    override val events: Flow<LiveEvent> = inbound.receiveAsFlow()

    override suspend fun send(event: LiveEvent) {
        wire += event
    }

    override suspend fun end(reason: ClientEndReason) {
        if (endSent) return
        endSent = true
        send(LiveEvent(type = LiveEventType.END, reason = reason.wire))
    }

    /** The host's side: [event] arrives; a `voice.ended` event also finishes the stream. */
    suspend fun deliver(event: LiveEvent) {
        inbound.send(event)
        if (event.type == LiveEventType.ENDED) inbound.close()
    }

    /** The connection drops. */
    fun drop() {
        inbound.close()
    }

    /** What the client has sent. */
    fun sent(): List<LiveEvent> = wire.toList()
}

/** Harness over [InMemoryLiveSession]. */
internal class InMemoryLiveSessionHarness : LiveSessionHarness {
    private val memory = InMemoryLiveSession()
    override val session: LiveSession = memory
    override suspend fun hostSends(event: LiveEvent) = memory.deliver(event)
    override fun sent(): List<LiveEvent> = memory.sent()
    override suspend fun hostDisconnects() = memory.drop()
}

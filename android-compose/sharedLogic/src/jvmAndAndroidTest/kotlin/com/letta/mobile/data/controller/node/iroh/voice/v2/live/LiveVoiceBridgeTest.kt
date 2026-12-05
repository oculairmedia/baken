package com.letta.mobile.data.controller.node.iroh.voice.v2.live

import com.letta.mobile.data.voice.host.HostVoiceErrorCode
import com.letta.mobile.data.voice.host.v2.base.VoiceCallId
import com.letta.mobile.data.voice.host.v2.live.ClientEndReason
import com.letta.mobile.data.voice.host.v2.live.LiveEvent
import com.letta.mobile.data.voice.host.v2.live.LiveEventType
import com.letta.mobile.data.voice.host.v2.live.LiveSession
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/** A host-side session that records what the bridge hands it and emits what the test pushes. */
private class RecordingSession : LiveSession {
    private val out = Channel<LiveEvent>(Channel.UNLIMITED)
    val received = CopyOnWriteArrayList<LiveEvent>()

    @Volatile var ended = false
        private set

    override val callId: VoiceCallId = VoiceCallId("call-1")
    override val events: Flow<LiveEvent> = out.consumeAsFlow()

    override suspend fun send(event: LiveEvent) {
        received += event
        if (event.type == LiveEventType.END) end()
    }

    override suspend fun end(reason: ClientEndReason) {
        if (ended) return
        ended = true
        out.trySend(LiveEvent(type = LiveEventType.ENDED, reason = "client_end"))
        out.close()
    }

    fun emit(event: LiveEvent) {
        out.trySend(event)
    }
}

private fun CoroutineScope.serve(bridge: LiveVoiceBridge, lane: Channel<String>, written: Channel<String>): Job =
    launch { bridge.serve(lane.consumeAsFlow()) { written.send(it) } }

private suspend fun Channel<String>.nextEvent(): LiveEvent =
    withTimeout(TIMEOUT_MS) { requireNotNull(LiveVoiceBridge.decode(receive())) }

/** The bridge between the live stream's frames and the host's session. */
internal class LiveVoiceBridgeTest : FunSpec({
    test("a client frame reaches the session and a session event is written as one frame") {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val session = RecordingSession()
            val lane = Channel<String>(Channel.UNLIMITED)
            val written = Channel<String>(Channel.UNLIMITED)
            val serving = scope.serve(LiveVoiceBridge(session), lane, written)
            session.emit(LiveEvent(type = LiveEventType.SESSION_CREATED))
            written.nextEvent().type shouldBe LiveEventType.SESSION_CREATED
            lane.send(LiveVoiceBridge.encode(micAudio(2)))
            lane.send(LiveVoiceBridge.encode(LiveEvent(type = LiveEventType.END)))
            written.nextEvent().type shouldBe LiveEventType.ENDED
            withTimeout(TIMEOUT_MS) { serving.join() }
            session.received.map { it.type } shouldBe listOf(LiveEventType.AUDIO_APPEND, LiveEventType.END)
        } finally {
            scope.cancel()
        }
    }
    test("a frame that is not a live event is answered with voice.invalid_request and the call goes on") {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val session = RecordingSession()
            val lane = Channel<String>(Channel.UNLIMITED)
            val written = Channel<String>(Channel.UNLIMITED)
            scope.serve(LiveVoiceBridge(session), lane, written)
            lane.send("{not json")
            written.nextEvent().error?.code shouldBe HostVoiceErrorCode.INVALID_REQUEST.wire
            lane.send("""{"type":"session.teleported"}""")
            lane.send(LiveVoiceBridge.encode(LiveEvent(type = LiveEventType.END)))
            written.nextEvent().type shouldBe LiveEventType.ENDED
            session.received.first().type shouldBe LiveEventType.UNKNOWN
        } finally {
            scope.cancel()
        }
    }
    test("the lane ending ends the call") {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val session = RecordingSession()
            val lane = Channel<String>(Channel.UNLIMITED)
            val written = Channel<String>(Channel.UNLIMITED)
            val serving = scope.serve(LiveVoiceBridge(session), lane, written)
            lane.close()
            withTimeout(TIMEOUT_MS) { serving.join() }
            session.ended shouldBe true
        } finally {
            scope.cancel()
        }
    }
})

private const val TIMEOUT_MS = 3_000L

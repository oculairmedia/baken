package com.letta.mobile.data.controller.node.iroh.voice.v2.live

import com.letta.mobile.data.controller.node.iroh.voice.v2.core.VoiceV2Refusal
import com.letta.mobile.data.serialization.LettaJson
import com.letta.mobile.data.voice.host.HostVoiceErrorCode
import com.letta.mobile.data.voice.host.v2.live.CallEndReason
import com.letta.mobile.data.voice.host.v2.live.LiveError
import com.letta.mobile.data.voice.host.v2.live.LiveEvent
import com.letta.mobile.data.voice.host.v2.live.LiveEventType
import com.letta.mobile.data.voice.host.v2.live.LiveSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.serialization.SerializationException

/**
 * Pumps one call's frames between a transport lane and the host's [LiveSession]: each incoming frame (one Realtime-shaped JSON
 * event, the payload of the `/letta/voice-live/1` stream) is decoded and sent to the session, and each session event is encoded
 * and handed to [write]. A frame that is not a live event is answered with an `error` event (`voice.invalid_request`) and the
 * call goes on; an event the session refuses ends the call with that refusal's code. The call ends when the session's events end
 * (the last is `voice.ended`) or when the lane's frames end, which ends the session.
 *
 * The lane is whatever carries the frames (a dedicated Iroh stream, an in-process pipe in tests): the bridge knows no transport,
 * address or device.
 */
internal class LiveVoiceBridge(private val session: LiveSession) {
    /** Serves the call to its end. */
    suspend fun serve(incoming: Flow<String>, write: suspend (String) -> Unit) = coroutineScope {
        val reading = launch {
            try {
                incoming.collect { frame -> handle(frame, write) }
            } finally {
                session.end()
            }
        }
        try {
            session.events.collect { event -> write(encode(event)) }
        } finally {
            reading.cancel()
        }
    }

    private suspend fun handle(frame: String, write: suspend (String) -> Unit) {
        val event = decode(frame) ?: return write(encode(errorEvent(HostVoiceErrorCode.INVALID_REQUEST.wire)))
        try {
            session.send(event)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (refusal: VoiceV2Refusal) {
            write(encode(errorEvent(refusal.wire)))
            write(encode(LiveEvent(type = LiveEventType.ENDED, reason = CallEndReason.ERROR.wire)))
            session.end()
        }
    }

    internal companion object {
        /** [frame] as a live event, or null when it is not one. */
        fun decode(frame: String): LiveEvent? = try {
            LettaJson.wire.decodeFromString(LiveEvent.serializer(), frame)
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }

        /** [event] as one frame. */
        fun encode(event: LiveEvent): String = LettaJson.wire.encodeToString(LiveEvent.serializer(), event)

        private fun errorEvent(code: String) = LiveEvent(type = LiveEventType.ERROR, error = LiveError(code = code))
    }
}

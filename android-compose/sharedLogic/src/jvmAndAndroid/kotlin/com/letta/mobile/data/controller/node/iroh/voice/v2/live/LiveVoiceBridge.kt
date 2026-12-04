package com.letta.mobile.data.controller.node.iroh.voice.v2.live

import com.letta.mobile.data.controller.node.iroh.voice.v2.core.VoiceV2Refusal
import com.letta.mobile.data.voice.VoiceErrorCode
import com.letta.mobile.data.voice.host.v2.live.LiveVoiceWire
import com.letta.mobile.data.voice.live.LiveVoiceCommand
import com.letta.mobile.data.voice.live.LiveVoiceEvent
import com.letta.mobile.data.voice.live.LiveVoiceSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject

/**
 * Pumps one call's frames between a transport lane and a [LiveVoiceSession]: each [incoming] JSON frame is decoded
 * by [LiveVoiceWire] and sent as a command, and each session event is encoded and handed to [write]. A frame that is
 * not a known command is answered with an `error` event (`rejected`) and the call goes on; a command the session
 * refuses ends the call with that refusal's voice code. The call ends when the session's events end (the final frame is
 * [LiveVoiceEvent.Ended]) or when the lane's frames end, which closes the session.
 *
 * The lane is whatever carries the frames (a dedicated Iroh stream, an in-process pipe in tests): the bridge knows no
 * transport, address or device.
 */
internal class LiveVoiceBridge(private val session: LiveVoiceSession) {
    /** Serves the call to its end. */
    suspend fun serve(incoming: Flow<JsonObject>, write: suspend (JsonObject) -> Unit) = coroutineScope {
        val reading: Job = launch {
            try {
                incoming.collect { frame -> handle(frame, write) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } finally {
                session.close()
            }
        }
        try {
            session.events.collect { event -> write(LiveVoiceWire.encode(event)) }
        } finally {
            reading.cancel()
            session.close()
        }
    }

    private suspend fun handle(frame: JsonObject, write: suspend (JsonObject) -> Unit) {
        val command: LiveVoiceCommand = LiveVoiceWire.decodeCommand(frame)
            ?: return write(LiveVoiceWire.encode(LiveVoiceEvent.Error(VoiceErrorCode.REJECTED)))
        try {
            session.send(command)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (refusal: VoiceV2Refusal) {
            write(LiveVoiceWire.encode(LiveVoiceEvent.Error(refusal.code.voiceCode)))
            write(LiveVoiceWire.encode(LiveVoiceEvent.Ended))
            session.close()
        }
    }
}

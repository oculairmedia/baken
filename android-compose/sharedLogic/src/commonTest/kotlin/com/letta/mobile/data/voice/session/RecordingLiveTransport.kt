package com.letta.mobile.data.voice.session

import com.letta.mobile.data.voice.host.client.HostVoiceLink
import com.letta.mobile.data.voice.host.client.HostVoiceReply
import com.letta.mobile.data.voice.host.client.LiveVoiceStream
import com.letta.mobile.data.voice.host.v2.base.HostVoiceV2Wire
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

internal class RecordingLiveTransport : HostVoiceLink {
    override val hostCapabilities = setOf(HostVoiceV2Wire.CAPABILITY)
    val opens = mutableListOf<String>()
    val starts = mutableListOf<JsonObject>()
    val sent = mutableListOf<String>()
    private val inbound = Channel<String>(Channel.UNLIMITED)

    fun receive(frame: String) { check(inbound.trySend(frame).isSuccess) }

    override fun stream(method: String, params: JsonObject) = emptyFlow<JsonObject>()

    override suspend fun call(method: String, params: JsonObject): HostVoiceReply {
        opens += method
        if (method == HostVoiceV2Wire.LIVE_START) starts += params
        return HostVoiceReply(true, Json.parseToJsonElement(
            """{"call_id":"call-1","conversation_id":"c1","agent_id":"agent-1","transport":{"audio_format":"opus"}}""",
        ))
    }

    override suspend fun openLiveStream(alpn: String): LiveVoiceStream {
        opens += alpn
        return object : LiveVoiceStream {
            override val frames = inbound.receiveAsFlow()
            override suspend fun send(frame: String) { sent += frame }
            override suspend fun close() { inbound.close() }
        }
    }
}

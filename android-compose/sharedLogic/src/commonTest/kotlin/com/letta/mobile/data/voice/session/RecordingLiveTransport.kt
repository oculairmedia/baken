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

/** A host link that admits every call and hands out live streams the test feeds; each stream has its own frames. */
internal class RecordingLiveTransport : HostVoiceLink {
    override val hostCapabilities = setOf(HostVoiceV2Wire.CAPABILITY)
    val opens = mutableListOf<String>()
    val starts = mutableListOf<JsonObject>()
    val sent = mutableListOf<String>()

    /** Every admin call with its params, in order. */
    val calls = mutableListOf<Pair<String, JsonObject>>()
    private var inbound = Channel<String>(Channel.UNLIMITED)
    private var unused = true

    /** Delivers [frame] on the most recently opened stream (or the first one, before it opens). */
    fun receive(frame: String) { check(inbound.trySend(frame).isSuccess) }

    override fun stream(method: String, params: JsonObject) = emptyFlow<JsonObject>()

    override suspend fun call(method: String, params: JsonObject): HostVoiceReply {
        opens += method
        calls += method to params
        if (method == HostVoiceV2Wire.LIVE_START) starts += params
        return HostVoiceReply(true, Json.parseToJsonElement(
            """{"call_id":"call-1","conversation_id":"c1","agent_id":"agent-1","transport":{"audio_format":"opus"}}""",
        ))
    }

    override suspend fun openLiveStream(alpn: String): LiveVoiceStream {
        opens += alpn
        if (!unused) inbound = Channel(Channel.UNLIMITED)
        unused = false
        val frames = inbound
        return object : LiveVoiceStream {
            override val frames = frames.receiveAsFlow()
            override suspend fun send(frame: String) { sent += frame }
            override suspend fun close() { frames.close() }
        }
    }
}

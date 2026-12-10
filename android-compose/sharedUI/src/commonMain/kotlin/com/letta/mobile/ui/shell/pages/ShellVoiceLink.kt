package com.letta.mobile.ui.shell.pages

import com.letta.mobile.data.transport.api.IChannelTransport
import com.letta.mobile.data.voice.host.client.HostVoiceLink
import com.letta.mobile.data.voice.host.client.HostVoiceReply
import com.letta.mobile.data.transport.ServerFrame
import com.letta.mobile.data.voice.host.v2.base.HostVoiceV2Wire
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.JsonObject

/**
 * The host voice link over the session's channel transport: one Iroh `admin_rpc` per request, and
 * a streamed `admin_rpc` for synthesis, as the provider and model routes are called.
 */
internal fun channelVoiceLink(transport: IChannelTransport): HostVoiceLink = object : HostVoiceLink {
    override val hostCapabilities: Set<String> get() = transport.hostCapabilities

    override val devicePushes: Flow<JsonObject> = transport.events
        .filterIsInstance<ServerFrame.Unknown>()
        .filter { it.type == HostVoiceV2Wire.DEVICE_FRAME_TYPE }
        .map { it.raw }

    override suspend fun openLiveStream(alpn: String) = transport.openLiveVoiceStream(alpn)

    override suspend fun call(method: String, params: JsonObject): HostVoiceReply {
        val response = transport.adminRpc(method = method, path = "", body = params.toString())
        return HostVoiceReply(response.success, response.result, response.error)
    }

    override fun stream(method: String, params: JsonObject): Flow<JsonObject> = transport.adminRpcStream(method, params)
}

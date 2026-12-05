package com.letta.mobile.data.controller.node.iroh.voice

import com.letta.mobile.data.controller.node.iroh.AdminRpcRequestContext
import com.letta.mobile.data.controller.node.iroh.AdminRpcRouter
import com.letta.mobile.data.controller.node.iroh.AdminRpcRoutes
import com.letta.mobile.data.controller.node.iroh.IrohPeerCapabilities
import com.letta.mobile.data.controller.node.iroh.adminError
import com.letta.mobile.data.controller.node.iroh.hostWireJson
import com.letta.mobile.data.controller.node.iroh.voice.v2.device.ActiveVoiceDevices
import com.letta.mobile.data.serialization.LettaJson
import com.letta.mobile.data.voice.host.v2.DeviceSelectRequest
import com.letta.mobile.data.voice.host.v2.DeviceState
import com.letta.mobile.data.voice.host.v2.base.HostVoiceV2ErrorCode
import com.letta.mobile.data.voice.host.v2.base.HostVoiceV2Wire
import kotlinx.serialization.SerializationException

/** Registers device operations without advertising the still-incomplete v2 endpoint. */
internal class VoiceV2DeviceRoutes : AdminRpcRoutes {
    private val devices = ActiveVoiceDevices()

    override fun register(router: AdminRpcRouter) {
        router.registerScoped(HostVoiceV2Wire.DEVICE_STATE) { _, context -> state(context.voicePeer(IrohPeerCapabilities.CHAT_READ)) }
        router.registerScoped(HostVoiceV2Wire.DEVICE_SELECT) { params, context ->
            val peer = context.voicePeer(IrohPeerCapabilities.CHAT_SEND)
            val request = try {
                params?.let { LettaJson.wire.decodeFromJsonElement(DeviceSelectRequest.serializer(), it) }
                    ?: DeviceSelectRequest()
            } catch (_: SerializationException) {
                adminError("invalid_request")
            }
            devices.select(peer, request.takeover) ?: adminError(HostVoiceV2ErrorCode.STANDBY.wire)
            state(peer)
        }
        router.registerScoped(HostVoiceV2Wire.DEVICE_RELEASE) { _, context ->
            val peer = context.voicePeer(IrohPeerCapabilities.CHAT_SEND)
            devices.release(peer)
            state(peer)
        }
    }

    private fun state(peer: String) = hostWireJson(DeviceState.serializer(), DeviceState(devices.stand(peer)))

    private fun AdminRpcRequestContext.voicePeer(capability: String): String = authenticatedEndpointId
        ?.takeIf { authenticated && pairedDevice && it.isNotBlank() }
        ?.takeIf { capability in grantedCapabilities }
        ?: adminError("forbidden")
}

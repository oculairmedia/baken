package ca.oculair.baken.data.controller.node.iroh.voice.v2.device

import ca.oculair.baken.data.controller.node.iroh.AdminRpcRouter
import ca.oculair.baken.data.controller.node.iroh.AdminRpcRoutes
import ca.oculair.baken.data.controller.node.iroh.IrohPeerCapabilities
import ca.oculair.baken.data.controller.node.iroh.adminError
import ca.oculair.baken.data.controller.node.iroh.hostWireJson
import ca.oculair.baken.data.controller.node.iroh.voice.v2.core.voicePeer
import ca.oculair.baken.data.serialization.LettaJson
import ca.oculair.baken.data.voice.host.HostVoiceErrorCode
import ca.oculair.baken.data.voice.host.v2.DeviceSelectRequest
import ca.oculair.baken.data.voice.host.v2.DeviceState
import ca.oculair.baken.data.voice.host.v2.base.HostVoiceV2ErrorCode
import ca.oculair.baken.data.voice.host.v2.base.HostVoiceV2Wire
import kotlinx.serialization.SerializationException

/** The `voice.v2.device.*` methods over the host's one [devices] registry, keyed by the authenticated peer. */
internal class VoiceV2DeviceRoutes(private val devices: ActiveVoiceDevices = ActiveVoiceDevices()) : AdminRpcRoutes {

    override fun register(router: AdminRpcRouter) {
        router.registerScoped(HostVoiceV2Wire.DEVICE_STATE) { _, context -> state(context.voicePeer(IrohPeerCapabilities.CHAT_READ)) }
        router.registerScoped(HostVoiceV2Wire.DEVICE_SELECT) { params, context ->
            val peer = context.voicePeer(IrohPeerCapabilities.CHAT_SEND)
            val request = try {
                params?.let { LettaJson.wire.decodeFromJsonElement(DeviceSelectRequest.serializer(), it) }
                    ?: DeviceSelectRequest()
            } catch (_: SerializationException) {
                adminError(HostVoiceErrorCode.INVALID_REQUEST.wire)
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

    private fun state(peer: String) = hostWireJson(DeviceState.serializer(), DeviceState(devices.stand(peer).standing))
}

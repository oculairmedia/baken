package com.letta.mobile.data.controller.node.iroh.voice.v2.routes

import com.letta.mobile.data.controller.node.iroh.AdminRpcRouter
import com.letta.mobile.data.controller.node.iroh.AdminRpcRoutes
import com.letta.mobile.data.controller.node.iroh.voice.v2.device.ActiveVoiceDevices
import com.letta.mobile.data.controller.node.iroh.voice.v2.device.PushedDeviceEvents
import com.letta.mobile.data.controller.node.iroh.voice.v2.device.VoiceV2DeviceRoutes
import java.nio.file.Path
import kotlinx.coroutines.CoroutineScope

/**
 * The voice-endpoint v2 methods this host serves so far: the host-owned settings and the wake catalog
 * ([VoiceV2ConfigurationRoutes]) and the active-device registry ([VoiceV2DeviceRoutes]). It does not advertise
 * `voice_endpoint_v2`, because the contract reserves the capability for a host that serves every v2 method and the turn,
 * wake-asset and live methods are not registered yet; a client therefore keeps using v1 against this host.
 */
internal class VoiceV2Routes(
    private val configuration: VoiceV2ConfigurationRoutes,
    private val devices: ActiveVoiceDevices,
) : AdminRpcRoutes {
    override fun register(router: AdminRpcRouter) {
        configuration.register(router)
        VoiceV2DeviceRoutes(devices).register(router)
    }

    /** Host wiring. */
    companion object {
        /**
         * The routes for a host keeping its voice state in [stateDirectory], with the device registry told when a peer's
         * connection ends ([onConnectionClosed]) and its standing changes pushed to the peer through [push].
         */
        fun forHost(
            stateDirectory: Path,
            scope: CoroutineScope,
            push: suspend (endpointId: String, frame: String) -> Boolean,
            onConnectionClosed: ((String) -> Unit) -> Unit,
        ): AdminRpcRoutes {
            val devices = ActiveVoiceDevices(PushedDeviceEvents(scope, push))
            onConnectionClosed(devices::connectionClosed)
            return VoiceV2Routes(VoiceV2ConfigurationRoutes(stateDirectory), devices)
        }
    }
}

package com.letta.mobile.data.controller.node.iroh.voice.v2.routes

import com.letta.mobile.data.controller.node.iroh.AdminRpcRouter
import com.letta.mobile.data.controller.node.iroh.AdminRpcRoutes
import com.letta.mobile.data.controller.node.iroh.voice.v2.device.ActiveVoiceDevices
import com.letta.mobile.data.controller.node.iroh.voice.v2.device.PushedDeviceEvents
import com.letta.mobile.data.controller.node.iroh.voice.v2.device.VoiceV2DeviceRoutes
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.AppServerVoiceConversations
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.AppServerVoiceTurns
import com.letta.mobile.data.transport.appserver.AppServerClient
import com.letta.mobile.data.voice.host.v2.base.HostVoiceV2Wire
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope

internal class VoiceV2Routes(
    private val configuration: VoiceV2ConfigurationRoutes,
    private val devices: ActiveVoiceDevices,
    private val scope: CoroutineScope,
    private val client: AppServerClient?,
    private val live: VoiceLiveRoutes?,
) : AdminRpcRoutes {
    override fun register(router: AdminRpcRouter) {
        configuration.register(router)
        VoiceV2DeviceRoutes(devices).register(router)
        if (client == null || live == null) return
        val arbiter = AtomicBoolean()
        val conversations = AppServerVoiceConversations(client)
        VoiceTurnCoordinator(devices, scope, conversations, AppServerVoiceTurns(client, client.events), configuration::settings, arbiter)
            .register(router)
        live.register(router, devices, arbiter, conversations, configuration::settings)
        router.featureCapabilities += HostVoiceV2Wire.CAPABILITY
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
            client: AppServerClient? = null,
            live: VoiceLiveRoutes? = null,
        ): AdminRpcRoutes {
            val devices = ActiveVoiceDevices(PushedDeviceEvents(scope, push))
            onConnectionClosed(devices::connectionClosed)
            return VoiceV2Routes(VoiceV2ConfigurationRoutes(stateDirectory), devices, scope, client, live)
        }
    }
}

package com.letta.mobile.data.controller.node.iroh.voice.v2.routes

import com.letta.mobile.data.transport.identity.TransportPeerId
import com.letta.mobile.data.controller.node.iroh.AdminRpcRouter
import com.letta.mobile.data.controller.node.iroh.AdminRpcRoutes
import com.letta.mobile.data.controller.node.iroh.voice.v2.device.ActiveVoiceDevices
import com.letta.mobile.data.controller.node.iroh.voice.v2.device.PushedDeviceEvents
import com.letta.mobile.data.controller.node.iroh.voice.v2.device.VoiceV2DeviceRoutes
import com.letta.mobile.data.controller.node.iroh.voice.VoiceGrantsReader
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.AppServerVoiceConversations
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.AppServerVoiceTurns
import com.letta.mobile.data.transport.appserver.AppServerClient
import com.letta.mobile.data.voice.host.v2.base.HostVoiceV2Wire
import com.letta.mobile.data.controller.node.iroh.servicecredentials.ServiceCredentialRoutes
import com.letta.mobile.data.controller.node.iroh.servicecredentials.ServiceTarget
import com.letta.mobile.data.controller.node.iroh.voice.v2.decision.JevVoiceDecisionModel
import com.letta.mobile.data.servicecredentials.ServiceId
import com.letta.mobile.data.transport.http.platformCioEngine
import com.letta.mobile.data.voice.host.v2.turn.VoiceDecisionModel
import kotlinx.coroutines.Job
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope

internal class VoiceV2Routes(
    private val configuration: VoiceV2ConfigurationRoutes,
    private val devices: ActiveVoiceDevices,
    private val scope: CoroutineScope,
    private val client: AppServerClient?,
    private val live: VoiceLiveRoutes?,
    private val decision: VoiceDecisionModel?,
    private val excerptDecision: VoiceDecisionModel?,
    private val grants: VoiceGrantsReader,
) : AdminRpcRoutes {
    override fun register(router: AdminRpcRouter) {
        configuration.register(router)
        VoiceV2DeviceRoutes(devices).register(router)
        if (client == null || live == null) return
        val arbiter = AtomicBoolean()
        val conversations = AppServerVoiceConversations(client)
        val appServerTurns = AppServerVoiceTurns(client, client.events)
        val turns = VoiceTurnCoordinator(
            devices, scope, conversations, appServerTurns,
            configuration::settings, grants, arbiter, decision, true,
        )
        turns.register(router)
        live.register(
            router, devices, arbiter, VoiceLiveAppServer(conversations, appServerTurns), turns::liveSeed,
            configuration::settings, grants, excerptDecision,
        )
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
            push: suspend (endpointId: TransportPeerId, frame: String) -> Boolean,
            onConnectionClosed: ((TransportPeerId) -> Unit) -> Unit,
            client: AppServerClient? = null,
            live: VoiceLiveRoutes? = null,
        ): AdminRpcRoutes {
            val devices = ActiveVoiceDevices(PushedDeviceEvents(scope, push))
            onConnectionClosed { devices.connectionClosed(it.value) }
            val decision = if (client != null && live != null) {
                val store = ServiceCredentialRoutes.storeForHost(stateDirectory)
                // The decision model reads the latest credential address on each call.
                val engine = platformCioEngine()
                scope.coroutineContext[Job]?.invokeOnCompletion { engine.close() }
                JevVoiceDecisionModel(engine) { store.snapshot(ServiceId("typesafe-jev")).target }
            } else null
            // Chat excerpts must not use the external speech-triage endpoint or its credential.
            val excerptDecision = System.getenv("BAKEN_LIVE_CONTEXT_JEV_PORT")?.toIntOrNull()
                ?.takeIf { it in 1..65535 && client != null && live != null }?.let { port ->
                    val engine = platformCioEngine()
                    scope.coroutineContext[Job]?.invokeOnCompletion { engine.close() }
                    JevVoiceDecisionModel(engine) { ServiceTarget("http://127.0.0.1:$port", "", emptyMap()) }
                }
            return VoiceV2Routes(
                VoiceV2ConfigurationRoutes(stateDirectory), devices, scope, client, live, decision, excerptDecision,
                VoiceGrantsReader.forHost(stateDirectory),
            )
        }
    }
}

package com.letta.mobile.data.controller.node.iroh.voice.v2.routes

import com.letta.mobile.data.transport.identity.TransportPeerId
import com.letta.mobile.data.controller.node.iroh.AdminRpcRouter
import com.letta.mobile.data.controller.node.iroh.AdminRpcRoutes
import com.letta.mobile.data.controller.node.iroh.LocalBackendAdminStore
import com.letta.mobile.data.controller.node.iroh.voice.v2.device.ActiveVoiceDevices
import com.letta.mobile.data.controller.node.iroh.voice.v2.device.PushedDeviceEvents
import com.letta.mobile.data.controller.node.iroh.voice.v2.device.VoiceV2DeviceRoutes
import com.letta.mobile.data.controller.node.iroh.voice.AgentBlockFiles
import com.letta.mobile.data.controller.node.iroh.voice.FileVoiceKeyStore
import com.letta.mobile.data.controller.node.iroh.voice.FileVoiceSetupPersistence
import com.letta.mobile.data.controller.node.iroh.voice.VoiceCores
import com.letta.mobile.data.controller.node.iroh.voice.VoiceGrantsReader
import com.letta.mobile.data.controller.node.iroh.voice.VoiceSetupStore
import com.letta.mobile.data.controller.node.iroh.voice.upstream.KtorVoiceSpeechUpstream
import com.letta.mobile.data.controller.node.iroh.voice.v2.synthesis.VoiceTurnSpeech
import com.letta.mobile.data.controller.node.iroh.voice.v2.synthesis.VoiceTurnServices
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.AppServerVoiceConversations
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.localBackendMemory
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.AppServerVoiceTurns
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.AppServerVoiceCallJournal
import com.letta.mobile.data.transport.appserver.AppServerClient
import com.letta.mobile.data.voice.host.v2.base.HostVoiceV2Wire
import com.letta.mobile.data.controller.node.iroh.servicecredentials.ServiceCredentialRoutes
import com.letta.mobile.data.controller.node.iroh.servicecredentials.ServiceTarget
import com.letta.mobile.data.controller.node.iroh.voice.v2.decision.JevVoiceDecisionModel
import com.letta.mobile.data.servicecredentials.ServiceId
import com.letta.mobile.data.transport.http.platformCioEngine
import com.letta.mobile.data.voice.host.v2.turn.VoiceDecisionModel
import kotlinx.coroutines.Job
import java.io.File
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
    /** The agents' memory, where a live call reads who the agent is in its own words; null reads none. */
    private val services: VoiceTurnServices,
) : AdminRpcRoutes {
    override fun register(router: AdminRpcRouter) {
        configuration.register(router)
        VoiceV2DeviceRoutes(devices).register(router)
        if (client == null || live == null) return
        val arbiter = AtomicBoolean()
        val conversations = AppServerVoiceConversations(client, memory = services.memory)
        val appServerTurns = AppServerVoiceTurns(client, client.events)
        val turns = VoiceTurnCoordinator(
            devices, scope, conversations, appServerTurns,
            configuration::settings, grants, arbiter, decision, true,
        )
        turns.register(router, services.speech)
        live.register(
            router, devices, arbiter,
            VoiceLiveAppServer(conversations, appServerTurns, excerptDecision, decision, AppServerVoiceCallJournal(client), client.events),
            turns::liveSeed, configuration::settings, grants,
        )
        router.featureCapabilities += HostVoiceV2Wire.CAPABILITY
    }

    /** Host wiring. */
    companion object {
        /**
         * The routes for a host keeping its voice state in [stateDirectory], with the device registry told when a peer's
         * connection ends ([onConnectionClosed]) and its standing changes pushed to the peer through [push]. A live call reads
         * the agent's persona block from the letta-code local backend under [memoryDir]; null reads none.
         */
        fun forHost(
            stateDirectory: Path,
            scope: CoroutineScope,
            push: suspend (endpointId: TransportPeerId, frame: String) -> Boolean,
            onConnectionClosed: ((TransportPeerId) -> Unit) -> Unit,
            client: AppServerClient? = null,
            live: VoiceLiveRoutes? = null,
            memoryDir: File? = null,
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
            val turnSpeech = if (client != null && live != null) {
                val speechUpstream = KtorVoiceSpeechUpstream()
                scope.coroutineContext[Job]?.invokeOnCompletion { speechUpstream.close() }
                val speechStore = VoiceSetupStore(
                    FileVoiceSetupPersistence(stateDirectory.resolve("voice-setup.json")),
                    FileVoiceKeyStore(stateDirectory.resolve("voice-speech-key")),
                    System::currentTimeMillis,
                )
                val coreFiles = memoryDir?.let(::LocalBackendAdminStore)?.let { store ->
                    AgentBlockFiles { agentId, label -> store.agentBlockFile(agentId, label) }
                }
                VoiceTurnSpeech(speechStore, speechUpstream, VoiceCores(files = coreFiles))
            } else null
            return VoiceV2Routes(
                VoiceV2ConfigurationRoutes(stateDirectory), devices, scope, client, live, decision, excerptDecision,
                VoiceGrantsReader.forHost(stateDirectory), VoiceTurnServices(memoryDir?.let(::localBackendMemory), turnSpeech),
            )
        }
    }
}

package com.letta.mobile.data.controller.node.iroh.voice.v2.host

import com.letta.mobile.data.controller.node.iroh.AdminRpcRoutes
import com.letta.mobile.data.controller.node.iroh.servicecredentials.FileServiceCredentialPersistence
import com.letta.mobile.data.controller.node.iroh.servicecredentials.FileServiceSecretStore
import com.letta.mobile.data.controller.node.iroh.servicecredentials.ServiceCredentialStore
import com.letta.mobile.data.controller.node.iroh.servicecredentials.TypeSafeJevAdapter
import com.letta.mobile.data.controller.node.iroh.voice.v2.decision.JevCredentials
import com.letta.mobile.data.controller.node.iroh.voice.v2.decision.JevVoiceDecisionModel
import com.letta.mobile.data.controller.node.iroh.voice.v2.decision.VoiceTriager
import com.letta.mobile.data.controller.node.iroh.voice.v2.device.InMemoryActiveVoiceDevices
import com.letta.mobile.data.controller.node.iroh.voice.v2.device.PushedDeviceEvents
import com.letta.mobile.data.controller.node.iroh.voice.v2.settings.DirectoryWakeCatalog
import com.letta.mobile.data.controller.node.iroh.voice.v2.settings.FileVoiceSettingsPersistence
import com.letta.mobile.data.controller.node.iroh.voice.v2.settings.PersistentVoiceSettingsStore
import com.letta.mobile.data.controller.node.iroh.voice.v2.sidecar.KtorVoiceSidecar
import com.letta.mobile.data.controller.node.iroh.voice.v2.sidecar.SidecarToken
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.AppServerVoiceConversations
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.AppServerVoiceTurns
import com.letta.mobile.data.hoststate.HostStateFileLocks
import com.letta.mobile.data.servicecredentials.ServiceId
import com.letta.mobile.data.transport.appserver.AppServerClient
import com.letta.mobile.data.transport.appserver.AppServerReceivedFrame
import io.ktor.client.engine.cio.CIO
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow

/** Where the voice host's v2 parts live on this host. */
data class VoiceV2HostConfig(
    /** The host's state directory: `voice-settings.json` is kept here, and the service credentials are read from here. */
    val stateDirectory: Path,
    /** The wake catalog directory (`catalog.json` plus model files); default `<state dir>/voice/wakeword`. */
    val wakeCatalogDirectory: Path = stateDirectory.resolve("voice").resolve("wakeword"),
    /** The voice sidecar's base URL (speech synthesis, lookups). */
    val sidecarUrl: String = DEFAULT_SIDECAR_URL,
    /** The file holding the sidecar's internal token; unreadable means lookups answer `voice.not_configured`. */
    val sidecarTokenFile: Path? = Path.of(DEFAULT_SIDECAR_TOKEN_FILE),
) {
    /** Defaults. */
    companion object {
        /** The sidecar on this host. */
        const val DEFAULT_SIDECAR_URL: String = "http://127.0.0.1:18990"

        /** The sidecar's internal token on this host. */
        const val DEFAULT_SIDECAR_TOKEN_FILE: String = "/etc/alba/internal.token"
    }
}

/** What the host's connections give the voice host: device liveness, pushes to one peer, and the App Server. */
class VoiceV2HostPorts(
    /** The node's lifetime. */
    val scope: CoroutineScope,
    /** Writes a frame to one peer's current connection (`IrohNodeEndpoint.pushToPeer`). */
    val pushToPeer: suspend (endpointId: String, frame: String) -> Boolean,
    /** Registers a listener for a peer's connection ending (`IrohNodeEndpoint.addConnectionClosedListener`). */
    val onConnectionClosed: ((endpointId: String) -> Unit) -> Unit,
    /** The App Server client the turns are sent through; null on a node without one (turns then answer unreachable). */
    val client: AppServerClient?,
    /** The App Server's runtime frames (`AppServerController.observeRuntimeFrames`). */
    val frames: Flow<AppServerReceivedFrame>?,
    /** Starts (or finds) the conversation's runtime before input is sent (`AppServerController.startRuntime`). */
    val ensureRuntime: suspend (com.letta.mobile.data.model.AgentId, com.letta.mobile.data.model.ConversationId) -> Unit = { _, _ -> },
)

/**
 * The composition root of the voice host's v2 routes: the settings store over `voice-settings.json` and the wake catalog
 * directory, the active-device registry fed by the connections' ends and pushing `voice_v2_device` frames, the sidecar
 * adapter (speech), TypeSafe Jev (triage) over the stored `typesafe-jev` credential, and App Server turns.
 */
object VoiceV2Host {
    /** The routes for [config] over [ports]. */
    fun routes(config: VoiceV2HostConfig, ports: VoiceV2HostPorts): AdminRpcRoutes {
        val catalog = DirectoryWakeCatalog(config.wakeCatalogDirectory)
        val settingsFile = config.stateDirectory.resolve(SETTINGS_FILE)
        val settings = PersistentVoiceSettingsStore(FileVoiceSettingsPersistence(settingsFile), catalog, HostStateFileLocks.forFile(settingsFile))
        val devices = InMemoryActiveVoiceDevices(PushedDeviceEvents(ports.scope, ports.pushToPeer))
        ports.onConnectionClosed { endpointId -> devices.connectionClosed(com.letta.mobile.data.voice.host.v2.PairedPeerId(endpointId)) }
        val sidecar = KtorVoiceSidecar(CIO.create(), config.sidecarUrl, SidecarToken { readToken(config.sidecarTokenFile) })
        val triager = VoiceTriager(JevVoiceDecisionModel(CIO.create(), jevCredentials(config.stateDirectory)))
        val client = ports.client
        val frames = ports.frames
        val turns = VoiceTurnService(
            settings = settings,
            devices = devices,
            conversations = client?.let { AppServerVoiceConversations(it) } ?: UnreachableVoiceConversations,
            turns = if (client != null && frames != null) AppServerVoiceTurns(client, frames, ensureRuntime = ports.ensureRuntime) else UnreachableVoiceTurns,
            triage = TurnTriage { input -> triager.triage(input).route },
            speech = TurnSpeech { text -> sidecar.speak(text) },
        )
        return VoiceV2Routes(settings, catalog, devices, turns)
    }

    /** The `typesafe-jev` credential the host stores, read per call through a store over the same files and lock. */
    private fun jevCredentials(stateDirectory: Path): JevCredentials {
        val settings = stateDirectory.resolve(CREDENTIALS_FILE)
        val store = ServiceCredentialStore(
            adapters = listOf(TypeSafeJevAdapter(CIO.create())),
            persistence = FileServiceCredentialPersistence(settings),
            secrets = FileServiceSecretStore(stateDirectory.resolve(CREDENTIAL_SECRETS_FILE)),
            lock = HostStateFileLocks.forFile(settings),
        )
        return JevCredentials { store.snapshot(JEV_SERVICE).target }
    }

    private fun readToken(file: Path?): String? =
        file?.let { runCatching { if (Files.isReadable(it)) Files.readString(it).trim() else null }.getOrNull() }?.takeIf { it.isNotEmpty() }

    private const val SETTINGS_FILE = "voice-settings.json"
    private const val CREDENTIALS_FILE = "service-credentials.json"
    private const val CREDENTIAL_SECRETS_FILE = "service-credential-secrets"
    private val JEV_SERVICE = ServiceId("typesafe-jev")
}

/** Turns on a node without an App Server: every turn's agent is unreachable. */
private object UnreachableVoiceConversations : com.letta.mobile.data.controller.node.iroh.voice.v2.turn.VoiceConversations {
    override suspend fun conversationFor(
        agent: com.letta.mobile.data.model.AgentId,
        focused: com.letta.mobile.data.model.ConversationId?,
    ): com.letta.mobile.data.model.ConversationId =
        throw com.letta.mobile.data.controller.node.iroh.voice.v2.core.VoiceV2Refusal(
            com.letta.mobile.data.controller.node.iroh.voice.v2.core.VoiceV2Failure.UPSTREAM_UNREACHABLE,
        )
}

private object UnreachableVoiceTurns : com.letta.mobile.data.controller.node.iroh.voice.v2.turn.VoiceTurns {
    override fun submit(
        agent: com.letta.mobile.data.model.AgentId,
        conversation: com.letta.mobile.data.model.ConversationId,
        id: com.letta.mobile.data.voice.host.v2.base.VoiceTurnId,
        text: String,
    ): Flow<com.letta.mobile.data.controller.node.iroh.voice.v2.turn.VoiceReply> = kotlinx.coroutines.flow.flow {
        throw com.letta.mobile.data.controller.node.iroh.voice.v2.core.VoiceV2Refusal(
            com.letta.mobile.data.controller.node.iroh.voice.v2.core.VoiceV2Failure.UPSTREAM_UNREACHABLE,
        )
    }
}

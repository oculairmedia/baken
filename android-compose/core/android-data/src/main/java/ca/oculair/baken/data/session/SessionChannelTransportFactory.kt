package ca.oculair.baken.data.session

import ca.oculair.baken.util.attr
import android.content.Context
import ca.oculair.baken.data.controller.extras.ExternalToolRegistry
import ca.oculair.baken.data.model.BackendKind
import ca.oculair.baken.data.model.LettaConfig
import ca.oculair.baken.data.repository.api.ISettingsRepository
import ca.oculair.baken.data.repository.routedBackendKind
import ca.oculair.baken.data.repository.usesAppServerChannel
import ca.oculair.baken.data.runtime.AgentDefaultsRepository
import ca.oculair.baken.data.runtime.forBackend
import ca.oculair.baken.data.transport.api.IChannelTransport
import ca.oculair.baken.data.transport.api.NoOpChannelTransport
import ca.oculair.baken.data.transport.iroh.IrohChannelTransport
import ca.oculair.baken.data.transport.iroh.IrohConnectConfig
import ca.oculair.baken.data.transport.iroh.NotebookPeerProvisioning
import ca.oculair.baken.data.transport.iroh.RemoteNodeSessionOpener
import ca.oculair.baken.data.transport.appserver.AppServerWebSocketDial
import ca.oculair.baken.data.transport.iroh.DirectAppServerDialer
import ca.oculair.baken.data.transport.iroh.openDirectAppServerDial
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope

/**
 * Hilt-owned transport binder for a session graph generation.
 *
 * Every Android backend is an App Server reached through one [IrohChannelTransport] (shared
 * [routedBackendKind]; mode is authoritative over leftover `iroh://` URLs, as on desktop):
 * - IROH dials the host over QUIC;
 * - LOCAL_RUNTIME dials the on-device runtime's loopback server through [LocalRuntimeDialer]
 *   (letta-mobile-by4vm.110.6);
 * - DIRECT_WS dials the Settings "Remote host" ws:// address (the testability seam) directly.
 * A missing config or an http(s) address (another backend family's seam) gets a [NoOpChannelTransport].
 */
@Singleton
class SessionChannelTransportFactory @Inject constructor(
    private val remoteSessions: RemoteNodeSessionOpener,
    @ApplicationContext private val appContext: Context,
    private val externalToolRegistry: ExternalToolRegistry? = null,
    /** Shares canvases through the Iroh host; attached to each Iroh transport this makes. */
    private val canvasClient: ca.oculair.baken.data.transport.iroh.IrohCanvasRelayClient? = null,
    private val notebookStore: ca.oculair.baken.data.canvas.NotebookLocalStore? = null,
    /** Lazy: resolving it builds the runtime host, which only the first LOCAL_RUNTIME dial needs. */
    private val localRuntimeDialer: dagger.Lazy<LocalRuntimeDialer>? = null,
    /**
     * letta-mobile-k5nbq.12: an agent's saved default cwd, opened by a new conversation on a remote
     * host (Iroh, direct ws://). Not the on-device runtime: its letta-code (0.26.1 ceiling) is not
     * verified to answer the `get_cwd_map` read that keeps a chosen cwd from being replaced.
     */
    private val agentDefaults: AgentDefaultsRepository? = null,
    private val permissions: ca.oculair.baken.data.runtime.PermissionModeSettings? = null,
) {
    fun create(
        scope: CoroutineScope,
        activeConfig: LettaConfig?,
        settingsRepository: ISettingsRepository?,
    ): IChannelTransport {
        fun reportChoice(chosen: String) {
            ca.oculair.baken.util.Telemetry.event(
                "IrohSelect", "transport", "chosen" attr chosen,
                "mode" attr activeConfig?.mode?.name, "url" attr activeConfig?.serverUrl,
            )
        }
        val connectConfig = { settingsRepository?.activeBackendFor(activeConfig)?.toConnectConfig() }
        return when (activeConfig.routedBackendKind()) {
            BackendKind.IROH -> {
                reportChoice("iroh")
                IrohChannelTransport(
                    scope = scope,
                    remoteSessions = remoteSessions,
                    onConnect = { ca.oculair.baken.runtime.iroh.IrohAndroidInit.install(appContext) },
                    // d6e8g.9 / dpv7m.2: a stable device NodeId so reconnects reuse
                    // the identity a host paired; sealed with a Keystore key.
                    secretKeyStore = ca.oculair.baken.data.security.KeystoreIrohIdentityStore.forApp(appContext),
                    externalToolRegistry = externalToolRegistry,
                    agentDefaults = agentDefaults?.forBackend(activeConfig),
                    notebookStore = notebookStore,
                    // by4vm.50: cadence syncs only on unmetered + (charging or screen on).
                    syncBudget = AndroidSyncBudgetPolicy(appContext),
                    notebookPeers = {
                        NotebookPeerProvisioning.read(appContext.filesDir.toPath().resolve("notebooks/peers.json"))
                    },
                    activeConfigProvider = connectConfig,
                ).also { transport ->
                    permissions?.let { transport.bindPermissionModes(it.modes) }
                    // Canvases ride beside the App Server on the same host; ends with this graph.
                    canvasClient?.attach(transport.readyHandle, scope)
                }
            }
            BackendKind.LOCAL_RUNTIME -> {
                // No Iroh host behind this backend: canvases stay on this device, and say so.
                canvasClient?.detach()
                reportChoice("local-runtime")
                val dialer = localRuntimeDialer?.get() ?: return NoOpChannelTransport()
                directTransport(scope, connectConfig, agentDefaults = null, dialer = dialer)
            }
            BackendKind.DIRECT_WS -> {
                canvasClient?.detach()
                // An http(s) address is another backend family's (the remote-source seam), not a socket.
                val serverUrl = activeConfig?.serverUrl?.trim()?.takeIf { activeConfig.usesAppServerChannel() }
                    ?: return NoOpChannelTransport().also { reportChoice("noop-no-app-server") }
                reportChoice("direct-ws")
                directTransport(scope, connectConfig, agentDefaults = agentDefaults?.forBackend(activeConfig)) { _ ->
                    openDirectAppServerDial(AppServerWebSocketDial(serverUrl, activeConfig.accessToken), scope)
                }
            }
        }
    }

    /** The channel over a direct ws:// App Server: the same transport as Iroh, dialled by [dialer]. */
    private fun directTransport(
        scope: CoroutineScope,
        connectConfig: () -> IrohConnectConfig?,
        agentDefaults: AgentDefaultsRepository?,
        dialer: DirectAppServerDialer,
    ): IChannelTransport = IrohChannelTransport(
        scope = scope,
        externalToolRegistry = externalToolRegistry,
        agentDefaults = agentDefaults,
        directDialer = dialer,
        activeConfigProvider = connectConfig,
    )
}

/** Only use credentials from a live settings snapshot that still belongs to this graph. */
internal fun ISettingsRepository.activeBackendFor(captured: LettaConfig?): LettaConfig? =
    activeConfig.value?.takeIf { it.backendConnectionKey() == captured?.backendConnectionKey() }

private fun LettaConfig.toConnectConfig() = IrohConnectConfig(
    baseShimUrl = serverUrl,
    token = accessToken.orEmpty(),
    deviceId = "android-letta-mobile",
    clientVersion = "android-iroh-active-config",
)

package ca.oculair.baken.cli.commands

import ca.oculair.baken.wrapper.search.chatRoutes
import ca.oculair.baken.data.controller.node.iroh.secrets.hostSecretRequests
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.validate
import com.github.ajalt.clikt.parameters.types.choice
import com.github.ajalt.clikt.parameters.types.int
import ca.oculair.baken.cli.commands.a2a.MailboxWakePlacement
import ca.oculair.baken.cli.commands.mounts.CanvasMountOptions
import ca.oculair.baken.cli.commands.mounts.CanvasMountWiring
import ca.oculair.baken.cli.commands.mounts.HostCanvasRecords
import ca.oculair.baken.cli.commands.mounts.upgradePairedDevicesForCanvasMounts
import ca.oculair.baken.cli.commands.network.NetworkInterfaceFlags
import ca.oculair.baken.cli.commands.records.WrapperStoreOptions
import ca.oculair.baken.cli.commands.runtime.WrapperCoreBindings
import ca.oculair.baken.cli.commands.runtime.WrapperCoreOptions
import ca.oculair.baken.cli.commands.runtime.WrapperHostResources
import ca.oculair.baken.cli.commands.runtime.announceNearby
import ca.oculair.baken.cli.meridian.MeridianToolsOptions
import ca.oculair.baken.cli.meridian.servesCli
import ca.oculair.baken.cli.process.hostNodePorts
import ca.oculair.baken.data.canvas.NotebookLocalStore
import ca.oculair.baken.data.controller.capability.RemoteCapabilities
import ca.oculair.baken.data.controller.extras.AgentDiscoveryTool
import ca.oculair.baken.data.controller.extras.CustomIrohMessagingTool
import ca.oculair.baken.data.controller.extras.ExternalToolRegistry
import ca.oculair.baken.data.controller.node.iroh.AdminRpcRoutes
import ca.oculair.baken.data.controller.node.IrohRelayConfig
import ca.oculair.baken.data.controller.node.iroh.FileIrohSecretKeyStore
import ca.oculair.baken.data.controller.node.iroh.HostSkillsEnumerator
import ca.oculair.baken.data.controller.node.iroh.IrohNodeEndpoint
import ca.oculair.baken.data.controller.node.iroh.IrohNodeIdentity
import ca.oculair.baken.data.controller.node.iroh.LocalBackendAdminStore
import ca.oculair.baken.data.controller.node.iroh.LocalBackendAgentDiscoverySource
import ca.oculair.baken.data.controller.node.iroh.auth.IrohAuthPolicyResolution
import ca.oculair.baken.data.controller.reconnect.ReconnectingClientState
import ca.oculair.baken.data.node.NodeAdminConfig
import ca.oculair.baken.data.node.NodeAdminExtras
import ca.oculair.baken.data.node.NodeAppServerConnection
import ca.oculair.baken.data.node.NodeComposition
import ca.oculair.baken.data.node.NodeConfig
import ca.oculair.baken.data.node.NodeEndpointConfig
import ca.oculair.baken.data.node.NodeEndpointParts
import ca.oculair.baken.data.node.NodeToolsSocket
import ca.oculair.baken.data.node.core.runtime.AlwaysOnCore
import ca.oculair.baken.data.node.core.runtime.HeadlessCoreNetwork
import ca.oculair.baken.data.node.host.AppServerProcessSource
import ca.oculair.baken.data.node.placement.AgentPlacementGate
import ca.oculair.baken.data.node.placement.InputAdmission
import ca.oculair.baken.data.node.host.NodeHostBindings
import ca.oculair.baken.data.node.NodeIdentityConfig
import ca.oculair.baken.data.node.info.NodeInfoWire
import ca.oculair.baken.data.node.info.RuntimePatchBootLineObserver
import ca.oculair.baken.data.node.info.RuntimePatchSetSource
import ca.oculair.baken.data.node.info.RuntimePatchStatusFileSource
import ca.oculair.baken.data.runtime.host.LocalAppServerHost
import ca.oculair.baken.data.runtime.host.LocalAppServerLease
import ca.oculair.baken.data.runtime.host.ownedLocalAppServerHost
import ca.oculair.baken.data.transport.appserver.AppServerClient
import ca.oculair.baken.data.transport.appserver.AppServerEndpoint
import ca.oculair.baken.data.transport.iroh.AutomergeIrohRepoProtocol
import kotlin.system.exitProcess
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/**
 * CLI command to serve the Letta App Server over Iroh transport.
 * 
 * Creates an Iroh endpoint, starts accepting connections, and prints the dialable
 * ticket/NodeID so clients can connect. This command blocks until interrupted.
 * 
 * Example usage:
 * ```
 * ./gradlew :cli:run -PcliArgs="app-server-serve-iroh"
 * ```
 * 
 * The command will print output like:
 * ```
 * [iroh-app-server] Starting Iroh endpoint...
 * [iroh-app-server] Node ID: <64-char-hex>
 * [iroh-app-server] Ticket: <base64-encoded-ticket>
 * [iroh-app-server] Listening on Iroh... (Ctrl+C to stop)
 * ```
 */


class AppServerServeIrohCommand : CliktCommand(
    name = "app-server-serve-iroh",
) {
    private val appServerUrl by option(
        "--app-server-url",
        envvar = "LETTA_APP_SERVER_URL",
        help = "App Server WebSocket URL to wrap (for hybrid mode). If not specified, runs in Iroh-only mode.",
    )

    private val requestTimeout by option(
        "--request-timeout-ms",
        help = "Request timeout in milliseconds",
    ).default("120000")

    /**
     * The shutdown drain bound: a SIGTERM shutdown first refuses new turn inputs and waits for the
     * live ones (up to this many seconds) before it closes the App Server connection, so closing
     * that connection cancels no in-flight turn with cause "transport". A second SIGTERM (or
     * Ctrl+C) cuts the wait. The systemd unit's `TimeoutStopSec` must cover this bound plus the
     * final close; 0 refuses new turns but closes at once.
     */
    private val shutdownDrainSeconds by option(
        "--shutdown-drain-seconds",
        envvar = "LETTA_SHUTDOWN_DRAIN_SECONDS",
        help = "Seconds a SIGTERM shutdown waits for active turns before closing the App Server " +
            "connection (0 = refuse new turns but close at once). The unit's TimeoutStopSec must " +
            "cover this bound plus the final close.",
    ).int().default(DEFAULT_SHUTDOWN_DRAIN_SECONDS)

    private val irohPort by option(
        "--iroh-port",
        envvar = "LETTA_IROH_PORT",
        help = "UDP port to bind the Iroh endpoint on. Pinning a port (plus a persisted " +
            "secret key) keeps the ticket/dial URL STABLE across restarts. 0 = random.",
    ).default("0")

    private val irohAnnounce by option(
        "--iroh-announce",
        envvar = "LETTA_IROH_ANNOUNCE",
        help = "Advertise up to eight extra IP literals (repeat or comma separate). Port defaults to --iroh-port; " +
            "use [IPv6]:port for an explicit IPv6 port. Does not open ports or route traffic. " +
            "Another interface needs a host forwarding rule to the bound socket.",
    ).multiple().validate { values ->
        require(runCatching { announcedSockets(values, irohPort) }.isSuccess) {
            "Expected at most eight unicast IP literals with ports 1..65535 (default --iroh-port)"
        }
    }

    private val irohBindIpv4 by option(
        "--iroh-bind-ipv4",
        envvar = "LETTA_IROH_BIND_IPV4",
        help = "Local IPv4 address to bind instead of all interfaces. Other local IPv4 paths (including VPNs) " +
            "will not be advertised unless added with --iroh-announce. Does not disable IPv6 or relays.",
    ).default("0.0.0.0").validate { require(isBindIpv4(it)) { "Expected a local dotted-decimal IPv4 address" } }

    private val irohSecretKeyPath by option(
        "--iroh-secret-key-file",
        envvar = "LETTA_IROH_SECRET_KEY_FILE",
        help = "Path to a 32-byte secret key file. Generated (mode 600) on first run if " +
            "missing. Keeps the NodeID stable across restarts.",
    )

    private val notebookDir by option(
        "--notebook-dir",
        envvar = "LETTA_NOTEBOOK_DIR",
        help = "Durable notebook directory. Notebook sync is disabled unless this and --notebook-peer-ids are set.",
    )

    private val notebookPeerIds by option(
        "--notebook-peer-ids",
        envvar = "LETTA_NOTEBOOK_PEER_IDS",
        help = "Comma-separated Iroh endpoint IDs trusted for unrestricted repository sync; incompatible with notebook grants.",
    )

    private val notebookAuthorityDir by option(
        "--notebook-authority-dir",
        envvar = "LETTA_NOTEBOOK_AUTHORITY_DIR",
        help = "Notebook directory for host grant operations without enabling repository sync.",
    )

    private val notebookGrantsFile by option(
        "--notebook-grants-file",
        envvar = "LETTA_NOTEBOOK_GRANTS_FILE",
        help = "Protected host-owned notebook grant file; absent grants deny access.",
    )

    private val vibesyncBaseUrl by option(
        "--vibesync-base-url",
        envvar = "LETTA_IROH_VIBESYNC_BASE_URL",
        help = "Base URL of the VibeSync product service that project.* methods call " +
            "DIRECTLY (lgns8.9). Server-side localhost only.",
    ).default("http://127.0.0.1:3099")

    private val beadsBaseUrl by option(
        "--beads-base-url",
        envvar = "LETTA_IROH_BEADS_BASE_URL",
        help = "Optional bd serve base URL for beads.* admin RPC methods.",
    )

    private val beadsTokenFile by option(
        "--beads-token-file",
        envvar = "LETTA_IROH_BEADS_TOKEN_FILE",
        help = "File containing the wrapper's bd serve bearer token.",
    )

    private val canvasOpsDir by option(
        "--canvas-ops-dir",
        envvar = "LETTA_CANVAS_OPS_DIR",
        help = "Directory for the op log of the canvases this host relays between apps " +
            "(default ~/.baken/canvas-relay/topics): each conversation's canvas binding and op log. " +
            "Apps that were offline catch up from it.",
    )

    private val enableCanvasMounts by option(
        "--enable-canvas-mounts",
        envvar = "LETTA_ENABLE_CANVAS_MOUNTS",
        help = "Serve the canvas mount routes (canvas.mount.*) and let the host canvas tools follow a conversation's " +
            "mounted canvas. Off by default. NOT for use until the security review of the canvas mount routes " +
            "passes. Requires --iroh-secret-key-file; mount records live beside host-canvases.json.",
    ).flag(default = false)

    private val canvasAssetsDir by option(
        "--canvas-assets-dir",
        envvar = "LETTA_CANVAS_ASSETS_DIR",
        help = "Directory for the assets (images, files) apps put on shared canvases " +
            "(default ~/.baken/canvas-relay/assets), kept by their hash and served to the other apps.",
    )

    private val pluginsDir by option(
        "--plugins-dir",
        envvar = "LETTA_PLUGINS_DIR",
        help = "Directory of the host's installed plugins and their registry plugins.json (default ~/.baken/plugins).",
    )

    private val appAgents by option(
        "--app-agents",
        envvar = "BAKEN_APP_AGENTS",
        help = "Comma-separated verified agent ids allowed to activate static apps without consent (default none).",
    )

    private val pluginsMode by option(
        "--plugins",
        envvar = "LETTA_PLUGINS",
        help = "Plugin host: 'on' (default) runs enabled plugins and offers their actions as agent tools; " +
            "'off' is the global kill switch (no plugin runs, no plugin tool is advertised).",
    ).choice(PluginHostFlags.ON, PluginHostFlags.OFF).default(PluginHostFlags.ON)

    private val wrapperStores by WrapperStoreOptions()

    private val agentToolsMode by option(
        "--agent-tools-mode",
        envvar = "LETTA_AGENT_TOOLS_MODE",
        help = "How agents are offered this host's tools (letta-mobile-jna0o.9): native (each tool, the default), " +
            "cli (none; agents run the meridian CLI from their shell) or meta (the one 'meridian' tool).",
    )

    private val agentToolsModeOverrides by option(
        "--agent-tools-mode-overrides",
        envvar = "LETTA_AGENT_TOOLS_MODE_OVERRIDES",
        help = "Per-agent agent-tools-mode, as agentId=mode pairs separated by commas; overrides --agent-tools-mode.",
    )

    private val appServerPidFile by option(
        "--app-server-pid-file",
        envvar = "LETTA_APP_SERVER_PID_FILE",
        help = "Trusted MainPID file for the external numeric-loopback App Server; unavailable or remote means unknown identity.",
    )

    private val runtimePatchStatusFile by option(
        "--runtime-patch-status-file",
        envvar = "LETTA_PATCH_STATUS_FILE",
        help = "Boot summary file the external App Server's patch loader writes (its LETTA_PATCH_STATUS_FILE); " +
            "node.info reports the runtime patch set from it. Unset or unreadable means unknown. " +
                "Ignored with --own-app-server unless --core-node is set.",
    )

    private val subagentRegistryFile by option(
        "--subagent-registry-file",
        envvar = "LETTA_SUBAGENT_REGISTRY_STORE",
        help = "Path to the durable subagent-chip registry JSON store (lgns8.22.8). When set, " +
            "chips survive a controller restart and are reconciled against live state on the " +
            "next authoritative subagent snapshot (orphans become terminal, never spinners).",
    )

    private val relayUrls by hostRelayUrls()
    private val coreOptions by WrapperCoreOptions()

    private val ownAppServer by option(
        "--own-app-server",
        envvar = "LETTA_OWN_APP_SERVER",
        help = "lgns8.18 (desktop/bundled): run 'letta server' as an OWNED child on an ephemeral " +
            "loopback port with a capability token (the shared LocalAppServerHost) and wrap it, " +
            "instead of connecting to an external --app-server-url. Its data lives in " +
            "--local-backend-dir (default ~/.letta/lc-local-backend). Child death = wrapper exit. " +
            "NOT for the systemd server (keep external-ws there). Overrides --app-server-url when set.",
    ).flag(default = false)

    /**
     * letta-mobile-7dm1q: the letta-code skills root, enumerated at startup to
     * hydrate the native skills catalog. Without it `skill.list` reports
     * `hydrated=false` forever, because letta-code 0.29.12 exposes no skill
     * enumeration on the wire.
     */
    private val skillsDir by option(
        "--skills-dir",
        envvar = HostSkillsEnumerator.SKILLS_DIR_ENV,
        help = "letta-code global skills root to enumerate for skill.list " +
            "(one directory per skill, each with a SKILL.md). " +
            "Defaults to letta-code's <LETTA_HOME>/skills; only symlinks there are controllable.",
    )

    /**
     * lgns8.9 made `local_backend_store` the declared owner of six READ-ONLY admin
     * reads (run/step history, agent context, memory blocks), but the shim-free
     * deployment template forbids `LETTA_LOCAL_BACKEND_DIR` in the wrapper env
     * (correctly — the wrapper must not inherit `appserver.env`). The result after
     * the 2026-08-01 cutover was that those six methods denied with
     * `capability_unavailable: no injected 'local_backend_store' service` in
     * production — observed live for `agent.context` and, with it, `block.list`,
     * which is why the memory surfaces went blank.
     *
     * An explicit flag resolves both constraints: the wrapper declares its own
     * read-only root in the committable unit file instead of inheriting the App
     * Server's environment. Reads only — this process never opens the root for
     * writing (the epic's one-writer-per-root constraint).
     */
    private val localBackendDir by option(
        "--local-backend-dir",
        envvar = "LETTA_LOCAL_BACKEND_DIR",
        help = "READ-ONLY letta-code local-backend root for the store-tier admin reads " +
            "(block.list/get, agent.context, run/step history). Unset => those methods fail closed.",
    )

    /**
     * letta-mobile-bn008.6: a2a (direct agent-to-agent) receiver wiring.
     *
     * letta-mobile-by4vm.112: the `/letta/a2a/0` ALPN is served on the host's
     * ONE Iroh endpoint (`--iroh-port`), demultiplexed next to the App Server
     * ALPN. Inbound connections land through [IrohAgentMessageReceiver], which
     * routes by the target agent's most-recent interactive conversation and
     * lands the body as a user message on it via the same App Server client the
     * rest of the wrapper uses.
     *
     * There is no second endpoint, so no second port: a negative value disables
     * the receiver; any other value enables it and is otherwise ignored (the
     * option stays so deployed units that pass it keep parsing).
     */
    private val a2aPort by option(
        "--a2a-port",
        envvar = "LETTA_A2A_PORT",
        help = "letta-mobile-bn008.6: -1 disables the a2a receiver; any other value enables it " +
            "(default: 0). The a2a ALPN rides the --iroh-port endpoint; no separate port is bound.",
    ).int().default(0)

    private val a2aAddressBook by option(
        "--a2a-address-book",
        envvar = "LETTA_A2A_ADDRESS_BOOK",
        help = "letta-mobile-bn008.6: kv file holding agentId->Iroh EndpointAddr mappings " +
            "(agent-addresses.kv format). Default: ~/.baken/iroh/agent-addresses.kv.",
    )

    private val a2aIdentityDir by option(
        "--a2a-identity-dir",
        envvar = "LETTA_A2A_IDENTITY_DIR",
        help = "letta-mobile-bn008.6: directory of per-agent Ed25519 identity files. " +
            "Default: ~/.baken/iroh/identities. Loaded lazily via IrohAgentIdentity.loadOrCreate.",
    )

    private val a2aSenderAuth by option(
        "--a2a-sender-auth",
        envvar = "LETTA_A2A_SENDER_AUTH",
        help = "letta-mobile-8h07i: `enforce` (default) refuses an a2a message unless the dialing node " +
            "is the claimed sender's identity in the identity dir; `observe` delivers it anyway and " +
            "logs a2a.sender_unverified_allowed (a rollout escape hatch).",
    ).choice(A2A_SENDER_AUTH_ENFORCE, A2A_SENDER_AUTH_OBSERVE).default(A2A_SENDER_AUTH_ENFORCE)

    // letta-mobile-xmpqm: the previous `LETTA_A2A_PUBLISH_AGENTS` allowlist
    // (and its --a2a-publish-agents CLI option) is GONE. Reachability is now
    // gated by `LocalBackendAdminStore.agentExists` — the wrapper publishes
    // exactly ONE host record per bind, and any agent present in the local
    // backend dir is automatically addressable. Scaling the per-agent list
    // was the wrong answer; this seam is removed, not enumerated.

    /**
     * letta-mobile-bn008-phase2-custom-tool (1vuec): path to the `meridian`
     * binary whose `agent-message send` subcommand the wrapper invokes when an
     * agent calls the `mailbox` tool. The wrapper distribution
     * itself does not ship the `agent-message` subcommand (deliberately —
     * only `app-server-serve-iroh` is built into `meridian-iroh-wrapper`); the
     * operator deploys the developer `meridian` binary separately and points
     * this option at it. Empty string disables the tool entirely (the
     * registry drops `mailbox` and the agent sees no Iroh surface).
     */
    private val meridianBinary by option(
        "--meridian-binary",
        envvar = "LETTA_MERIDIAN_BINARY",
        help = "Path to the `meridian` CLI binary whose `agent-message send` subcommand " +
            "the wrapper invokes when an agent calls `mailbox`. Empty disables " +
            "the tool. Default: empty (no Iroh agent-to-agent tool advertised). On Windows the " +
            "tool always sends in-process and this option is ignored.",
    ).default("")

    /** letta-mobile-jna0o.4: the local `meridian/tools/1` endpoint; off unless --agent-tools-mode cli. */
    private val meridianTools by MeridianToolsOptions()

    private val access by IrohAccessOptions()

    private val lettaCommand by option(
        "--letta-command",
        envvar = "LETTA_COMMAND",
        help = "Executable used to spawn the owned App Server child (default 'letta'). " +
            "Only used with --own-app-server.",
    ).default("letta")

    /** The owned App Server's patch loader boot summary, read from its output for `node.info`. */
    private val runtimePatches = RuntimePatchBootLineObserver()

    @Suppress("NoDetachedCoroutineLifecycle")
    override fun run() = runBlocking {
        val relay = hostRelayConfig(relayUrls, coreOptions.directOnly)
        if (notebookGrantsFile != null) ca.oculair.baken.wrapper.notebook.requireNotebookHostDurability()
        val host = WrapperHostResources(CoroutineScope(Dispatchers.IO))
        runWithLifecycleCleanup(
            scope = host.scope,
            cleanup = {
                // Drain while the endpoint can still relay final frames. Close the child last.
                cleanupAfterDrain(
                    drain = { drainActiveTurnsBeforeShutdown(host.irohEndpoint, shutdownDrainBound(shutdownDrainSeconds)) },
                    cleanup = { host.stop() },
                    closeOwned = { host.ownedServer?.close() },
                )
            },
        ) {
            host.startServing(relay)
            awaitServerLoop()
        }
    }

    private suspend fun WrapperHostResources.startServing(relay: IrohRelayConfig) {
        val backendDir = effectiveA2aBackendDir(localBackendDir, ownAppServer, System.getProperty("user.home"))
        coreOptions.validateLegacyLaunch(ownAppServer, backendDir)
        val coreNetwork = coreOptions.network(irohSecretKeyPath, irohPort)
        val authPolicy = resolveAuthPolicy()
        val pairingService = access.pairingService(::println, canvasMountsEnabled = enableCanvasMounts)

        println("[iroh-app-server] Starting Iroh endpoint...")

        val (store, protocol) = initNotebookSync(scope) { irohEndpoint }
        notebookStore = store
        notebookProtocol = protocol
        val canvasRelay = startCanvasRelay(scope)
        upgradePairedDevicesForCanvasMounts(CanvasMountOptions(enableCanvasMounts, irohSecretKeyPath), access.pairedPeerStorePath())
            ?.let { println("[iroh-app-server] Canvas mounts: paired-device capability upgrade $it") }
        val a2aClient = java.util.concurrent.atomic.AtomicReference<AppServerClient?>()
        val a2a = earlyA2aWiring(a2aClient, scope, backendDir) { irohEndpoint }
        // A plug-in may receive tools before the core supplies its writer gate.
        if (coreOptions.enabled) a2a?.wakePlacement?.gate = AgentPlacementGate { InputAdmission.Unavailable }
        val secrets = hostSecretRequests(authPolicy, System.getProperty("baken.secretDirectory"))
        val registry = buildProductionExternalToolRegistry(a2a, secrets?.second.orEmpty())
        pluginHost = startPluginHost(PluginHostFlags(pluginsMode, pluginsDir, appAgents), pluginCanvas, registry, scope)
        val node = NodeComposition(
            config = nodeConfig(relay, mailboxStore = a2a?.mailboxStore),
            ports = nodePorts(registry),
            scope = scope,
        )

        ownedServer = if (ownAppServer) ownedAppServerHost(scope, requireNotNull(backendDir)) else null
        core = bindOwnedCore(scope, ownedServer, backendDir, coreNetwork)?.also { it.installControls(node) }
        val placement = core?.placement ?: AgentPlacementGate.Open
        a2a?.wakePlacement?.gate = placement
        val endpoint = node.endpoint(
            NodeEndpointParts(
                authPolicy, pairingService, canvasRelay, listOfNotNull(notebookProtocol, a2a?.receiver),
                placement = placement,
            ),
        )
        irohEndpoint = endpoint
        endpoint.attachAppToolRelay(appToolRelay)
        endpoint.create()
        printDialInfo(endpoint)
        a2a?.let { publishA2aHost(it, endpoint, backendDir) }

        val connection = connectRuntime(node, registry)
        a2aClient.set(connection.client)
        if (connection.client != null) a2a?.wakeController?.set(connection.controller)

        canvasMountRoutes = canvasMounts?.routes(authPolicy, connection.client, endpoint.conversationViewers())
        node.installAdminRpc(
            endpoint = endpoint,
            connection = connection,
            extras = NodeAdminExtras(
                pairingService = pairingService,
                pairingQr = access.pairingQrConfig(endpoint, irohSecretKeyPath),
                pluginRoutes = pluginHost?.let { ca.oculair.baken.data.controller.node.iroh.PluginAdminHandlers(it, pluginCanvas.assets) },
                canvasMountRoutes = canvasMountRoutes,
                voiceMemoryDir = voiceMemoryDir(backendDir),
                hostRoutes = listOfNotNull(secrets?.first, notebookGrantRoutes(notebookStore), backendDir?.let { chatRoutes(scope, it) }),
            ),
        )

        // Start the tools socket, then accept connections
        node.start(endpoint, connection)
        announceNearby(endpoint, pairingService != null)
        println("[iroh-app-server] Listening on Iroh... (Ctrl+C to stop)")
    }

    private suspend fun WrapperHostResources.connectRuntime(
        node: NodeComposition,
        registry: ExternalToolRegistry,
    ): NodeAppServerConnection {
        val ownedLease = ownedServer?.let { startOwnedAppServer(it, scope) }
        val connection = ownedLease?.let { node.connect(it, registry) }
            ?: node.connect(appServerUrl?.let(AppServerEndpoint::fromWebSocketUrl), registry)
        // Placement must guard the connected engine before peer requests can reach it.
        core?.start(connection.controller)
        core?.let { coreOptions.connect(it) }
        core?.peerText()?.let { println(it) }
        return connection
    }

    /**
     * The a2a protocol must be registered before the endpoint binds (ALPNs are fixed at bind); its
     * App Server client is created after, so the receiver reads [client] late and the activity
     * target reads the endpoint through [endpoint] once it exists.
     */
    private fun earlyA2aWiring(
        client: java.util.concurrent.atomic.AtomicReference<AppServerClient?>,
        scope: CoroutineScope,
        backendDir: java.io.File?,
        endpoint: () -> IrohNodeEndpoint?,
    ) = a2aWiringOrNull(
        client::get,
        scope,
        ca.oculair.baken.data.controller.node.iroh.ConversationChangeTarget { frame ->
            endpoint()?.conversationActivityTarget()?.broadcast(frame)
        },
        backendDir,
    )

    private fun a2aConfig(): A2aWiringConfig {
        val irohHome = java.io.File(
            System.getenv("LETTA_IROH_HOME") ?: ca.oculair.baken.data.bakenhome.BakenHome.file("iroh").path,
        )
        return A2aWiringConfig(
            identityDir = a2aIdentityDir?.let { java.io.File(it) } ?: java.io.File(irohHome, "identities"),
            addressBook = a2aAddressBook?.let { java.io.File(it) } ?: java.io.File(irohHome, "agent-addresses.kv"),
            enforceSenderAuth = a2aSenderAuth == A2A_SENDER_AUTH_ENFORCE,
        )
    }

    /** letta-mobile-by4vm.112: the a2a protocol handler for the host endpoint, or null when disabled. */
    private fun a2aWiringOrNull(
        client: () -> AppServerClient?,
        scope: CoroutineScope,
        activityTarget: ca.oculair.baken.data.controller.node.iroh.ConversationChangeTarget,
        backendDir: java.io.File?,
    ): A2aWiring? {
        if (a2aPort < 0) {
            println("[iroh-app-server] a2a receiver: DISABLED (--a2a-port=$a2aPort)")
            return null
        }
        return runCatching { buildA2aWiring(a2aConfig(), client, backendDir, scope = scope, activityTarget = activityTarget) }
            .onFailure { println("[iroh-app-server] a2a receiver: DISABLED (${it.message})") }
            .getOrNull()
    }

    /** Write the host's address-book record once the endpoint is bound; the receiver itself is already served. */
    private suspend fun publishA2aHost(wiring: A2aWiring, endpoint: IrohNodeEndpoint, backendDir: java.io.File?) {
        val config = a2aConfig()
        runCatching { publishHost(config, endpoint.addr(), wiring.addressStore) }
            .onSuccess { record ->
                println(
                    "[iroh-app-server] a2a receiver: ON host endpoint " +
                        "(node=${record.nodeIdHex}, alpn=/letta/a2a/0, " +
                        "address_book=${config.addressBook.absolutePath}, " +
                        "local_backend=${backendDir?.absolutePath ?: "UNSET (membership gate disabled)"})",
                )
            }
            .onFailure {
                println("[iroh-app-server] a2a host record: NOT published (${it.message}). Check ${config.addressBook} is writable.")
            }
    }

    internal suspend fun awaitServerLoop() {
        while (true) {
            delay(1.seconds)
        }
    }

    private suspend fun initNotebookSync(
        scope: CoroutineScope,
        endpointProvider: () -> IrohNodeEndpoint?,
    ): Pair<NotebookLocalStore?, AutomergeIrohRepoProtocol?> {
        val peers = parseNotebookPeers(notebookDir, notebookPeerIds, notebookGrantsFile)
        require(notebookGrantsFile == null || !notebookGrantsFile.isNullOrBlank()) {
            "--notebook-grants-file must not be blank"
        }
        require(notebookAuthorityDir == null || !notebookGrantsFile.isNullOrBlank()) {
            "--notebook-authority-dir requires --notebook-grants-file"
        }
        require(notebookGrantsFile == null || notebookDir != null || !notebookAuthorityDir.isNullOrBlank()) {
            "--notebook-grants-file requires a notebook directory"
        }
        val directory = notebookAuthorityDir ?: notebookDir ?: return null to null
        val keyFile = requireNotNull(irohSecretKeyPath) {
            "Notebook storage requires --iroh-secret-key-file for stable peer identity"
        }
        val peerId = IrohNodeIdentity.nodeIdHexFromSecretBytes(FileIrohSecretKeyStore(keyFile).loadOrCreate())
        val store = NotebookLocalStore(java.nio.file.Path.of(directory), peerId).also {
            if (notebookGrantsFile != null) it.requireGrantIsolation()
        }
        val protocol = peers?.let {
            AutomergeIrohRepoProtocol(store.repoForSync(), it, scope) { remote, alpn ->
                checkNotNull(endpointProvider()) { "Iroh endpoint not started" }.connect(remote, alpn)
            }
        }
        return store to protocol
    }

    /** The node's configuration from this command's options. */
    private fun nodeConfig(relay: IrohRelayConfig, mailboxStore: ca.oculair.baken.data.mailbox.AgentMailboxStore? = null) = NodeConfig(
        modelExposureFile = resolvedModelExposureFile(),
        requestTimeoutMs = requestTimeout.toLong(),
        endpoint = NodeEndpointConfig(
            bindAddr = "$irohBindIpv4:$irohPort",
            announce = announcedSockets(irohAnnounce, irohPort),
            secretKeyPath = irohSecretKeyPath,
            relay = relay,
        ),
        admin = NodeAdminConfig(
            vibesyncBaseUrl = vibesyncBaseUrl,
            beadsBaseUrl = beadsBaseUrl,
            beadsTokenFile = beadsTokenFile,
            subagentRegistryFile = subagentRegistryFile,
            skillsDir = skillsDir,
            localBackendDir = localBackendDir ?: System.getenv("LETTA_LOCAL_BACKEND_DIR"),
            runRecordsFile = wrapperStores.runRecordsFile,
            mailboxStore = mailboxStore,
        ),
        identity = NodeIdentityConfig(
            appVersion = AppServerServeIrohCommand::class.java.`package`?.implementationVersion ?: NodeInfoWire.UNKNOWN,
        ),
    )

    /**
     * The node ports on this OS's bindings: the external App Server's identity from its PID file and
     * the local `meridian/tools/1` endpoint over the registry the controller advertises, binding
     * callers to the shell calls seen on the App Server frames this host relays, and the runtime patch set
     * an owned App Server's boot line reports, or for an external App Server the status file its patch
     * loader writes. An owned App Server leaves the identity unknown here.
     */
    private fun nodePorts(registry: ExternalToolRegistry) = hostNodePorts(
        bindings = hostBindings,
        identitySource = AppServerProcessSource.PidFile(
            serverUrl = appServerUrl.takeUnless { ownAppServer },
            pidFile = appServerPidFile?.let(java.nio.file.Path::of),
        ),
        runtimePatches = runtimePatchSource(
            ownAppServer && (!coreOptions.enabled || runtimePatchStatusFile.isNullOrBlank()),
            runtimePatches,
            runtimePatchStatusFile,
        ),
        // Built when the node starts the socket, not here: the registry must not be evaluated
        // before the canvas relay has supplied the host's canvas tools.
        toolsSocket = NodeToolsSocket { scope, client ->
            hostBindings.toolsSocket(
                meridianTools.config(cliServed = agentToolsPolicy.servesCli()),
                registry,
                ::println,
            ).start(scope, client)
        },
    )

    /** This OS's node bindings, chosen once for the process. */
    private val hostBindings: NodeHostBindings by lazy { NodeHostBindings.current() }

    /** The notebook grant methods over [notebooks], or null without `--notebook-grants-file`. */
    private fun notebookGrantRoutes(notebooks: NotebookLocalStore?): AdminRpcRoutes? = notebookGrantsFile?.let { file ->
        AdminRpcRoutes { router ->
            val store = requireNotNull(notebooks) { "Notebook grants require a notebook store" }
            val requestedGrantPath = java.nio.file.Path.of(file).toAbsolutePath().normalize()
            val grantPath = requireNotNull(requestedGrantPath.parent).toRealPath().resolve(requestedGrantPath.fileName)
            val notebookPath = java.nio.file.Path.of(notebookAuthorityDir ?: requireNotNull(notebookDir)).toRealPath()
            require(!grantPath.startsWith(notebookPath)) { "Notebook grants must be outside notebook storage" }
            ca.oculair.baken.wrapper.notebook.registerNotebookAdminRoutes(
                router, store, ca.oculair.baken.data.canvas.authority.FileNotebookGrantStore(grantPath),
            )
        }
    }

    internal suspend fun <T> runWithLifecycleCleanup(
        scope: CoroutineScope,
        cleanup: suspend () -> Unit,
        shutdownHookRegistry: (Thread) -> Unit = { Runtime.getRuntime().addShutdownHook(it) },
        shutdownHookDeregistry: (Thread) -> Unit = { runCatching { Runtime.getRuntime().removeShutdownHook(it) } },
        exitHandler: (Int) -> Nothing = { exitProcess(it) },
        action: suspend () -> T,
    ): T {
        val cleanupRan = java.util.concurrent.atomic.AtomicBoolean(false)
        suspend fun executeCleanup() {
            if (!cleanupRan.compareAndSet(false, true)) return
            cleanup()
        }

        val shutdownHook = Thread {
            runBlocking {
                executeCleanup()
            }
        }
        shutdownHookRegistry(shutdownHook)

        try {
            return action()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            System.err.println("[iroh-app-server] Error: ${e.message}")
            e.printStackTrace()
            withContext(NonCancellable) {
                shutdownHookDeregistry(shutdownHook)
                executeCleanup()
            }
            exitHandler(1)
        } finally {
            withContext(NonCancellable) {
                shutdownHookDeregistry(shutdownHook)
                executeCleanup()
            }
        }
    }

    /**
     * d6e8g.2: fail closed — refuse anonymous startup unless explicitly opted into
     * via the loudly named test/dev-only flag. Extracted from [run] to keep it
     * within complexity bounds.
     */
    private fun resolveAuthPolicy() = when (val resolution = access.resolvePolicy()) {
        is IrohAuthPolicyResolution.Secure -> resolution.policy
        is IrohAuthPolicyResolution.InsecureAccepted -> {
            System.err.println("[iroh-app-server] ${resolution.warning}")
            resolution.policy
        }
        is IrohAuthPolicyResolution.Refused -> {
            System.err.println("[iroh-app-server] ${resolution.error}")
            exitProcess(78)
        }
    }

    private fun bindOwnedCore(
        scope: CoroutineScope,
        server: LocalAppServerHost?,
        backend: java.io.File?,
        network: HeadlessCoreNetwork?,
    ): AlwaysOnCore? {
        if (!coreOptions.enabled) return null
        val bindings = WrapperCoreBindings(
            requireNotNull(server), requireNotNull(backend), lettaCommand, runtimePatchStatusFile,
            coreOptions.directory().resolve("runtime-profiles"),
        )
        ownedProfileEnvironment = bindings::profileLaunchEnvironment
        return coreOptions.bind(scope, bindings, network)
    }

    /** Set when the core node is on: its profile files for the owned App Server's spawn (runtime-host-v1 RH-12a). */
    @Volatile private var ownedProfileEnvironment: () -> Map<String, String> = ::emptyMap

    private fun ownedAppServerHost(scope: CoroutineScope, backendDir: java.io.File): LocalAppServerHost {
        return ownedLocalAppServerHost(listOf(lettaCommand), backendDir.path, scope, { ownedProfileEnvironment() }) { line ->
            System.err.println("[app-server] $line")
            runtimePatches.observe(line)
        }
    }

    /**
     * lgns8.18 (Path A): start the owned App Server and claim it. Takes the wrapper down when the
     * child exits (the owned host never restarts it), so the pair restarts together.
     */
    private suspend fun startOwnedAppServer(host: LocalAppServerHost, scope: CoroutineScope): LocalAppServerLease {
        println("[iroh-app-server] Starting owned App Server ($lettaCommand server)...")
        val lease = host.acquire()
        println("[iroh-app-server] Owned App Server ready at ${lease.serverUrl}")
        scope.launch {
            val code = host.health.first { it.needsForceRestart }.lastExitCode
            System.err.println("[iroh-app-server] Owned App Server child exited (code $code); shutting down wrapper.")
            exitProcess(if (code == 0) 0 else 70)
        }
        return lease
    }

    /**
     * letta-mobile-bn008-phase2-custom-tool (1vuec): build the production
     * [ExternalToolRegistry] for the wrapper.
     *
     * Whether the Iroh agent-message tool is offered (with capability
     * [ca.oculair.baken.data.controller.capability.Capability.AgentMessaging]
     * enabled) is the host bindings' call: on Linux only when
     * `--meridian-binary` points at a real binary, run as a subprocess; on
     * Windows always, sent in this process with no binary. Without it the
     * registry advertises only the host's own tools. The tool is constructed
     * with the wrapper's a2a identity / address-book directories so it reads
     * the same kv files the operator flow already populated.
     *
     * Test seam: `buildProductionExternalToolRegistryForTesting` exposes the
     * same logic without the class-private option fields.
     */
    /** The `agent-tools-mode` flag (jna0o.9), read once: the registry's offer and the CLI endpoint follow it. */
    private val agentToolsPolicy: ca.oculair.baken.data.meridian.AgentToolsModePolicy by lazy {
        ca.oculair.baken.data.meridian.AgentToolsModePolicy.parse(agentToolsMode, agentToolsModeOverrides)
            .getOrElse { throw com.github.ajalt.clikt.core.UsageError(it.message.orEmpty()) }
    }

    private fun buildProductionExternalToolRegistry(
        a2a: A2aWiring?,
        secretTools: List<ca.oculair.baken.data.controller.extras.HostExternalTool>,
    ): ExternalToolRegistry {
        val policy = agentToolsPolicy
        println("[iroh-app-server] Agent tools mode: ${policy.describe()}")
        val messaging = hostBindings.agentMessaging(meridianBinary)
        // An in-process sender reads this host's own a2a files (LETTA_IROH_HOME included); a
        // `meridian` subprocess keeps its own defaults unless a flag names a path.
        val a2aPaths = a2aConfig().takeIf { messaging?.runner != null }
        return policy.apply(
            buildProductionExternalToolRegistryForTesting(
                binary = messaging?.binary.orEmpty(),
                identityDir = a2aPaths?.identityDir?.path ?: a2aIdentityDir,
                addressStore = a2aPaths?.addressBook?.path ?: a2aAddressBook,
                localBackendDir = localBackendDir,
                hostTools = secretTools + hostCanvasTools + ca.oculair.baken.data.shell.layout.edit.ShellLayoutRelay.hostTools(appToolRelay),
                runner = messaging?.runner,
                mailboxStore = a2a?.mailboxStore,
                mailboxPlacement = a2a?.wakePlacement?.takeIf { coreOptions.enabled },
            ),
        )
    }

    /**
     * The canvas relay every app connected here shares boards through, and the canvas_* tools the
     * agents this host serves get, answered from the relay's log (letta-mobile-aknkw): they work on
     * every runtime the host starts, app connected or not. Called in [run] before the controller is
     * built, so its registry carries the tools.
     */
    private suspend fun startCanvasRelay(scope: CoroutineScope): ca.oculair.baken.data.transport.iroh.IrohCanvasRelay {
        val home = System.getProperty("user.home") ?: "."
        val canvasOps = canvasOpsDir?.let { java.nio.file.Path.of(it) }
            ?: java.nio.file.Path.of(home, ca.oculair.baken.data.bakenhome.BakenHome.DIRECTORY, "canvas-relay", "topics")
        val canvasAssets = canvasAssetsDir?.let { java.nio.file.Path.of(it) }
            ?: java.nio.file.Path.of(home, ca.oculair.baken.data.bakenhome.BakenHome.DIRECTORY, "canvas-relay", "assets")
        val canvasStore = ca.oculair.baken.data.canvas.FileCanvasRelayStore(canvasOps)
        val assetStore = ca.oculair.baken.data.storage.FileAssetStore(canvasAssets.toFile())
        val canvasRelay = ca.oculair.baken.data.transport.iroh.IrohCanvasRelay(scope = scope, store = canvasStore, assets = assetStore)
        val canvasDirectory = canvasOps.resolveSibling("host-canvases.json")
        val pluginKinds = ca.oculair.baken.data.plugin.host.LateBoundPluginKinds()
        val hostCanvases = ca.oculair.baken.data.canvas.FileHostCanvasDirectory(canvasDirectory)
        canvasMounts = CanvasMountWiring.of(
            CanvasMountOptions(enableCanvasMounts, irohSecretKeyPath),
            canvasDirectory.toAbsolutePath().parent,
            HostCanvasRecords(hostCanvases, canvasStore),
            scope,
        )
        val backend = ca.oculair.baken.data.canvas.HostCanvasBackend(
            relay = canvasRelay.host,
            store = canvasStore,
            directory = hostCanvases,
            kinds = pluginKinds,
            mounts = canvasMounts?.toolLookupFor(meridianTools.config(cliServed = agentToolsPolicy.servesCli()).binding, ::println)
                ?: ca.oculair.baken.data.canvas.mount.lookup.HostCanvasMountLookup.none(),
        )
        hostCanvasTools = ca.oculair.baken.data.canvas.HostCanvasTools.all(backend)
        pluginCanvas = PluginHostCanvas(backend, assetStore, pluginKinds)
        println("[iroh-app-server] Canvas relay: ON (ops: $canvasOps, assets: $canvasAssets, " +
            "agent tools: ${hostCanvasTools.size}, directory: $canvasDirectory)")
        println("[iroh-app-server] Canvas mounts: ${if (canvasMounts != null) "ON (pending security review)" else "OFF"}")
        return canvasRelay
    }

    private fun resolvedModelExposureFile(): String =
        ca.oculair.baken.data.controller.node.iroh.FileModelExposureStore.resolvePath(wrapperStores.modelExposureFile, canvasOpsDir)

    /** The canvas side plugins place through, set by [startCanvasRelay]. */
    private lateinit var pluginCanvas: PluginHostCanvas

    /**
     * Relays the tools that act on the app on screen (shell_layout) to the app viewing the caller's
     * conversation; its tools join the host tools, and the endpoint routes their calls.
     */
    private val appToolRelay = ca.oculair.baken.data.shell.layout.edit.ShellLayoutRelay.host()

    /** Canvas mounts, built by [startCanvasRelay] only with `--enable-canvas-mounts`. */
    private var canvasMounts: CanvasMountWiring? = null

    /** The canvas mount routes, built in [run] once the App Server client exists; null keeps them unregistered. */
    private var canvasMountRoutes: ca.oculair.baken.data.controller.node.iroh.AdminRpcRoutes? = null

    /** The host's canvas_* tools, set by [startCanvasRelay]. */
    private var hostCanvasTools: List<ca.oculair.baken.data.controller.extras.HostExternalTool> = emptyList()

    /**
     * Print the dialable NodeID/ticket, plus the short `iroh://<node-id>@<host:port>`
     * form. The short form is only meaningful when the port is pinned; with a
     * random port it rotates like the ticket does.
     */
    private fun printDialInfo(irohEndpoint: IrohNodeEndpoint) {
        val nodeId = irohEndpoint.nodeIdHex()
        println("[iroh-app-server] Node ID: $nodeId")
        println("[iroh-app-server] Ticket: ${irohEndpoint.ticketString()}")
        val port = irohPort.toIntOrNull() ?: 0
        val local = when {
            port <= 0 -> emptyList()
            irohBindIpv4 == "0.0.0.0" -> lanAddresses(port)
            else -> listOf("$irohBindIpv4:$port")
        }
        val lanAddrs = (local + announcedSockets(irohAnnounce, irohPort)).distinct()
        if (lanAddrs.isNotEmpty()) {
            println("[iroh-app-server] Short URL: iroh://$nodeId@${lanAddrs.joinToString(",")}")
        }
    }

    private fun lanAddresses(port: Int): List<String> = try {
        val addrs = java.net.NetworkInterface.getNetworkInterfaces().asSequence()
            .filter { isRealNetworkInterface(it) }
            .flatMap { iface ->
                iface.inetAddresses.asSequence()
                    .filterIsInstance<java.net.Inet4Address>()
                    .map { "${it.hostAddress}:$port" }
            }
            .toList()
        sortDirectAddresses(addrs)
    } catch (_: Exception) {
        emptyList()
    }
}

/** Accept only canonical IPv4 literals; never resolve a name or permit an embedded port. */
internal fun isBindIpv4(value: String): Boolean {
    val parts = value.split('.')
    return parts.size == 4 && parts.all { it.toUByteOrNull()?.toString() == it }
}

/** The shutdown drain bound from the CLI option: a negative value clamps to zero (close at once). */
internal fun shutdownDrainBound(seconds: Int): Duration = seconds.coerceAtLeast(0).seconds

/**
 * The shutdown drain bound the wrapper runs with when the option is absent: five minutes (the
 * scale of a turn's 300s idle watchdog), matched by the systemd unit's `TimeoutStopSec=360s`
 * (bound + a minute for the final close).
 */
internal const val DEFAULT_SHUTDOWN_DRAIN_SECONDS = 300

/**
 * Drains [endpoint]'s active turns before the shutdown that follows closes its App Server
 * connection: the endpoint refuses new turn inputs ([IrohNodeEndpoint.beginShutdownDrain]) and
 * waits for the live ones up to [bound], so the close cancels no in-flight turn with cause
 * "transport". A second shutdown signal — delivered to [registerShutdownCutSignals]'s cut — or the
 * bound ends the wait; either way the caller proceeds to the normal close. No endpoint (or none
 * that started a turn host) drains nothing and returns at once.
 */
internal suspend fun drainActiveTurnsBeforeShutdown(
    endpoint: IrohNodeEndpoint?,
    bound: Duration,
    registerCutSignal: (() -> Unit) -> AutoCloseable = ::registerShutdownCutSignals,
) {
    if (endpoint == null || !endpoint.beginShutdownDrain(bound)) return
    registerCutSignal(endpoint::cutShutdownDrainWait).use { endpoint.awaitShutdownDrain() }
}

/**
 * Cuts a shutdown drain at once when a second shutdown signal arrives: installs SIGTERM and
 * SIGINT handlers over the JVM's own (the first signal already began the drain through its
 * shutdown hook; empirically the handler can be installed and reached mid-shutdown on OpenJDK 21).
 * Closing the returned handle restores the previous handlers, so anything after the drain sees
 * the JVM's default signal behaviour again.
 */
internal fun registerShutdownCutSignals(cut: () -> Unit): AutoCloseable {
    val installed = listOf("TERM", "INT").mapNotNull { name ->
        runCatching {
            val signal = sun.misc.Signal(name)
            val previous = sun.misc.Signal.handle(signal) { cut() }
            name to previous
        }.getOrNull()
    }
    return AutoCloseable {
        installed.forEach { (name, previous) ->
            runCatching { sun.misc.Signal.handle(sun.misc.Signal(name), previous ?: sun.misc.SignalHandler.SIG_DFL) }
        }
    }
}

/**
 * Runtime readiness is only truthful once the read lane needed by turn
 * preflight is usable. This wait runs inside runtime recovery, before its
 * supervisor emits `generation.ready`; later admin disconnects do not cancel
 * the already-ready runtime generation.
 */
internal suspend fun awaitManagementLaneReady(state: Flow<ReconnectingClientState>) =
    ca.oculair.baken.data.node.awaitManagementLaneReady(state)

/**
 * Helper to determine if a network interface is a real physical/routable interface
 * (excludes loopback, down, point-to-point, and virtual Docker/bridge interfaces).
 */
internal fun isRealNetworkInterfaceName(
    name: String,
    displayName: String? = null,
    flags: NetworkInterfaceFlags = NetworkInterfaceFlags(),
): Boolean {
    if (!flags.isUp || flags.isLoopback || flags.isPointToPoint) return false
    val nameLower = name.lowercase()
    val displayLower = (displayName ?: "").lowercase()
    val virtualKeywords = listOf(
        "docker", "br-", "veth", "virbr", "cni", "flannel", "tun", "tap", "dummy"
    )
    val isVirtual = virtualKeywords.any { keyword ->
        nameLower.contains(keyword) || displayLower.contains(keyword)
    } || nameLower.matches(Regex("^br[-_\\d].*"))
    return !isVirtual
}

internal fun isRealNetworkInterface(iface: java.net.NetworkInterface): Boolean {
    return try {
        isRealNetworkInterfaceName(
            name = iface.name,
            displayName = iface.displayName,
            flags = NetworkInterfaceFlags(iface.isUp, iface.isLoopback, iface.isPointToPoint),
        )
    } catch (_: Exception) {
        false
    }
}

/**
 * letta-mobile-bn008-phase2-custom-tool (1vuec): build the production
 * [ExternalToolRegistry] for the wrapper, given the resolved CLI binary path
 * and a2a directory overrides. Exposed at top level (instead of as a private
 * method on the CliktCommand) so unit tests in `:iroh-wrapper-cli` can drive
 * the same logic with throwaway binary paths without spinning up a clikt
 * invocation.
 *
 * Behavior:
 *  - `binary` blank and no [runner] => [ExternalToolRegistry.hostTools] of
 *    [hostTools] alone (nothing else; with none, the pre-1vuec behavior).
 *  - `binary` non-blank, or a [runner] (the in-process sender of the Windows
 *    bindings, which needs no binary) => registry advertises the Iroh
 *    agent-message tool with `agentMessaging` capability enabled, and [hostTools].
 *  - [hostTools] (the host's canvas_* tools, letta-mobile-aknkw) are advertised either way:
 *    they need no binary, only the canvas relay this host runs.
 *
 * The agent-message tool uses `identityDir` and `addressStore` only when
 * non-null — the underlying CLI falls back to its own defaults
 * (`~/.baken/iroh/identities`, `~/.baken/iroh/agent-addresses.kv`).
 */
internal fun buildProductionExternalToolRegistryForTesting(
    binary: String,
    identityDir: String?,
    addressStore: String?,
    localBackendDir: String? = null,
    hostTools: List<ca.oculair.baken.data.controller.extras.HostExternalTool> = emptyList(),
    runner: ca.oculair.baken.data.controller.extras.IrohCliRunner? = null,
    mailboxStore: ca.oculair.baken.data.mailbox.AgentMailboxStore? = null,
    mailboxPlacement: MailboxWakePlacement? = null,
): ExternalToolRegistry {
    if (binary.isBlank() && runner == null) {
        return ExternalToolRegistry.hostTools(hostTools)
    }
    val capabilities = RemoteCapabilities(agentMessaging = true)
    val tool = CustomIrohMessagingTool(
        binary = binary,
        identityDir = identityDir,
        addressStore = addressStore,
        runner = runner ?: ca.oculair.baken.data.controller.extras.defaultIrohCliRunnerOrNull(),
        mailbox = mailboxStore?.let {
            val port = ca.oculair.baken.data.node.host.StoreAuthorizedMailboxPort(it)
            mailboxPlacement?.guardClaims(port) ?: port
        },
    )
    val discovery = localBackendDir?.takeIf { it.isNotBlank() }?.let {
        AgentDiscoveryTool(LocalBackendAgentDiscoverySource(LocalBackendAdminStore(java.io.File(it))))
    }
    return ExternalToolRegistry.standard(
        capabilities = capabilities,
        customIrohMessagingTool = tool,
        agentDiscoveryTool = discovery,
        hostTools = hostTools,
    )
}

/**
 * Priority ranking for IP address strings. Lower number = higher priority.
 * Priority 0/1: Physical LAN IPs (eth*, wlan*, en*, wl* or 192.168.*, 10.*).
 * Priority 2: Other IPs.
 * Priority 3: Virtual Docker bridge IPs (e.g. 172.17.x.x - 172.31.x.x or virtual interfaces).
 */
internal fun directAddressPriority(address: String): Int {
    val ipStr = address.substringBefore(':').trim()
    val iface = try {
        java.net.InetAddress.getByName(ipStr)?.let { java.net.NetworkInterface.getByInetAddress(it) }
    } catch (_: Exception) {
        null
    }

    if (iface != null) {
        if (!isRealNetworkInterface(iface)) {
            return 3
        }
        val name = iface.name.lowercase()
        if (name.startsWith("eth") || name.startsWith("wlan") || name.startsWith("en") || name.startsWith("wl")) {
            return 0
        }
    }

    if (ipStr.startsWith("192.168.") || ipStr.startsWith("10.")) {
        return 1
    }

    if (isDockerBridgeIp(ipStr)) {
        return 3
    }

    return 2
}

internal fun isDockerBridgeIp(ip: String): Boolean {
    if (ip.startsWith("172.")) {
        val secondOctet = ip.split('.').getOrNull(1)?.toIntOrNull()
        if (secondOctet != null && secondOctet in 16..31) {
            return true
        }
    }
    return false
}

/**
 * Sorts direct address strings ("IP:port") so physical LAN IP addresses appear before Docker bridge IPs.
 */
internal fun sortDirectAddresses(directAddresses: List<String>): List<String> {
    return directAddresses.sortedWith(Comparator { addr1, addr2 ->
        val p1 = directAddressPriority(addr1)
        val p2 = directAddressPriority(addr2)
        if (p1 != p2) p1.compareTo(p2) else addr1.compareTo(addr2)
    })
}

internal fun effectiveA2aBackendDir(explicit: String?, ownAppServer: Boolean, home: String?): java.io.File? =
    explicit?.takeIf { it.isNotBlank() }?.let { java.io.File(it) }
        ?: if (ownAppServer) java.io.File(requireNotNull(home?.takeIf { it.isNotBlank() }) {
            "user.home is required for the owned App Server default; set --local-backend-dir"
        }, ".letta/lc-local-backend") else null

/**
 * Where `node.info` reads the App Server's runtime patch set: an owned App Server's boot line through
 * [bootLines], else the external App Server's patch loader status file at [statusFile], else nowhere.
 */
internal fun runtimePatchSource(
    ownAppServer: Boolean,
    bootLines: RuntimePatchSetSource,
    statusFile: String?,
): RuntimePatchSetSource = when {
    ownAppServer -> bootLines
    !statusFile.isNullOrBlank() -> java.nio.file.Path.of(statusFile).let { path ->
        RuntimePatchStatusFileSource { readSmallFile(path) }
    }
    else -> RuntimePatchSetSource.Unknown
}

/** The status file holds one short line; anything larger is not the loader's file and is not read. */
private const val RUNTIME_PATCH_STATUS_MAX_BYTES = 4096L

private fun readSmallFile(path: java.nio.file.Path): String? =
    path.takeIf { java.nio.file.Files.isRegularFile(it) && java.nio.file.Files.size(it) <= RUNTIME_PATCH_STATUS_MAX_BYTES }
        ?.let { java.nio.file.Files.readString(it) }

/**
 * Where the host reads each agent's `voice` memory block: the effective backend directory
 * ([effectiveA2aBackendDir], which is the owned App Server's own directory under `--own-app-server`),
 * else `LETTA_LOCAL_BACKEND_DIR` ([environmentDir]); null when neither names one, so no voice cores
 * are read.
 */
internal fun voiceMemoryDir(effectiveBackendDir: java.io.File?, environmentDir: String?): java.io.File? =
    effectiveBackendDir ?: environmentDir?.takeIf { it.isNotBlank() }?.let { java.io.File(it) }

/** [voiceMemoryDir] with this process's `LETTA_LOCAL_BACKEND_DIR`. */
internal fun voiceMemoryDir(effectiveBackendDir: java.io.File?): java.io.File? =
    voiceMemoryDir(effectiveBackendDir, System.getenv("LETTA_LOCAL_BACKEND_DIR"))

internal suspend fun cleanupAfterDrain(drain: suspend () -> Unit, cleanup: suspend () -> Unit, closeOwned: () -> Unit) {
    try {
        drain()
        cleanup()
    } finally {
        // The owned child must outlive the drain, including on cleanup failure.
        runCatching { closeOwned() }
    }
}

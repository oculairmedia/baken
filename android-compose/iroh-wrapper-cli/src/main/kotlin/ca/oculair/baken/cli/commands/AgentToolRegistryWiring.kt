package ca.oculair.baken.cli.commands

import ca.oculair.baken.cli.commands.a2a.MailboxWakePlacement
import ca.oculair.baken.data.controller.capability.RemoteCapabilities
import ca.oculair.baken.data.controller.extras.AgentDiscoveryTool
import ca.oculair.baken.data.controller.extras.CustomIrohMessagingTool
import ca.oculair.baken.data.controller.extras.ExternalToolRegistry
import ca.oculair.baken.data.controller.extras.HostExternalTool
import ca.oculair.baken.data.controller.extras.IrohCliRunner
import ca.oculair.baken.data.controller.node.iroh.AdminRpcRoutes
import ca.oculair.baken.data.controller.node.iroh.LocalBackendAdminStore
import ca.oculair.baken.data.controller.node.iroh.LocalBackendAgentDiscoverySource
import ca.oculair.baken.data.controller.node.iroh.auth.IrohAuthPolicy
import ca.oculair.baken.data.controller.node.iroh.secrets.HostSecretRequests
import ca.oculair.baken.data.controller.node.iroh.secrets.hostSecretRequests
import ca.oculair.baken.data.mailbox.AgentMailboxStore
import ca.oculair.baken.data.node.host.StoreAuthorizedMailboxPort
import ca.oculair.baken.data.transport.appserver.AppServerClient
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference

/**
 * The external tools the production wrapper offers its agents: the Iroh agent-message tool, the
 * agent-discovery tool and the host's own tools (canvas, shell layout, and the `secret_request`
 * tool once [SecretRequestsWiring] has built it).
 *
 * It lives apart from `AppServerServeIrohCommand` so that command keeps a size a reader can hold in
 * one piece, and so the same wiring can be driven in a test without a CLI invocation
 * (`buildProductionExternalToolRegistryForTesting`).
 */
internal class AgentToolRegistryWiring(
    private val binary: String,
    private val identityDir: String?,
    private val addressStore: String?,
    private val localBackendDir: String?,
    private val hostTools: List<HostExternalTool>,
    private val runner: IrohCliRunner?,
    private val mailboxStore: AgentMailboxStore?,
    private val mailboxPlacement: MailboxWakePlacement?,
) {
    /**
     * - [binary] blank and no [runner] => [ExternalToolRegistry.hostTools] of [hostTools] alone
     *   (nothing else; with none, the pre-1vuec behavior).
     * - [binary] non-blank, or a [runner] (the in-process sender of the Windows bindings, which
     *   needs no binary) => the registry advertises the Iroh agent-message tool with
     *   `agentMessaging` capability enabled, and [hostTools].
     * - [hostTools] (the host's canvas_* tools, letta-mobile-aknkw, and the secret request tool,
     *   letta-mobile-n2stx.2.4) are advertised either way: they need no binary, only what the
     *   host itself runs. The agent-message tool uses [identityDir] and [addressStore] only when
     *   non-null — the underlying CLI falls back to its own defaults
     *   (`~/.baken/iroh/identities`, `~/.baken/iroh/agent-addresses.kv`).
     */
    fun build(): ExternalToolRegistry {
        if (binary.isBlank() && runner == null) {
            return ExternalToolRegistry.hostTools(hostTools)
        }
        val tool = CustomIrohMessagingTool(
            binary = binary,
            identityDir = identityDir,
            addressStore = addressStore,
            runner = runner ?: ca.oculair.baken.data.controller.extras.defaultIrohCliRunnerOrNull(),
            mailbox = mailboxStore?.let {
                val port = StoreAuthorizedMailboxPort(it)
                mailboxPlacement?.guardClaims(port) ?: port
            },
        )
        val discovery = localBackendDir?.takeIf { it.isNotBlank() }?.let {
            AgentDiscoveryTool(LocalBackendAgentDiscoverySource(LocalBackendAdminStore(java.io.File(it))))
        }
        return ExternalToolRegistry.standard(
            capabilities = RemoteCapabilities(agentMessaging = true),
            customIrohMessagingTool = tool,
            agentDiscoveryTool = discovery,
            hostTools = hostTools,
        )
    }
}

/**
 * The secret request feature of the serving host — its six admin RPC `[routes]` and the
 * `secret_request` `[tools]` its agents call — or nothing at all when the host may not offer them.
 *
 * What a person types is written to the App Server's own per-agent secret store, over the local
 * connection the wrapper holds to that App Server, so the requesting agent finds it as `$NAME` in
 * the commands it runs. Nothing is written to a file of this host's own. The journal of open
 * requests lives in a directory of this host's data folder, created on first use with owner-only
 * rights, so no operator sets anything up.
 *
 * The agent store is reachable only once the wrapper has connected, so [wired] is called at that
 * point with the connection's client; [routes] and [tools] answer nothing before it, which is
 * exactly when the host must not advertise the feature either.
 */
internal class SecretRequestsWiring(
    private val policy: IrohAuthPolicy,
    private val directory: Path,
) {
    private var built: HostSecretRequests? = null
    private var withheld = false

    /** The routes to install, or null before [wired] and when the host may not offer the feature. */
    val routes: AdminRpcRoutes? get() = built?.routes

    /** The tools to offer, empty before [wired] and when the host may not offer the feature. */
    val tools: List<HostExternalTool> get() = built?.tools.orEmpty()

    /**
     * Builds the feature over the App Server connection in [client] (the wrapper's local
     * connection, read at each call so a reconnect is seen). The first call decides: later ones
     * change nothing. Answers this wiring.
     */
    fun wired(client: AtomicReference<AppServerClient?>): SecretRequestsWiring = apply {
        if (built != null || withheld) return@apply
        built = hostSecretRequests(policy, directory) { client.get() }
        withheld = built == null
    }

    /** The data directory the request journal lives in, under the user's home. */
    companion object {
        /** The default directory: the host's own data folder, `~/.baken/secret-requests`. */
        fun defaultDirectory(): Path = ca.oculair.baken.data.bakenhome.BakenHome.path(DIRECTORY)

        private const val DIRECTORY = "secret-requests"
    }
}

/**
 * letta-mobile-bn008-phase2-custom-tool (1vuec): build the production [ExternalToolRegistry] for
 * the wrapper from the resolved CLI binary path and a2a directory overrides, without a clikt
 * invocation. The rules it follows are [AgentToolRegistryWiring]'s; this seam only names them for
 * tests in `:iroh-wrapper-cli`.
 */
internal fun buildProductionExternalToolRegistryForTesting(
    binary: String,
    identityDir: String?,
    addressStore: String?,
    hostTools: List<HostExternalTool> = emptyList(),
    runner: IrohCliRunner? = null,
    mailbox: WakingMailbox? = null,
): ExternalToolRegistry = AgentToolRegistryWiring(
    binary = binary,
    identityDir = identityDir,
    addressStore = addressStore,
    localBackendDir = mailbox?.localBackendDir,
    hostTools = hostTools,
    runner = runner,
    mailboxStore = mailbox?.store,
    mailboxPlacement = mailbox?.placement,
).build()

/**
 * The mailbox a registry wakes agents through, with the placement that decides whether it may; and
 * the local backend directory its agent-discovery tool reads. Both are the test seam's optional
 * halves, so the seam keeps a parameter list a caller can read in one line.
 */
internal class WakingMailbox(
    val store: AgentMailboxStore,
    val placement: MailboxWakePlacement? = null,
    val localBackendDir: String? = null,
)

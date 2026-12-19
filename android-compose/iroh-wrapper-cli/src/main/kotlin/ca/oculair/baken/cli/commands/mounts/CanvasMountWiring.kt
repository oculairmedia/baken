package ca.oculair.baken.cli.commands.mounts

import ca.oculair.baken.data.canvas.CanvasRelayStore
import ca.oculair.baken.data.canvas.HostCanvasCaller
import ca.oculair.baken.data.canvas.HostCanvasDirectory
import ca.oculair.baken.data.canvas.mount.lookup.HostCanvasMountLookup
import ca.oculair.baken.data.controller.node.iroh.AdminRpcRoutes
import ca.oculair.baken.data.controller.node.iroh.ConversationViewers
import ca.oculair.baken.data.controller.node.iroh.FileIrohSecretKeyStore
import ca.oculair.baken.data.controller.node.iroh.IrohNodeIdentity
import ca.oculair.baken.data.controller.node.iroh.auth.IrohAuthPolicy
import ca.oculair.baken.data.controller.node.iroh.mounts.CanvasMountCatalog
import ca.oculair.baken.data.controller.node.iroh.mounts.CanvasMountRoutes
import ca.oculair.baken.data.controller.node.iroh.mounts.CanvasMountSources
import ca.oculair.baken.data.controller.node.iroh.mounts.CanvasMountStoreLocation
import ca.oculair.baken.data.controller.node.iroh.mounts.CanvasMountToolLookup
import ca.oculair.baken.data.controller.node.iroh.mounts.directory.CanvasMountDirectory
import ca.oculair.baken.data.controller.node.iroh.mounts.upgrade.CanvasMountDeviceUpgrade
import ca.oculair.baken.data.meridian.endpoint.MeridianCallerBindingMode
import ca.oculair.baken.data.model.HostId
import ca.oculair.baken.data.transport.appserver.AppServerClient
import java.nio.file.Path
import kotlinx.coroutines.CoroutineScope

/** The host canvas records the mount routes read: its agent canvas directory and its relay topic bindings. */
internal class HostCanvasRecords(val directory: HostCanvasDirectory, val relay: CanvasRelayStore)

/**
 * Opt-in (`--enable-canvas-mounts`) host wiring of the canvas mounts: the mount records live
 * in `canvas-mounts/` of the product-state directory that already holds `host-canvases.json`, under this host's
 * stable node id. Not for use until the security review of the canvas mount routes passes; without the flag nothing
 * is built, registered or advertised, and the canvas tools keep using each conversation's own canvas.
 */
internal class CanvasMountWiring private constructor(
    private val location: CanvasMountStoreLocation,
    private val catalog: CanvasMountCatalog,
    private val scope: CoroutineScope,
) {
    /** What the host canvas tools read to find the canvas a call naming none acts on. */
    val toolLookup: HostCanvasMountLookup<HostCanvasCaller> = CanvasMountToolLookup(location, scope)

    /**
     * The lookup the host canvas tools get under Meridian caller [binding]. Env-scoped binding lets an agent claim any
     * agent and conversation through its shell environment, so there, as defence in depth beside the backend's own
     * refusal of claimed scopes, the tools follow no mount at all ([log] says so once); devices' mount routes are
     * unaffected. Under live-call binding the tools get [toolLookup].
     */
    fun toolLookupFor(binding: MeridianCallerBindingMode, log: (String) -> Unit): HostCanvasMountLookup<HostCanvasCaller> {
        if (binding != MeridianCallerBindingMode.ENV_SCOPED) return toolLookup
        log(ENV_SCOPED_NOTICE)
        return HostCanvasMountLookup.none()
    }

    /**
     * The six canvas mount routes for [policy] (they register nothing under the anonymous test policy); null without an App
     * Server client, whose conversation and agent records the authority needs: incomplete wiring registers nothing.
     */
    fun routes(policy: IrohAuthPolicy, client: AppServerClient?, viewers: ConversationViewers): AdminRpcRoutes? =
        client?.let {
            CanvasMountRoutes(policy, location, CanvasMountSources(catalog, CanvasMountDirectory.appServer(it), viewers), scope)
        }

    companion object {
        /** The startup line printed when env-scoped Meridian binding turns the tools' mount lookup off. */
        const val ENV_SCOPED_NOTICE: String = "[iroh-app-server] Canvas mounts: agent canvas tools will NOT follow mounts " +
            "under --meridian-caller-binding env-scoped (claimed scopes); device mount routes still work"

        /** Null unless [options] enable mounts; then requires the secret key file that keeps the host id stable. */
        suspend fun of(options: CanvasMountOptions, productState: Path, records: HostCanvasRecords, scope: CoroutineScope): CanvasMountWiring? {
            if (!options.enabled) return null
            val keyFile = requireNotNull(options.secretKeyFile) {
                "--enable-canvas-mounts requires --iroh-secret-key-file for a stable host id"
            }
            val hostId = HostId(IrohNodeIdentity.nodeIdHexFromSecretBytes(FileIrohSecretKeyStore(keyFile).loadOrCreate()))
            val catalog = CanvasMountCatalog(records.directory, records.relay)
            return CanvasMountWiring(CanvasMountStoreLocation(productState, hostId), catalog, scope)
        }
    }
}

/** The operator's choices: [enabled] is `--enable-canvas-mounts` (default off); [secretKeyFile] the node key file. */
internal class CanvasMountOptions(val enabled: Boolean, val secretKeyFile: String?)

/**
 * Owner decision D7: the one-time upgrade that gives devices paired before canvas mounts the two mount capabilities
 * ([CanvasMountDeviceUpgrade]). Runs only when [options] enable mounts and pairing has a store ([pairedPeers]); null
 * (nothing read or written) otherwise.
 */
internal fun upgradePairedDevicesForCanvasMounts(options: CanvasMountOptions, pairedPeers: Path?): CanvasMountDeviceUpgrade.Outcome? {
    if (!options.enabled || pairedPeers == null) return null
    return CanvasMountDeviceUpgrade.forPairingStore(pairedPeers).runOnce()
}

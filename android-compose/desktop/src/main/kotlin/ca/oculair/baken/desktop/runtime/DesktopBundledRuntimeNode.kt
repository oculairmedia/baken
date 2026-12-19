package ca.oculair.baken.desktop.runtime

import ca.oculair.baken.data.node.embedded.BundledRuntimeNode
import ca.oculair.baken.data.node.embedded.EmbeddedNodePeers

/**
 * The desktop's own node over the bundled letta-code runtime; its lines go to the runtime's log, tagged. The person's
 * paired devices reach it too, and the desktop's own shell is its admin: it mints their invites and revokes them.
 */
internal object DesktopBundledRuntimeNode : BundledRuntimeNode(
    ownedProcess = DesktopLocalRuntimeHost.ownedProcess,
    backendDirectory = DesktopLocalRuntimeHost::backendDirectory,
    appServer = DesktopLocalRuntimeHost.appServer::acquire,
    logFile = ca.oculair.baken.data.bakenhome.BakenHome.file("logs/local-runtime.log"),
    runtimePatchStatusFile = DesktopLocalRuntimeHost.runtimePatchStatusFile,
    peers = EmbeddedNodePeers.Paired,
)

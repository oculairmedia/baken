package ca.oculair.baken.cli.process

import ca.oculair.baken.data.controller.node.iroh.push.JvmWebPushHostFactory
import ca.oculair.baken.data.node.JvmAppServerHttpClients
import ca.oculair.baken.data.node.NodeLog
import ca.oculair.baken.data.node.NodePorts
import ca.oculair.baken.data.node.NodeToolsSocket
import ca.oculair.baken.data.node.host.AppServerProcessSource
import ca.oculair.baken.data.node.host.NodeHostBindings
import ca.oculair.baken.data.node.info.RuntimePatchSetSource

/** The wrapper's node log: status lines to stdout and failures to stderr, each tagged with [prefix]. */
internal class ConsoleNodeLog(private val prefix: String) : NodeLog {
    override fun info(line: String) = println("$prefix $line")

    override fun error(line: String) = System.err.println("$prefix $line")
}

/**
 * The wrapper's node ports on this OS's [bindings]: the App Server process identity from
 * [identitySource] (systemd MainPID file and `/proc` on Linux, PID plus creation time on Windows)
 * the runtime patch set, and the local tools socket.
 *
 * @param runtimePatches where the node reads its App Server's applied patch set; unknown by default.
 */
internal fun hostNodePorts(
    bindings: NodeHostBindings,
    identitySource: AppServerProcessSource,
    runtimePatches: RuntimePatchSetSource = RuntimePatchSetSource.Unknown,
    toolsSocket: NodeToolsSocket,
): NodePorts = NodePorts(
    httpClients = JvmAppServerHttpClients,
    log = ConsoleNodeLog("[iroh-app-server]"),
    processIdentity = bindings.processIdentity(identitySource),
    toolsSocket = toolsSocket,
    runtimePatches = runtimePatches,
    webPush = JvmWebPushHostFactory,
)

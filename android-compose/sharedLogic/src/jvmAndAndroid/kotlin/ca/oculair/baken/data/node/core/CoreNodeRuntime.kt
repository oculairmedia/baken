package ca.oculair.baken.data.node.core

import ca.oculair.baken.core.ffi.NodeBindings
import ca.oculair.baken.core.ffi.RuntimeHost
import ca.oculair.baken.core.ffi.RuntimeInfo
import ca.oculair.baken.data.node.core.cron.CronFenceServer
import ca.oculair.baken.data.node.core.cron.CronPlacementFence
import ca.oculair.baken.data.node.placement.AgentPlacementGate
import ca.oculair.baken.data.runtime.host.LocalAppServerHost
import java.io.File
import kotlinx.coroutines.CoroutineScope

/**
 * The runtime under a core node that executes agents (runtime-host-v1 RH-1): a
 * [LocalAppServerRuntimeHost] over the platform's [appServer], whose turns are tracked through
 * [TrackedRuntimeTurnControl] over the process's [turns], on the backend directory that App Server
 * runs on ([launchBackendDir]). A platform supplies only those and what it knows about its
 * letta-code ([info]); the core takes the backend lock itself when the node starts (RH-2). A light
 * node runs [NoRuntimeHost] instead.
 */
class CoreNodeRuntime(
    private val appServer: LocalAppServerHost,
    private val launchBackendDir: () -> File,
    private val turns: AppServerTurnLedger,
    info: () -> RuntimeInfo,
) {
    internal var scratch: ScratchWriter? = null

    /** Read the launch files when the node starts, off the UI thread. */
    internal var localBindings: (() -> NodeBindings)? = null
    internal var profileNames: () -> Map<String, String> = { emptyMap() }

    /** The fence letta-code's scheduler asks before a cron turn (runtime-host-v1 RH-3b). */
    internal val cronFence: CronPlacementFence = CronPlacementFence()

    internal fun deferJoinedStart() {
        (host as LocalAppServerRuntimeHost).deferred = true
    }

    /** The core's runtime host. */
    val host: RuntimeHost = LocalAppServerRuntimeHost(
        appServer = appServer,
        runtimeInfo = info,
        launchBackendDir = launchBackendDir,
        turns = TrackedRuntimeTurnControl(turns),
        cron = cronFence,
    )

    /**
     * The live process owns its directory until it exits. Preferences describe only the next launch.
     */
    fun backendDir(): File = appServer.runningLaunch?.backendDir?.let { File(it) } ?: launchBackendDir()

    internal fun bindPlacement(gate: CorePlacementGate) {
        cronFence.gate = AgentPlacementGate { agent -> gate.embeddedAdmission(agent) }
        val registry = turns as? TurnLedgerRegistry ?: return
        if (scratch != null) gate.manage(registry, checkNotNull(gate.runningNode))
        gate.turnRegistry = registry
        registry.placement = gate
    }

    /**
     * Serves [cronFence] to the App Server on [backendDir] until the returned handle is closed (RH-3b.1); [pid] is
     * this process, which the announcement names so a dead host's file governs nothing. A host calls this once its
     * placement gate is bound and before the App Server can fire a cron occurrence.
     */
    internal fun serveCronFence(scope: CoroutineScope, pid: Long): AutoCloseable =
        CronFenceServer.start(cronFence, backendDir(), scope, pid)
}

package ca.oculair.baken.data.node.joinwriter

import ca.oculair.baken.data.node.core.TurnLedgerRegistry
import ca.oculair.baken.data.node.core.runtime.CoreNodeRuntimeBindings
import ca.oculair.baken.data.runtime.host.LocalAppServerHost
import ca.oculair.baken.data.runtime.supervisor.RuntimeCrashPolicy
import java.io.File
import kotlinx.coroutines.CoroutineScope

/** The placement session alone owns the joined child. The deferred core host never spawns. */
internal class JoinedRuntimeBindings(
    scope: CoroutineScope,
    private val root: JoinedRoot,
    private val entry: File,
    private val staged: StagedJoinedRuntime,
) : CoreNodeRuntimeBindings() {
    override val turns = TurnLedgerRegistry()
    override fun backendDir() = root.backend.toFile()
    override fun lettaEntryPoint() = entry
    override fun launchEnvironment() = root.environment()
    override val runtimeVersion get() = staged.packageVersion
    override val runtimePatchSummary get() = staged.summary
    override val appServer = LocalAppServerHost(
        launcher = { _, _, _ -> error("Joined child belongs to the placement session") },
        launch = { error("Joined child belongs to the placement session") },
        readyz = { false },
        scope = scope,
        policy = RuntimeCrashPolicy(),
    )
}

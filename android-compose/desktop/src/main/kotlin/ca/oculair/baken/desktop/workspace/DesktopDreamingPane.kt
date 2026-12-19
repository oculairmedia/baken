package ca.oculair.baken.desktop.workspace

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import ca.oculair.baken.data.compaction.ConversationCompactRpc
import ca.oculair.baken.data.dreaming.AdminRpcDreamingRepository
import ca.oculair.baken.data.dreaming.AppServerDreamingRepository
import ca.oculair.baken.data.dreaming.DreamHistorySource
import ca.oculair.baken.data.dreaming.DreamNotifyPrefs
import ca.oculair.baken.data.dreaming.DreamTarget
import ca.oculair.baken.data.dreaming.DreamingController
import ca.oculair.baken.data.dreaming.DreamingRepository
import ca.oculair.baken.data.dreaming.orElse
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.repository.api.ISubagentRepository
import ca.oculair.baken.data.repository.api.SubagentParentScope
import ca.oculair.baken.data.repository.modelcontrol.AdminRpcInvoker
import ca.oculair.baken.data.storage.SecureSettingsStore
import ca.oculair.baken.desktop.runtime.DesktopLocalAppServerClientRegistry
import ca.oculair.baken.desktop.runtime.DesktopLocalNodeRoute
import ca.oculair.baken.desktop.runtime.DesktopLocalRuntimeHost
import ca.oculair.baken.desktop.runtime.DesktopRuntimeLaunchPreference
import ca.oculair.baken.desktop.runtime.DesktopRuntimeLaunchSettings
import ca.oculair.baken.desktop.runtime.windowsBlocksAutoReflection
import ca.oculair.baken.ui.dreaming.DreamingHostNotes
import ca.oculair.baken.ui.dreaming.DreamingPanelHost
import ca.oculair.baken.ui.chat.session.ConversationModels
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.emptyFlow

/**
 * The agent editor's Dreaming view. Desktop only binds: dreaming through the node's relay, else a direct App Server;
 * the dream log from the memory browser's MemFS route; live runs from the subagent registry; and the Windows
 * automatic-dream switch of the bundled runtime.
 */
/** The desktop session pieces the Dreaming view reads: settings, subagents and the model catalog. */
internal class DesktopDreamingDeps(
    val store: SecureSettingsStore, val subagents: ISubagentRepository?, val models: ConversationModels,
)

@Composable
internal fun DesktopDreamingPane(agentId: String, scope: CoroutineScope, deps: DesktopDreamingDeps, modifier: Modifier = Modifier) {
    val subagents = deps.subagents
    val store = deps.store
    val controller = remember(agentId, scope, subagents, deps.models.available) {
        val sources = DesktopWorkspaceSources()
        DreamingController(
            repository = desktopDreamingRepository(),
            history = DreamHistorySource(sources.memfs()),
            scope = scope,
            activity = { id ->
                subagents?.activeSubagentsFlow(SubagentParentScope(id.value, ConversationCompactRpc.DEFAULT_CONVERSATION)) ?: emptyFlow()
            },
            models = deps.models.available,
            reloadModelsAction = deps.models::reload,
        )
    }
    DisposableEffect(controller) { onDispose { controller.close() } }
    DreamingPanelHost(
        controller = controller,
        target = remember(agentId) { DreamTarget(AgentId(agentId)) },
        modifier = modifier,
        notes = rememberHostNotes(agentId, store),
    )
}

/** The Windows automatic-dream switch and the per-agent finish notification opt-in. */
@Composable
private fun rememberHostNotes(agentId: String, store: SecureSettingsStore): DreamingHostNotes {
    val prefs = remember(store) { DreamNotifyPrefs(store) }
    var notify by remember(agentId, prefs) { mutableStateOf(prefs.isEnabled(agentId)) }
    return rememberWindowsNotes(store).copy(
        notifyOnFinish = notify,
        onNotifyChange = { enabled ->
            prefs.setEnabled(agentId, enabled)
            notify = enabled
        },
    )
}

/** The bundled runtime on Windows (only on the desktop's own node) starts no automatic dream unless allowed here. */
@Composable
private fun rememberWindowsNotes(store: SecureSettingsStore): DreamingHostNotes {
    val health by DesktopLocalRuntimeHost.appServer.health.collectAsState()
    var allowed by remember(store) { mutableStateOf(DesktopRuntimeLaunchSettings.readWindowsAutoReflection(store)) }
    val onOwnNode = DesktopLocalNodeRoute.attached.collectAsState().value
    val bundledOnWindows = health.active && onOwnNode && windowsBlocksAutoReflection(System.getProperty("os.name"), System.getenv())
    return DreamingHostNotes(
        windowsAutoBlocked = bundledOnWindows,
        windowsAutoAllowed = allowed || DesktopRuntimeLaunchPreference.allowWindowsAutoReflection,
        onAllowWindowsAuto = {
            DesktopRuntimeLaunchSettings.saveWindowsAutoReflection(store, allowed = true)
            allowed = true
            DesktopLocalRuntimeHost.appServer.forceRestart()
        },
    )
}

/**
 * letta-code's settings and `/dream` through the node's relay, else a developer's direct App Server.
 * The relay is read per request, so a session that connects or drops later is followed; without one
 * the relay answers "not connected" and the direct client serves.
 */
private fun desktopDreamingRepository(): DreamingRepository {
    val direct = AppServerDreamingRepository(client = { DesktopLocalAppServerClientRegistry.shared.currentOrNull() })
    return AdminRpcDreamingRepository(AdminRpcInvoker.overTransport { DesktopIrohWorkspaceRelay.transport }).orElse(direct)
}

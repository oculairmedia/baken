package ca.oculair.baken.ui.shell.pages.memory

import ca.oculair.baken.ui.memory.EXTERNAL_PREFIX
import ca.oculair.baken.ui.memory.TOPIC_PREFIX
import ca.oculair.baken.data.memory.memfs.MemfsFileKind
import ca.oculair.baken.ui.memory.withExternalMemory

import ca.oculair.baken.ui.memory.MemoryViewSwitch
import androidx.compose.foundation.layout.Box
import ca.oculair.baken.ui.memory.MemoryViewControls
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import ca.oculair.baken.ui.memory.GraphSession
import ca.oculair.baken.ui.memory.LocalGraphSession
import ca.oculair.baken.ui.memory.rememberStandaloneViewport
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import ca.oculair.baken.data.memory.graph.MemoryPageActions
import ca.oculair.baken.data.memory.graph.MemoryPageState
import ca.oculair.baken.data.memory.memfs.MemfsPageActions
import ca.oculair.baken.data.memory.memfs.MemfsPageState
import ca.oculair.baken.ui.memory.MemoryPage
import ca.oculair.baken.ui.memory.MemoryPageOptions
import ca.oculair.baken.ui.shell.pages.memfs.MemfsPage
import ca.oculair.baken.ui.shell.pages.memfs.MemfsPageOptions

/** The Memory destination's two views of the same agent. */
internal enum class MemoryWorkspaceView(val label: String) { Blocks("Graph"), Files("List") }

/** The view a Memory destination shows; saved across configuration changes. */
@Composable
internal fun rememberMemoryWorkspaceView(): MutableState<MemoryWorkspaceView> =
    rememberSaveable { mutableStateOf(MemoryWorkspaceView.Blocks) }

/** The memory graph and the agent's MemFS files, and the agent the files follow. */
internal class MemoryWorkspaceBinding(
    val memory: MemoryPageState,
    val memoryActions: MemoryPageActions,
    val files: MemfsPageState,
    val filesActions: MemfsPageActions,
    /** The files view follows the graph's agent: the one the shell selected. */
    val onFilesAgentChange: () -> Unit,
    val view: MemoryWorkspaceView,
    val onViewChange: (MemoryWorkspaceView) -> Unit,
    val memoryOptions: MemoryPageOptions = MemoryPageOptions(),
    val filesOptions: MemfsPageOptions = MemfsPageOptions(),
)

internal object MemoryWorkspaceTags {
    const val PAGE = "memory_workspace_page"
    fun view(view: MemoryWorkspaceView) = "memory_workspace_view_${view.name.lowercase()}"
}

/**
 * The Memory destination - the memory graph, or the agent's MemFS files
 * with their history - behind one Blocks | Files switch. Replaces the
 * desktop's DesktopMemoryDestination and the switch inside Android's MemoryOverviewScreen. The view
 * is hoisted so a host's back handling can close an open file first.
 *
 * The shell picks the agent (the rail, the panel or the phone header), so the page draws no agent
 * picker of its own and its header's first row under the title is the Blocks | Files switch.
 */
@Composable
internal fun MemoryWorkspacePage(binding: MemoryWorkspaceBinding, modifier: Modifier = Modifier) {
    val agentId = binding.memory.parity.memory.selectedAgentId
    LaunchedEffect(agentId) { binding.onFilesAgentChange() }
    // Both views draw the same page header with this switch on its controls row, so the title, the
    // switch and the actions hold their place when the view changes.
    val explorer = remember(agentId, binding.files.agentId) { MemoryExplorer() }
    val session = key(agentId, binding.memoryActions) {
        val viewport = rememberStandaloneViewport()
        val live = ca.oculair.baken.ui.memory.rememberAgentLayout(agentId)
        remember(viewport, live) { GraphSession(viewport, live) }
    }
    val switch: @Composable () -> Unit = {
        MemoryViewControls(switch = { MemoryWorkspaceSwitch(binding.view, binding.onViewChange) }) {
            if (binding.view == MemoryWorkspaceView.Blocks) explorer.SearchButton()
        }
    }
    Box(modifier.fillMaxSize().testTag(MemoryWorkspaceTags.PAGE)) {
        if (binding.view == MemoryWorkspaceView.Files) {
            MemfsPage(
                state = binding.files,
                actions = binding.filesActions,
                options = binding.filesOptions.copy(title = PAGE_TITLE, headerControls = switch),
            )
        } else {
            val paths = remember(agentId, binding.files.agentId, binding.files.files, binding.files.memfsEnabled) {
                binding.memory.externalPaths(binding.files)
            }
            val detail = session.viewport.showDetails
            val projected = remember(binding.memory.view, binding.memory.layout, agentId, paths, detail) {
                binding.memory.withExternalMemory(paths, detail)
            }
            CompositionLocalProvider(LocalGraphSession provides session) {
                MemoryPage(
                    state = binding.memory.copy(view = projected.view, layout = projected.layout).withoutAgentPicker(),
                    actions = binding.graphActions(paths, explorer),
                    options = binding.memoryOptions.copy(headerControls = switch),
                )
            }
            explorer.Content(binding, paths)
        }
    }
}

internal fun MemoryWorkspaceBinding.graphActions(paths: List<String>, explorer: MemoryExplorer): MemoryPageActions =
    object : MemoryPageActions by memoryActions {
        override fun selectNode(nodeId: String) {
            if (nodeId.startsWith(TOPIC_PREFIX)) return explorer.browse(nodeId.removePrefix(TOPIC_PREFIX))
            if (!nodeId.startsWith(EXTERNAL_PREFIX)) return memoryActions.selectNode(nodeId)
            val path = nodeId.removePrefix(EXTERNAL_PREFIX)
            if (paths.isEmpty() || (path.isNotEmpty() && path !in paths)) return
            if (path.isEmpty()) explorer.browse("") else explorer.preview(path)
        }
    }

/** The state without agent options: the shell, not the page, chooses the agent. */
private fun MemoryPageState.withoutAgentPicker(): MemoryPageState =
    if (parity.agents.isEmpty()) this else copy(parity = parity.copy(agents = emptyList()))

@Composable
private fun MemoryWorkspaceSwitch(view: MemoryWorkspaceView, onSelect: (MemoryWorkspaceView) -> Unit) {
    val views = MemoryWorkspaceView.entries
    MemoryViewSwitch(
        labels = views.map { it.label },
        tags = views.map(MemoryWorkspaceTags::view),
        selected = views.indexOf(view),
        onSelect = { onSelect(views[it]) },
    )
}

private const val PAGE_TITLE = "Memory"

/** Project references only. Never feed file bodies into the context or block editor. */
internal fun MemoryPageState.externalPaths(files: MemfsPageState): List<String> {
    val agentId = parity.memory.selectedAgentId
    if (agentId == null || files.agentId != agentId || !files.memfsEnabled) return emptyList()
    return files.files.asSequence().filter { !it.isSystem && it.kind == MemfsFileKind.Markdown }
        .map { it.path }.distinct().sorted().toList()
}

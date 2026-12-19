package ca.oculair.baken.ui.shell.pages

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import ca.oculair.baken.avatar.core.model.MascotIdentity
import ca.oculair.baken.data.agenteditor.AgentCreator
import ca.oculair.baken.data.agenteditor.AgentEditorController
import ca.oculair.baken.data.agenteditor.AgentEditorLinks
import ca.oculair.baken.data.agenteditor.AgentEditorMode
import ca.oculair.baken.data.agenteditor.AgentEditorRepositories
import ca.oculair.baken.data.agenteditor.RepositoryAgentEditorBackend
import ca.oculair.baken.data.backend.SessionRoute
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.LlmModel
import ca.oculair.baken.data.repository.api.IAgentBlockWriteRepository
import ca.oculair.baken.data.session.SessionRepositoryGraph
import ca.oculair.baken.data.session.ifSupported
import ca.oculair.baken.data.shell.ShellDestination
import ca.oculair.baken.ui.agenteditor.AgentEditorPageOptions
import ca.oculair.baken.ui.agenteditor.AgentEditorPanels
import ca.oculair.baken.ui.shell.AgentEditorBinding
import ca.oculair.baken.ui.shell.LocalShellPageFramed
import ca.oculair.baken.ui.shell.ShellPageContent
import ca.oculair.baken.ui.shell.shellAgentEditorPage
import kotlinx.coroutines.flow.StateFlow

/**
 * What the host adds to the shared agent editor: its own way to create an agent (the desktop's chat
 * opens the new agent's first conversation; null creates it on the session's repository), the models
 * its chat offers, its platform panels, who else hears a mascot pick, and what reloads its roster.
 */
class ShellAgentEditorHost(
    val creator: AgentCreator? = null,
    val modelCatalog: StateFlow<List<LlmModel>>? = null,
    val panels: (AgentId) -> AgentEditorPanels = { AgentEditorPanels() },
    val onIdentityChange: (AgentId, MascotIdentity) -> Unit = { _, _ -> },
    val onRosterChanged: () -> Unit = {},
)

/**
 * The shared agent editor over the session's repositories (it was
 * desktop's `DesktopAgentEditor` binding). A save or delete closes it into the chat; a rename or delete
 * reloads the host's roster.
 */
internal fun shellAgentEditorBinding(
    graph: SessionRepositoryGraph,
    host: ShellPageHost,
): ShellPageContent<ShellDestination.AgentEditor> = shellAgentEditorPage(
    AgentEditorBinding(
        controller = { id -> rememberAgentEditor(id?.let(::AgentId), graph, host.agentEditor) },
        options = { id, controller -> editorOptions(id?.let(::AgentId), controller, host) },
    ),
)

@Composable
private fun rememberAgentEditor(agent: AgentId?, graph: SessionRepositoryGraph, host: ShellAgentEditorHost): AgentEditorController {
    val scope = rememberCoroutineScope()
    // Keyed by the agent and the graph only: a host rebuilds its creator lambda on every composition.
    return remember(agent, graph) {
        // letta-mobile-by4vm.13: a route the session does not serve is absent, not a throwing stub.
        val repositories = AgentEditorRepositories(
            agents = graph.ifSupported(SessionRoute.AGENTS) { agentRepository },
            tools = graph.ifSupported(SessionRoute.TOOLS) { toolRepository },
            models = graph.ifSupported(SessionRoute.MODELS) { modelRepository },
            modelCatalog = host.modelCatalog,
            // The voice block is written through the agent memory update path the memory page uses.
            blocks = graph.ifSupported(SessionRoute.BLOCKS) { blockRepository } as? IAgentBlockWriteRepository,
        )
        val creator = host.creator
        val backend = creator?.let { RepositoryAgentEditorBackend(repositories, it) } ?: RepositoryAgentEditorBackend(repositories)
        AgentEditorController(backend = backend, scope = scope, mode = AgentEditorMode.of(agent?.value))
    }
}

/** A framed editor ([LocalShellPageFramed]: the desktop's side pane) draws no Back; its frame closes it. */
@Composable
private fun editorOptions(agent: AgentId?, controller: AgentEditorController, host: ShellPageHost): AgentEditorPageOptions {
    val editor = host.agentEditor
    val framed = LocalShellPageFramed.current
    val workspace = host.navigator.state
    val close = { workspace.editAgentId = null }
    return AgentEditorPageOptions(
        onBack = close.takeUnless { framed },
        onSaved = {
            val state = controller.state.value
            val renamed = agent != null && state.agent?.name != state.form.name.trim()
            close()
            if (renamed) editor.onRosterChanged()
        },
        onDeleted = {
            close()
            editor.onRosterChanged()
        },
        links = agent?.let { editorLinks(it, workspace::navigate) } ?: AgentEditorLinks(),
        panels = agent?.let(editor.panels) ?: AgentEditorPanels(),
        settings = host.settings,
        onIdentityChange = { id, identity -> editor.onIdentityChange(AgentId(id), identity) },
        embedded = framed,
    )
}

/** The agent's other pages, opened through [open]. */
private fun editorLinks(agent: AgentId, open: (ShellDestination) -> Unit) = AgentEditorLinks(
    memory = { open(ShellDestination.Memory(agent.value)) },
    schedules = { open(ShellDestination.Schedules(agent.value)) },
    channels = { open(ShellDestination.Channels) },
)

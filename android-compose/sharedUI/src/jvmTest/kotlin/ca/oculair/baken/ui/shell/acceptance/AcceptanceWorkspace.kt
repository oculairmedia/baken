package ca.oculair.baken.ui.shell.acceptance

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import io.ak1.drawbox.domain.model.DrawingSerializer
import io.ak1.drawbox.domain.model.Element
import io.ak1.drawbox.domain.model.PayLoad
import io.ak1.drawbox.domain.model.ShapeType
import androidx.compose.ui.platform.testTag
import ca.oculair.baken.data.canvas.CanvasCreateOptions
import ca.oculair.baken.data.canvas.CanvasSession
import ca.oculair.baken.data.canvas.CanvasSessionRegistry
import ca.oculair.baken.data.canvas.InMemoryCanvasDocumentStore
import ca.oculair.baken.data.canvas.library.CanvasBoardSessions
import ca.oculair.baken.data.model.CanvasId
import ca.oculair.baken.data.repository.api.SubagentParentScope
import ca.oculair.baken.data.shell.layout.ModuleSlot
import ca.oculair.baken.data.shell.layout.ShellLanes
import ca.oculair.baken.data.shell.layout.ShellLayoutConfig
import ca.oculair.baken.data.shell.layout.ShellViews
import ca.oculair.baken.ui.settings.LocalShellLayoutReset
import ca.oculair.baken.ui.shell.rail.ShellLibraryRailState
import ca.oculair.baken.ui.shell.rail.ShellRailFocus
import ca.oculair.baken.ui.shell.sidebar.ShellAgentPanelState
import ca.oculair.baken.ui.shell.sidebar.ShellPanelAgent
import ca.oculair.baken.ui.shell.workspace.LettaShellWorkspaceHost
import ca.oculair.baken.ui.shell.workspace.LettaShellWorkspaceSlots
import ca.oculair.baken.ui.shell.workspace.LettaShellWorkspaceState
import ca.oculair.baken.ui.shell.workspace.ShellWindowChrome
import ca.oculair.baken.ui.shell.workspace.ShellWorkspaceDrawer
import ca.oculair.baken.ui.shell.workspace.ShellWorkspaceEvents
import ca.oculair.baken.ui.shell.workspace.ShellWorkspaceHeaderState
import ca.oculair.baken.ui.shell.workspace.ShellWorkspaceLayout
import ca.oculair.baken.ui.shell.workspace.ShellWorkspaceNavigation
import ca.oculair.baken.ui.shell.workspace.ShellWorkspaceNavigationActions
import kotlinx.coroutines.runBlocking

internal class AcceptanceWorkspace {
    val id = CanvasId("acceptance-board")
    val store = InMemoryCanvasDocumentStore()
    val registry = CanvasSessionRegistry()
    val boards = CanvasBoardSessions(store, live = registry)
    val page = ModuleSlot(ShellViews.PAGE)
    val canvas = ModuleSlot(ShellViews.CANVAS, id.value)
    val tasks = ModuleSlot(ShellViews.TASKS)

    init {
        runBlocking {
            val drawing = PayLoad(Color.White, listOf(Element.Shape(
                id = "content", shapeType = ShapeType.RECTANGLE,
                points = listOf(Offset(20f, 30f), Offset(220f, 150f)),
                strokeColor = Color.Blue, strokeWidth = 2f, text = "Keep my board content",
            )))
            CanvasSession.create(store, CanvasCreateOptions(canvasId = id, title = "Acceptance board",
                initialSceneJson = DrawingSerializer.serialize(drawing)))
        }
    }

    fun lanes(main: List<ModuleSlot> = listOf(page), side: List<ModuleSlot> = emptyList()) =
        ShellLayoutConfig(ShellLayoutConfig.VERSION, mapOf(ShellLanes.MAIN to main, ShellLanes.SIDE to side))

    fun state(config: ShellLayoutConfig) = LettaShellWorkspaceState(
        header = ShellWorkspaceHeaderState(title = "Acceptance"),
        navigation = ShellWorkspaceNavigation(
            rail = ShellLibraryRailState(agents = listOf("agent-a" to "Ada"), focus = ShellRailFocus(selectedAgentId = "agent-a")),
            panel = ShellAgentPanelState(agent = ShellPanelAgent(name = "Ada", agentId = "agent-a")),
            openConversation = SubagentParentScope("agent-a", "conv-a"),
        ),
        layout = ShellWorkspaceLayout(lanes = config),
    )

    fun host(actions: ShellWorkspaceNavigationActions = ShellWorkspaceNavigationActions()) = LettaShellWorkspaceHost(
        actions = actions,
        slots = LettaShellWorkspaceSlots(main = { modifier ->
            Box(modifier.testTag(PAGE)) {
                LocalShellLayoutReset.current?.let { reset -> Text("Reset layout", Modifier.testTag(RESET).clickable(onClick = reset)) }
            }
        }, agentCard = {}, sidePane = {}, overlays = {}),
        chrome = ShellWindowChrome.Hoisted {}, drawer = ShellWorkspaceDrawer(), events = ShellWorkspaceEvents(),
    )

    companion object {
        const val PAGE = "acceptance-page"
        const val RESET = "acceptance-reset"
        const val TIMEOUT = 10_000L
    }
}

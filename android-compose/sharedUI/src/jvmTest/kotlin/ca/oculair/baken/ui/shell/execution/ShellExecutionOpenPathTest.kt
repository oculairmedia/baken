@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.shell.execution

import ca.oculair.baken.data.chat.send.ConversationSendQueue
import ca.oculair.baken.data.chat.send.QueueConversationId
import ca.oculair.baken.data.chat.send.QueuedChatSend
import ca.oculair.baken.ui.chat.QueuedSendsPanelTestTags
import androidx.compose.foundation.layout.Box
import ca.oculair.baken.data.chat.send.QueuedSendId
import ca.oculair.baken.data.chat.send.kinds.QueuedKind
import ca.oculair.baken.ui.chat.render.ChatUiState
import ca.oculair.baken.ui.chat.render.ConversationState
import ca.oculair.baken.ui.chat.session.ChatActions
import ca.oculair.baken.ui.chat.session.ChatSessionPort
import ca.oculair.baken.ui.chat.session.ChatSurfaceHost
import ca.oculair.baken.ui.chat.session.ChatSurfacePresentation
import ca.oculair.baken.ui.chat.surface.ChatSurface
import ca.oculair.baken.ui.chat.surface.ChatSurfaceUiTest
import ca.oculair.baken.ui.chat.session.ChatComposerUiState
import ca.oculair.baken.ui.chat.session.ChatModelUiState
import ca.oculair.baken.ui.chat.surface.RecordingChatActions
import ca.oculair.baken.ui.chat.surface.composer.ChatComposerPanel
import ca.oculair.baken.ui.chat.surface.composer.ComposerInputs
import ca.oculair.baken.ui.chat.surface.composer.ComposerTestTags
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.control.ExecutionAction
import ca.oculair.baken.data.node.control.ExecutionBlock
import ca.oculair.baken.data.node.control.ExecutionPicker
import ca.oculair.baken.data.node.control.ExecutionPickerActions
import ca.oculair.baken.data.node.control.ExecutionPickerFactory
import ca.oculair.baken.data.node.control.ExecutionPickerInput
import ca.oculair.baken.data.node.control.ExecutionPickerSource
import ca.oculair.baken.data.node.control.MoveRefusedException
import ca.oculair.baken.data.node.control.MoveTargets
import ca.oculair.baken.data.node.core.CoreNodeId
import ca.oculair.baken.data.node.membership.ConstellationMember
import ca.oculair.baken.data.node.membership.ConstellationRoster
import ca.oculair.baken.data.node.membership.MemberState
import ca.oculair.baken.data.node.placement.AgentPlacement
import ca.oculair.baken.data.shell.layout.ModuleSlot
import ca.oculair.baken.data.shell.layout.ShellLanes
import ca.oculair.baken.data.shell.layout.ShellLayoutConfig
import ca.oculair.baken.data.shell.layout.ShellLayoutConfigStore
import ca.oculair.baken.data.shell.layout.ShellViews
import ca.oculair.baken.data.storage.InMemorySecureSettingsStore
import ca.oculair.baken.ui.host.LettaHost
import ca.oculair.baken.ui.host.LettaInput
import ca.oculair.baken.ui.host.ProvideLettaHost
import ca.oculair.baken.ui.shell.modules.ShellModuleTags
import ca.oculair.baken.ui.shell.rail.ShellLibraryRailState
import ca.oculair.baken.ui.shell.rail.ShellRailFocus
import ca.oculair.baken.ui.shell.sidebar.ShellAgentPanelState
import ca.oculair.baken.ui.shell.sidebar.ShellPanelAgent
import ca.oculair.baken.ui.shell.workspace.LettaShellWorkspace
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
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.theme.SharedMaterialTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf

private val Phone = CoreNodeId("a".repeat(64))
private val Server = CoreNodeId("c".repeat(64))
private const val OpenAgent = "agent-a"
private const val PageTag = "execution-open-page"
private const val Menu = "Run on…"
private val WindowHeight = 900.dp
private const val TimeoutMillis = 10_000L

/**
 * The way into the execution picker: the composer offers "Run on…" where the host runs a core node,
 * which mounts the shared module beside the page (over it on a phone) for the agent that is open, and the module's
 * own close hides it again. A host with no core node, or none running yet, offers nothing. Move now reaches the host's
 * move with the open agent and the chosen target exactly once, and a refusal shows as the module's failure.
 */
class ShellExecutionOpenPathTest {
    private val host = FakeHost()
    private var chatPort: ChatSessionPort? = null

    /** A core node's picker source: it builds a picker only for an agent that exists, over the roster and placement it holds. */
    private class FakeHost(var moveResult: Result<Unit> = Result.success(Unit)) : ExecutionPickerFactory, ExecutionPickerActions {
        val created = mutableListOf<AgentId>()
        val moves = mutableListOf<Pair<AgentId, CoreNodeId>>()

        override fun create(agent: AgentId, scope: kotlinx.coroutines.CoroutineScope): ExecutionPicker {
            created += agent
            return ExecutionPicker(agent, flowOf(input(agent)), this, scope)
        }

        override suspend fun runNextTurn(agent: AgentId, target: CoreNodeId): Result<Unit> = error("no turn routing exists")

        override suspend fun moveNow(agent: AgentId, target: CoreNodeId): Result<Unit> {
            moves += agent to target
            return moveResult
        }

        private fun input(agent: AgentId) = ExecutionPickerInput(
            agent = agent,
            roster = ConstellationRoster(
                "c0ffee",
                Phone,
                listOf(
                    ConstellationMember(Phone, "phone", MemberState.ACTIVE, setOf("node.execute", "store")),
                    ConstellationMember(Server, "server", MemberState.ACTIVE, setOf("node.execute", "store")),
                ),
            ),
            placement = AgentPlacement(agent, Phone.hex, 1, Phone.hex, "active", null),
            moveTargets = MoveTargets(1, Phone.hex, emptySet(), mapOf(Server to true)),
            canMove = true,
        )
    }

    private fun state(layout: ShellWorkspaceLayout, agent: String? = OpenAgent) = LettaShellWorkspaceState(
        header = ShellWorkspaceHeaderState(title = "Window title"),
        navigation = ShellWorkspaceNavigation(
            rail = ShellLibraryRailState(agents = listOf(OpenAgent to "Ada"), focus = ShellRailFocus(selectedAgentId = agent)),
            panel = ShellAgentPanelState(agent = ShellPanelAgent(name = "Ada", agentId = agent)),
        ),
        layout = layout,
    )

    private fun shellHost(drawer: ShellWorkspaceDrawer) = LettaShellWorkspaceHost(
        actions = ShellWorkspaceNavigationActions(),
        slots = LettaShellWorkspaceSlots(
            main = { modifier ->
                Box(modifier.testTag(PageTag)) {
                    val draft = ChatComposerUiState(text = "ready", model = ChatModelUiState("m", "Neon"))
                    val port = chatPort
                    if (port == null) {
                        ChatComposerPanel(ComposerInputs(draft, RecordingChatActions(), inChat = true))
                    } else {
                        ChatSurface(port, ChatSurfacePresentation.ChatFirst, onIntent = {}, host = ChatSurfaceHost())
                    }
                }
            },
            agentCard = {},
            sidePane = {},
            overlays = {},
        ),
        chrome = ShellWindowChrome.Hoisted {},
        drawer = drawer,
        events = ShellWorkspaceEvents(),
    )

    /** The window a test opens: how wide it is, what the host binds, the drawer it starts with and the layout it starts from. */
    private class Setup(
        val width: Dp,
        val source: ExecutionPickerSource?,
        val drawer: ShellWorkspaceDrawer = ShellWorkspaceDrawer(),
        val agent: String? = OpenAgent,
        val layout: ShellLayoutConfig = ShellLayoutConfig.Default,
    )

    private fun wide(source: ExecutionPickerSource?, agent: String? = OpenAgent) = Setup(1200.dp, source, agent = agent)

    private fun phone(
        source: ExecutionPickerSource?,
        layout: ShellLayoutConfig = ShellLayoutConfig.Default,
    ) = Setup(360.dp, source, layout = layout)

    private fun window(setup: Setup, block: ComposeUiTest.(ShellLayoutConfigStore) -> Unit) =
        runDesktopComposeUiTest(width = setup.width.value.toInt(), height = WindowHeight.value.toInt()) {
            val store = ShellLayoutConfigStore(InMemorySecureSettingsStore(), "shell.execution.lanes")
            store.commit(setup.layout)
            setContent {
                val input = if (setup.width < LettaDimens.Pane.wideBreakpoint) LettaHost(input = LettaInput.Touch) else LettaHost.Pointer
                ProvideLettaHost(input) {
                    SharedMaterialTheme(darkTheme = true) {
                        CompositionLocalProvider(LocalExecutionPickers provides setup.source) {
                            val layout = ShellWorkspaceLayout(lanes = store.config.collectAsState().value, lanesStore = store)
                            val size = Modifier.size(setup.width, WindowHeight)
                            LettaShellWorkspace(state(layout, setup.agent), shellHost(setup.drawer), size)
                        }
                    }
                }
            }
            waitForIdle()
            block(store)
        }

    private fun sourceOf(factory: Flow<ExecutionPickerFactory?>) = ExecutionPickerSource(factory)

    private fun ComposeUiTest.exists(tag: String) = onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun ComposeUiTest.menuOffers() = onAllNodesWithText(Menu).fetchSemanticsNodes().isNotEmpty()

    private fun ComposeUiTest.openFromComposer() {
        onNodeWithTag(ComposerTestTags.TOUCH_PLUS).performClick()
        onNode(hasText(Menu)).performClick()
        waitUntil(timeoutMillis = TimeoutMillis) { exists(ExecutionPickerTags.MODULE) }
    }

    @Test
    fun theComposerShowsTheModuleBesideThePageForTheOpenAgentAndTheModulesCloseHidesIt() =
        window(wide(sourceOf(flowOf(host)))) { store ->
            assertTrue(!exists(ExecutionPickerTags.MODULE), "nothing is mounted until the person asks")
            assertTrue(host.created.isEmpty() || host.created.all { it == AgentId(OpenAgent) })

            openFromComposer()
            val page = onNodeWithTag(PageTag).getUnclippedBoundsInRoot()
            val module = onNodeWithTag(ExecutionPickerTags.MODULE, useUnmergedTree = true).getUnclippedBoundsInRoot()
            assertTrue(module.left >= page.right - 1.dp, "the module follows the page: $page then $module")
            assertEquals(LettaDimens.Pane.sidePanelWidth.value, (module.right - module.left).value, absoluteTolerance = 1f)
            assertTrue(host.created.isNotEmpty() && host.created.all { it == AgentId(OpenAgent) }, "the picker is the open agent's")
            assertTrue(ModuleSlot(ShellViews.EXECUTION) in store.config.value.lane(ShellLanes.SIDE))

            onNodeWithTag(ExecutionPickerTags.CLOSE, useUnmergedTree = true).performClick()
            waitUntil(timeoutMillis = TimeoutMillis) { !exists(ExecutionPickerTags.MODULE) }
            assertTrue(ModuleSlot(ShellViews.EXECUTION) !in store.config.value.lane(ShellLanes.SIDE))
        }

    @Test
    fun onAPhoneTheComposerShowsTheModuleOverThePage() =
        window(phone(sourceOf(flowOf(host)))) {
            openFromComposer()
            val module = onNodeWithTag(ExecutionPickerTags.MODULE, useUnmergedTree = true).getUnclippedBoundsInRoot()
            assertEquals(360f, (module.right - module.left).value, absoluteTolerance = 1f, message = "the module spans the phone")
            onNodeWithTag(PageTag).assertExists()
            assertTrue(exists(ExecutionPickerTags.CLOSE), "over a phone's page the module carries its own way back")
        }

    @Test
    fun editingARemovedMoveReportsTheErrorWithoutMovingDirectly() {
        val item = QueuedChatSend(
            QueuedSendId("q1"), QueueConversationId("c1"), "", kind = QueuedKind.Move(Server.hex, "server") { null },
        )
        val ready = ChatUiState(conversationState = ConversationState.Ready("c1"), agentId = OpenAgent)
        val port = ChatSurfaceUiTest.TestPort(ready.copy(sendQueue = ConversationSendQueue(items = listOf(item))))
        val errors = mutableListOf<String>()
        chatPort = object : ChatSessionPort by port {
            override val actions = object : ChatActions by port.actions {
                override fun reportComposerError(message: String) { errors += message }
                override fun queueMove(move: QueuedKind.Move, edit: QueuedSendId?): Boolean = error("stale edit")
            }
        }
        window(wide(sourceOf(flowOf(host)))) {
            onNodeWithTag(QueuedSendsPanelTestTags.EDIT + "q1", useUnmergedTree = true).performClick()
            val move = ExecutionPickerTags.action(Server, ExecutionAction.MOVE_NOW)
            waitUntil(timeoutMillis = TimeoutMillis) { exists(move) }
            port.ui.value = ready
            waitForIdle()
            onNodeWithTag(move, useUnmergedTree = true).performClick()
            waitForIdle()
            assertEquals(listOf("This queued move can no longer be edited"), errors)
            assertTrue(host.moves.isEmpty())
        }
    }

    @Test
    fun midTurnSelectionGoesToTheConversationQueueNotDirectlyToTheHost() {
        val queued = mutableListOf<QueuedKind.Move>()
        val live = ChatUiState(conversationState = ConversationState.Ready("c1"), agentId = OpenAgent, isStreaming = true)
        val port = ChatSurfaceUiTest.TestPort(live)
        chatPort = object : ChatSessionPort by port {
            override val actions = object : ChatActions by port.actions {
                override fun queueMove(move: QueuedKind.Move, edit: QueuedSendId?): Boolean {
                    queued += move
                    return true
                }
            }
        }
        window(wide(sourceOf(flowOf(host)))) {
            openFromComposer()
            val move = ExecutionPickerTags.action(Server, ExecutionAction.MOVE_NOW)
            waitUntil(timeoutMillis = TimeoutMillis) { exists(move) }
            onNodeWithTag(move, useUnmergedTree = true).performClick()
            waitForIdle()
            assertEquals(Server.hex, queued.single().target)
            assertTrue(host.moves.isEmpty())
        }
    }

    @Test
    fun moveNowFromTheMountedModuleReachesTheHostsMoveOnceWithTheOpenAgentAndTheTarget() =
        window(wide(sourceOf(flowOf(host)))) {
            openFromComposer()
            val move = ExecutionPickerTags.action(Server, ExecutionAction.MOVE_NOW)
            waitUntil(timeoutMillis = TimeoutMillis) { exists(move) }
            onNodeWithTag(move, useUnmergedTree = true).performClick()
            waitUntil(timeoutMillis = TimeoutMillis) { host.moves.isNotEmpty() }
            waitForIdle()
            assertEquals(listOf(AgentId(OpenAgent) to Server), host.moves)
        }

    @Test
    fun aMoveTheHostRefusesShowsAsTheModulesFailure() {
        host.moveResult = Result.failure(IllegalStateException("refused"))
        window(wide(sourceOf(flowOf(host)))) {
            openFromComposer()
            val move = ExecutionPickerTags.action(Server, ExecutionAction.MOVE_NOW)
            waitUntil(timeoutMillis = TimeoutMillis) { exists(move) }
            onNodeWithTag(move, useUnmergedTree = true).performClick()
            waitUntil(timeoutMillis = TimeoutMillis) {
                onAllNodesWithText(ExecutionBlock.MOVE_FAILED.text).fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(1, host.moves.size)
        }
    }

    @Test
    fun aMoveTheTargetRefusesShowsTheRefusalReasonInsteadOfTryAgain() {
        host.moveResult = Result.failure(MoveRefusedException("runtime_parity"))
        window(wide(sourceOf(flowOf(host)))) {
            openFromComposer()
            val move = ExecutionPickerTags.action(Server, ExecutionAction.MOVE_NOW)
            waitUntil(timeoutMillis = TimeoutMillis) { exists(move) }
            onNodeWithTag(move, useUnmergedTree = true).performClick()
            waitUntil(timeoutMillis = TimeoutMillis) {
                onAllNodesWithText("That device runs a different letta-code version").fetchSemanticsNodes().isNotEmpty()
            }
            assertTrue(onAllNodesWithText(ExecutionBlock.MOVE_FAILED.text).fetchSemanticsNodes().isEmpty())
        }
    }

    @Test
    fun aHostWithoutACoreNodeOffersNoWayInAndAHostWhoseNodeIsNotRunningYetOffersNoneEither() {
        window(wide(source = null)) { assertTrue(!menuOpens()) }
        window(wide(sourceOf(MutableStateFlow(null)))) { assertTrue(!menuOpens()) }
    }

    @Test
    fun phoneWithCoreSwitchedOffShowsNeitherPickerNorEntry() = window(phone(sourceOf(flowOf(null)))) {
        assertTrue(!menuOpens())
        assertTrue(!exists(ExecutionPickerTags.MODULE))
    }

    @Test
    fun noOpenAgentOffersNoWayIn() = window(wide(sourceOf(flowOf(host)), agent = null)) {
        assertTrue(!menuOpens())
        assertTrue(host.created.isEmpty())
    }

    @Test
    fun aLayoutThatPlacesTheModuleWhereNoNodeRunsShowsTheUnavailableModule() = window(wide(source = null)) { store ->
        val lanes = mapOf(
            ShellLanes.MAIN to listOf(ModuleSlot(ShellViews.PAGE)),
            ShellLanes.SIDE to listOf(ModuleSlot(ShellViews.EXECUTION)),
        )
        store.commit(ShellLayoutConfig(version = ShellLayoutConfig.VERSION, lanes = lanes))
        waitForIdle()
        onNodeWithTag(ShellModuleTags.UNAVAILABLE).assertExists()
        assertNotNull(store.config.value)
    }

    @Test
    fun whenTheCoreStopsWhileTheViewIsShownTheViewStaysDismissible() {
        val factories = MutableStateFlow<ExecutionPickerFactory?>(host)
        window(phone(sourceOf(factories))) { store ->
            openFromComposer()
            factories.value = null
            waitUntil(timeoutMillis = TimeoutMillis) { exists(ShellModuleTags.UNAVAILABLE) && !exists(ExecutionPickerTags.MODULE) }
            assertTrue(exists(ExecutionPickerTags.CLOSE), "the unavailable view still carries its way back")
            onNodeWithTag(ExecutionPickerTags.CLOSE, useUnmergedTree = true).performClick()
            waitUntil(timeoutMillis = TimeoutMillis) { !exists(ShellModuleTags.UNAVAILABLE) }
            assertTrue(ModuleSlot(ShellViews.EXECUTION) !in store.config.value.lane(ShellLanes.SIDE))
        }
    }

    @Test
    fun aViewThatReplacesAnotherOverThePageClosesTheDrawerAgain() {
        val notes = ShellLayoutConfig.Default.copy(
            lanes = ShellLayoutConfig.Default.lanes + (ShellLanes.SIDE to listOf(ModuleSlot(ShellViews.DOCUMENT))),
        )
        val setup = phone(sourceOf(flowOf(host)), layout = notes)
        window(setup) { store ->
            assertTrue(!setup.drawer.open, "the first view over the page closed the drawer")
            runOnIdle { setup.drawer.open = true }
            waitForIdle()
            runOnIdle {
                val lanes = notes.lanes + (ShellLanes.SIDE to listOf(ModuleSlot(ShellViews.EXECUTION)))
                store.commit(notes.copy(lanes = lanes))
            }
            waitUntil(timeoutMillis = TimeoutMillis) { !setup.drawer.open }
            assertTrue(exists(ExecutionPickerTags.MODULE), "the execution view replaced the notes over the page")
        }
    }

    /** Whether the composer menu offers the way in: opens the menu and looks for its entry. */
    private fun ComposeUiTest.menuOpens(): Boolean {
        onNodeWithTag(ComposerTestTags.TOUCH_PLUS).performClick()
        return menuOffers()
    }
}

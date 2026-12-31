@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.shell.execution

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.core.CoreNodeId
import ca.oculair.baken.data.node.membership.ConstellationMember
import ca.oculair.baken.data.node.membership.ConstellationRoster
import ca.oculair.baken.data.node.membership.MemberState
import ca.oculair.baken.data.node.placement.AgentPlacement
import ca.oculair.baken.data.node.control.ExecutionAction
import ca.oculair.baken.data.node.control.AgentAdoption
import ca.oculair.baken.data.node.control.ExecutionBlock
import ca.oculair.baken.data.node.control.ExecutionPicker
import ca.oculair.baken.data.node.control.ExecutionPickerActions
import ca.oculair.baken.data.node.control.ExecutionPickerInput
import ca.oculair.baken.data.node.control.toState
import ca.oculair.baken.data.node.control.MoveTargets
import ca.oculair.baken.data.shell.layout.ModuleSlot
import ca.oculair.baken.data.shell.layout.ShellLanes
import ca.oculair.baken.data.shell.layout.ShellLayoutConfig
import ca.oculair.baken.data.shell.layout.ShellViews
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
import ca.oculair.baken.ui.theme.SharedMaterialTheme
import java.io.File
import javax.imageio.ImageIO
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private val Phone = CoreNodeId("a".repeat(64))
private val Server = CoreNodeId("c".repeat(64))
private val Old = CoreNodeId("e".repeat(64))
private val Browser = CoreNodeId("d".repeat(64))
private val Agent = AgentId("agent-1")
private const val PlaceTag = "execution-module-place"
private const val PageTag = "execution-module-page"
private val WindowHeight = 1000.dp
private val TouchBelow = 760.dp
private val Widths = listOf(360.dp, 700.dp, 760.dp, 1200.dp)
private val Edge = 1.dp
private const val LongName = "A phone with a rather long device name to wrap"

/**
 * The execution picker is one shared module, placed like the members and pairing modules. At every checked width it
 * takes its place, every card and its action stay inside it, and a browser is not listed.
 */
class ShellExecutionModuleTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val host = RecordingHost()
    private val picker = ExecutionPicker(Agent, MutableStateFlow(input()), host, scope)

    @AfterTest
    fun tearDown() = scope.cancel()

    private fun input() = ExecutionPickerInput(
        agent = Agent,
        roster = ConstellationRoster(
            "c0ffee",
            Phone,
            listOf(
                ConstellationMember(Phone, LongName, MemberState.ACTIVE, setOf("node.execute", "store")),
                ConstellationMember(Server, "server", MemberState.ACTIVE, setOf("node.execute", "store")),
                ConstellationMember(Old, "old tablet", MemberState.REVOKED, emptySet()),
                ConstellationMember(Browser, "browser", MemberState.ACTIVE, setOf("ui", "catalog")),
            ),
        ),
        placement = AgentPlacement(Agent, Phone.hex, 1, Phone.hex, "active", null),
        moveTargets = MoveTargets(1, Phone.hex, emptySet(), mapOf(Server to true)),
        canMove = true,
    )

    @Test
    fun adoptionOnlyRunsOnConfirm() {
        Widths.forEach { width ->
            val host = object : ExecutionPickerActions by RecordingHost(), AgentAdoption {
                override val offered = MutableStateFlow<CoreNodeId?>(Server)
                var count = 0
                override suspend fun confirm(host: CoreNodeId): Result<Unit> {
                    check(host == Server && offered.compareAndSet(Server, null))
                    count++
                    return Result.success(Unit)
                }
            }
            val data = input().copy(placement = null, moveTargets = null, canMove = false)
            module(width, ExecutionPicker(Agent, MutableStateFlow(data), host, scope)) {
                onNodeWithTag("execution-adopt").performClick()
                onNodeWithTag("execution-adopt-cancel").performClick()
                assertEquals(0, host.count)
                onNodeWithTag("execution-adopt").performClick()
                onNodeWithTag("execution-adopt-confirm").performClick()
                waitForIdle()
                assertEquals(1, host.count)
            }
        }
    }

    private class RecordingHost : ExecutionPickerActions {
        val moves = mutableListOf<CoreNodeId>()

        override suspend fun runNextTurn(agent: AgentId, target: CoreNodeId): Result<Unit> = error("Unexpected turn")

        override suspend fun moveNow(agent: AgentId, target: CoreNodeId): Result<Unit> {
            moves += target
            return Result.success(Unit)
        }
    }

    @Composable
    private fun Frame(width: Dp, dark: Boolean = true, content: @Composable () -> Unit) {
        val host = if (width < TouchBelow) LettaHost(input = LettaInput.Touch) else LettaHost.Pointer
        ProvideLettaHost(host) {
            SharedMaterialTheme(darkTheme = dark) {
                Box(Modifier.fillMaxSize().testTag("picture").background(MaterialTheme.colorScheme.background)) { content() }
            }
        }
    }

    @Test
    fun executionPictures() {
        listOf(360, 1000).forEach { width ->
            val normal = input()
            val moving = normal.copy(placement = normal.placement?.copy(state = "moving"))
            val cases = listOf(
                normal to "Available",
                moving to "Moving…",
                normal.copy(placement = null, placementUnknown = true) to ExecutionBlock.PLACEMENT_UNKNOWN.text,
                normal.copy(placement = null) to ExecutionBlock.NO_HOLDER.text,
                normal.copy(canMove = false) to ExecutionBlock.MOVE_NOT_BOUND.text,
                normal.copy(moveTargets = null) to ExecutionBlock.OFFLINE.text,
            )
            cases.forEachIndexed { index, (data, status) ->
                runDesktopComposeUiTest(width = width, height = 720) {
                    setContent { Frame(width.dp, width == 360) {
                        ExecutionPickerContent(data.toState(), ExecutionPickerControls({ _, _ -> }))
                    } }
                    val count = if (index in 1..3) 2 else 1
                    onAllNodesWithText(status, useUnmergedTree = true).assertCountEquals(count)
                    onAllNodesWithText("Removed from your Baken", useUnmergedTree = true).assertCountEquals(1)
                    val image = onNodeWithTag("picture").captureToImage().toAwtImage()
                    val dir = File("build/reports/execution").apply { mkdirs() }
                    ImageIO.write(image, "png", File(dir, "$width-$index.png"))
                }
            }
        }
    }

    private fun module(width: Dp, picker: ExecutionPicker?, block: ComposeUiTest.() -> Unit) =
        runDesktopComposeUiTest(width = width.value.toInt(), height = WindowHeight.value.toInt()) {
            setContent {
                Frame(width) {
                    CompositionLocalProvider(LocalShellExecution provides picker) {
                        Box(Modifier.size(width, WindowHeight).testTag(PlaceTag)) { ShellExecutionModule(Modifier.fillMaxSize()) }
                    }
                }
            }
            waitForIdle()
            block()
        }

    private fun ComposeUiTest.bounds(tag: String): DpRect = onNodeWithTag(tag, useUnmergedTree = true).getUnclippedBoundsInRoot()

    private fun ComposeUiTest.exists(tag: String) = onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun DpRect.contains(inner: DpRect) = inner.left >= left - Edge && inner.right <= right + Edge && inner.top >= top - Edge

    private fun fitsAt(width: Dp) = module(width, picker) {
        val place = bounds(PlaceTag)
        val module = bounds(ExecutionPickerTags.MODULE)
        assertEquals(width.value, module.width.value, absoluteTolerance = 1f, message = "the module takes its place at $width")
        assertTrue(place.contains(module), "the module stays in its place at $width")
        listOf(Phone, Server, Old).forEach { node ->
            val card = bounds(ExecutionPickerTags.TARGET_PREFIX + node.hex)
            assertTrue(module.contains(card), "the card of ${node.hex.take(1)} stays in the module at $width: $card in $module")
        }
        val serverCard = bounds(ExecutionPickerTags.TARGET_PREFIX + Server.hex)
        val move = bounds(ExecutionPickerTags.action(Server, ExecutionAction.MOVE_NOW))
        assertTrue(serverCard.contains(move))
        onAllNodesWithText("Runs here now", useUnmergedTree = true).assertCountEquals(1)
        onAllNodesWithText("Move here", useUnmergedTree = true).assertCountEquals(1)
        assertTrue(bounds(ExecutionPickerTags.REASON_PREFIX + Old.hex).let { module.contains(it) })
    }

    @Test
    fun theTargetsAndTheirActionsFitOnAPhone() = fitsAt(360.dp)

    @Test
    fun theTargetsAndTheirActionsFitJustBelowTheWideBreakpoint() = fitsAt(700.dp)

    @Test
    fun theTargetsAndTheirActionsFitAtTheWideBreakpoint() = fitsAt(760.dp)

    @Test
    fun theTargetsAndTheirActionsFitOnADesktop() = fitsAt(1200.dp)

    @Test
    fun aRevokedTargetShowsItsReasonAndOffersNoActionAndABrowserIsNotListed() = module(1200.dp, picker) {
        onNodeWithTag(ExecutionPickerTags.REASON_PREFIX + Old.hex, useUnmergedTree = true).assertExists()
        assertTrue(!exists(ExecutionPickerTags.action(Old, ExecutionAction.MOVE_NOW)), "a revoked target has no action")
        assertTrue(!exists(ExecutionPickerTags.TARGET_PREFIX + Browser.hex), "a browser is never a target")
        onNodeWithTag(ExecutionPickerTags.action(Phone, ExecutionAction.MOVE_NOW)).assertDoesNotExist()
    }

    @Test
    fun onlyTheDestinationOffersAMove() = module(1200.dp, picker) {
        onNodeWithTag(ExecutionPickerTags.action(Server, ExecutionAction.MOVE_NOW)).assertIsEnabled()
        onNodeWithTag(ExecutionPickerTags.action(Server, ExecutionAction.MOVE_NOW)).performClick()
        waitForIdle()
        assertEquals(listOf(Server), host.moves)
    }

    @Test
    fun anUnknownPlacementSaysSoAndTheRetryAsksTheHostAgain() {
        var retries = 0
        val unknown = input().copy(placementUnknown = true)
        runDesktopComposeUiTest(width = 700, height = WindowHeight.value.toInt()) {
            setContent {
                Frame(700.dp) {
                    val state = unknown.toState()
                    ExecutionPickerContent(state, ExecutionPickerControls(choose = { _, _ -> }, retry = { retries++ }))
                }
            }
            waitForIdle()
            onNodeWithTag(ExecutionPickerTags.RETRY, useUnmergedTree = true).performClick()
            assertEquals(1, retries)
            onNodeWithTag(ExecutionPickerTags.action(Server, ExecutionAction.MOVE_NOW)).assertDoesNotExist()
        }
    }

    @Test
    fun unknownEmptyPlacementShowsOneRetryWarningInsteadOfAnEmptyState() {
        var retries = 0
        val unknown = input().copy(placementUnknown = true, roster = ConstellationRoster("c0ffee", Phone, emptyList())).toState()
        runDesktopComposeUiTest(width = 390, height = WindowHeight.value.toInt()) {
            setContent {
                Frame(390.dp) {
                    ExecutionPickerContent(unknown, ExecutionPickerControls(choose = { _, _ -> }, retry = { retries++ }))
                }
            }
            waitForIdle()
            onAllNodesWithTag(ExecutionPickerTags.NOTICE, useUnmergedTree = true).assertCountEquals(1)
            onAllNodesWithTag(ExecutionPickerTags.RETRY, useUnmergedTree = true).assertCountEquals(1)
            onAllNodesWithText(ExecutionCopy.RETRY, substring = true, useUnmergedTree = true).assertCountEquals(1)
            onAllNodesWithText("None of your devices can run agents yet.", useUnmergedTree = true).assertCountEquals(0)
            onNodeWithTag(ExecutionPickerTags.RETRY, useUnmergedTree = true).performClick()
            assertEquals(1, retries)
        }
    }

    @Test
    fun anAuthenticatedHostWithoutAnExecutionNodeIsActionableWithoutRetryOrAnEmptyConstellationClaim() {
        val unavailable = input().copy(
            placement = null,
            moveTargets = null,
            executionUnavailable = true,
        ).toState()
        assertTrue(unavailable.targets.isEmpty(), "the known unavailable host cannot infer this device or its eligible destination")
        runDesktopComposeUiTest(width = 700, height = WindowHeight.value.toInt()) {
            setContent {
                Frame(700.dp) { ExecutionPickerContent(unavailable, ExecutionPickerControls(choose = { _, _ -> })) }
            }
            waitForIdle()
            val out = File("build/shell-execution-renders").apply { mkdirs() }.resolve("execution-unavailable.png")
            ImageIO.write(onNodeWithTag(ExecutionPickerTags.MODULE).captureToImage().toAwtImage(), "png", out)
            assertTrue(out.length() > 0)
            onAllNodesWithText("This device does not support moving agents.", useUnmergedTree = true).assertCountEquals(1)
            onAllNodesWithTag(ExecutionPickerTags.RETRY, useUnmergedTree = true).assertCountEquals(0)
            onAllNodesWithText("None of your devices can run agents yet.", useUnmergedTree = true).assertCountEquals(0)
        }
    }

    @Test
    fun aKnownEmptyPlacementShowsOnlyTheEmptyState() {
        val empty = input().copy(roster = ConstellationRoster("c0ffee", Phone, emptyList())).toState()
        runDesktopComposeUiTest(width = 700, height = WindowHeight.value.toInt()) {
            setContent { Frame(700.dp) { ExecutionPickerContent(empty, ExecutionPickerControls(choose = { _, _ -> })) } }
            waitForIdle()
            onAllNodesWithTag(ExecutionPickerTags.NOTICE, useUnmergedTree = true).assertCountEquals(1)
            onAllNodesWithText("None of your devices can run agents yet.", useUnmergedTree = true).assertCountEquals(1)
            onAllNodesWithTag(ExecutionPickerTags.RETRY, useUnmergedTree = true).assertCountEquals(0)
        }
    }

    @Test
    fun loadingAndErrorsDoNotClaimTheConstellationIsEmpty() {
        val empty = input().copy(roster = ConstellationRoster("c0ffee", Phone, emptyList()))
        val loading = empty.copy(roster = null).toState()
        val failure = empty.toState(failure = ExecutionBlock.MOVE_FAILED)
        listOf(loading, failure).forEach { state ->
            runDesktopComposeUiTest(width = 700, height = WindowHeight.value.toInt()) {
                setContent { Frame(700.dp) { ExecutionPickerContent(state, ExecutionPickerControls(choose = { _, _ -> })) } }
                waitForIdle()
                onAllNodesWithText("None of your devices can run agents yet.", useUnmergedTree = true).assertCountEquals(0)
            }
        }
    }

    @Test
    fun aHostWithoutAPickerShowsTheModuleAsUnavailable() = module(1200.dp, picker = null) {
        onNodeWithTag(ShellModuleTags.UNAVAILABLE).assertExists()
        assertTrue(!exists(ExecutionPickerTags.MODULE))
    }

    /** The side lane docks beside the page in wide windows; a phone draws the view over the page, which stays mounted. */
    @Test
    fun aLayoutPlacesTheModuleBesideThePageInAWideWindowAndOverThePageOnAPhone() = Widths.forEach { width ->
        runDesktopComposeUiTest(width = width.value.toInt(), height = WindowHeight.value.toInt()) {
            setContent {
                Frame(width) {
                    CompositionLocalProvider(LocalShellExecution provides picker) {
                        LettaShellWorkspace(workspace(), shellHost(), Modifier.size(width = width, height = WindowHeight))
                    }
                }
            }
            waitForIdle()
            if (width < TouchBelow) {
                val module = bounds(ExecutionPickerTags.MODULE)
                assertEquals(width.value, module.width.value, absoluteTolerance = 1f, message = "the view spans a phone at $width")
                assertTrue(exists(PageTag), "the page stays mounted beneath at $width")
            } else {
                val page = bounds(PageTag)
                val module = bounds(ExecutionPickerTags.MODULE)
                assertTrue(module.left >= page.right - Edge, "the module follows the page at $width")
                assertTrue(module.right <= width + Edge, "the module ends inside the window at $width")
                assertTrue(module.height >= WindowHeight / 2, "the module takes the lane's height at $width")
            }
        }
    }

    private fun workspace() = LettaShellWorkspaceState(
        header = ShellWorkspaceHeaderState(title = "Window title"),
        navigation = ShellWorkspaceNavigation(
            rail = ShellLibraryRailState(agents = listOf("agent-a" to "Ada"), focus = ShellRailFocus(selectedAgentId = "agent-a")),
            panel = ShellAgentPanelState(agent = ShellPanelAgent(name = "Ada", agentId = "agent-a")),
        ),
        layout = ShellWorkspaceLayout(
            lanes = ShellLayoutConfig(
                version = ShellLayoutConfig.VERSION,
                lanes = mapOf(
                    ShellLanes.MAIN to listOf(ModuleSlot(ShellViews.PAGE)),
                    ShellLanes.SIDE to listOf(ModuleSlot(ShellViews.EXECUTION)),
                ),
            ),
        ),
    )

    private fun shellHost() = LettaShellWorkspaceHost(
        actions = ShellWorkspaceNavigationActions(),
        slots = LettaShellWorkspaceSlots(
            main = { modifier -> Box(modifier.testTag(PageTag)) },
            agentCard = {},
            sidePane = {},
            overlays = {},
        ),
        chrome = ShellWindowChrome.Hoisted {},
        drawer = ShellWorkspaceDrawer(),
        events = ShellWorkspaceEvents(),
    )
}

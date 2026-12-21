@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.shell.placement

import androidx.compose.ui.test.hasContentDescription
import androidx.compose.foundation.layout.Box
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
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import ca.oculair.baken.ui.chat.AgentIdentityPillTestTags
import ca.oculair.baken.data.shell.ShellDestination
import java.io.File
import javax.imageio.ImageIO
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.control.ExecutionPicker
import ca.oculair.baken.data.node.control.ExecutionPickerActions
import ca.oculair.baken.data.node.control.ExecutionPickerFactory
import ca.oculair.baken.data.node.control.ExecutionPickerInput
import ca.oculair.baken.data.node.control.ExecutionPickerSource
import ca.oculair.baken.data.node.control.MoveTargets
import ca.oculair.baken.data.node.core.CoreNodeId
import ca.oculair.baken.data.node.membership.ConstellationMember
import ca.oculair.baken.data.node.membership.ConstellationRoster
import ca.oculair.baken.data.node.membership.MemberState
import ca.oculair.baken.data.node.placement.AgentPlacement
import ca.oculair.baken.data.node.placement.AgentReplication
import ca.oculair.baken.data.node.placement.AgentReplicationSource
import ca.oculair.baken.data.node.placement.ReplicationIndicator
import ca.oculair.baken.data.shell.layout.ShellLayoutConfig
import ca.oculair.baken.data.shell.layout.ShellLayoutConfigStore
import ca.oculair.baken.data.storage.InMemorySecureSettingsStore
import ca.oculair.baken.ui.host.LettaHost
import ca.oculair.baken.ui.host.LettaInput
import ca.oculair.baken.ui.host.ProvideLettaHost
import ca.oculair.baken.ui.shell.execution.ExecutionPickerTags
import ca.oculair.baken.ui.shell.execution.LocalExecutionPickers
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
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf

private const val OpenAgent = "agent-a"
private const val PageTag = "header-host-page"
private val WindowHeight = 900.dp
private val Widths = listOf(360.dp, 700.dp, 760.dp, 1200.dp)
private val Slack = 1.dp
private val PhoneId = CoreNodeId("a".repeat(64))
private val ServerId = CoreNodeId("c".repeat(64))

/** The confirmed host in the composer and the picker opened through + at phone through desktop widths. */
class ShellComposerHostTest {
    private val pickerSource = ExecutionPickerSource(flowOf(StubPickerFactory))

    private fun window(
        width: Dp,
        stream: MutableStateFlow<AgentReplication?>,
        withPicker: Boolean = true,
        block: ComposeUiTest.() -> Unit,
    ) = runDesktopComposeUiTest(width = width.value.toInt(), height = WindowHeight.value.toInt()) {
        val store = ShellLayoutConfigStore(InMemorySecureSettingsStore(), "shell.composer.host.lanes")
        store.commit(ShellLayoutConfig.Default)
        val source = AgentReplicationSource { agent -> if (agent.value == OpenAgent) stream else flowOf(null) }
        setContent {
            val input = if (width < LettaDimens.Pane.wideBreakpoint) LettaHost(input = LettaInput.Touch) else LettaHost.Pointer
            ProvideLettaHost(input) {
                SharedMaterialTheme(darkTheme = true) {
                    CompositionLocalProvider(
                        LocalAgentReplicationSource provides source,
                        LocalExecutionPickers provides if (withPicker) pickerSource else null,
                    ) {
                        val layout = ShellWorkspaceLayout(lanes = store.config.collectAsState().value, lanesStore = store)
                        LettaShellWorkspace(workspaceState(layout), workspaceHost(), Modifier.size(width, WindowHeight))
                    }
                }
            }
        }
        waitForIdle()
        block()
    }

    private fun ComposeUiTest.hostLines() =
        onAllNodesWithTag("agent-identity-host", useUnmergedTree = true).fetchSemanticsNodes()

    private fun ComposeUiTest.awaitHostLine() = waitUntil(timeoutMillis = 10_000) { hostLines().isNotEmpty() }

    private fun ComposeUiTest.hostHasText(text: String): Boolean =
        onAllNodes(hasText(text) and hasAnyAncestor(hasTestTag("agent-identity-host")), useUnmergedTree = true)
            .fetchSemanticsNodes().isNotEmpty()

    @Test
    fun behindHostAnnouncesReplicationLagInsteadOfConnecting() {
        val stream = MutableStateFlow<AgentReplication?>(AgentReplication(ReplicationIndicator.Behind(3), "server"))
        window(360.dp, stream) {
            awaitHostLine()
            val inside = hasAnyAncestor(hasTestTag(AgentIdentityPillTestTags.PILL))
            onNode(hasContentDescription("3 behind") and inside, useUnmergedTree = true).assertExists()
        }
    }

    @Test
    fun headerRendersNameAloneThenConfirmedDeviceThenNameAlone() {
        val stream = MutableStateFlow<AgentReplication?>(null)
        window(360.dp, stream) {
            val pill = onNodeWithTag(AgentIdentityPillTestTags.PILL)
            val inside = hasAnyAncestor(hasTestTag(AgentIdentityPillTestTags.PILL))
            val name = onNode(hasText("Ada") and inside, useUnmergedTree = true)
            val host = onNode(hasText("server") and inside, useUnmergedTree = true)
            val directory = File("build/reports/dynamic-chat-bar").apply { mkdirs() }
            name.assertExists()
            host.assertDoesNotExist()
            ImageIO.write(pill.captureToImage().toAwtImage(), "png", directory.resolve("unknown.png"))
            runOnIdle { stream.value = AgentReplication(ReplicationIndicator.CaughtUp, "server") }
            awaitHostLine()
            assertTrue(host.getUnclippedBoundsInRoot().top >= name.getUnclippedBoundsInRoot().bottom)
            onNode(hasText("Neon") and inside, useUnmergedTree = true).assertDoesNotExist()
            ImageIO.write(pill.captureToImage().toAwtImage(), "png", directory.resolve("confirmed.png"))
            runOnIdle { stream.value = AgentReplication(ReplicationIndicator.Moving, "desktop") }
            waitForIdle()
            host.assertExists()
            ImageIO.write(pill.captureToImage().toAwtImage(), "png", directory.resolve("moving.png"))
            runOnIdle { stream.value = null }
            host.assertDoesNotExist()
            name.assertExists()
            assertTrue(hostLines().isEmpty())
        }
    }

    @Test
    fun hostLineShowsConfirmedHostNameAndStaysOnOneLineAtEveryWidth() = Widths.forEach { width ->
        val stream = MutableStateFlow<AgentReplication?>(AgentReplication(ReplicationIndicator.CaughtUp, "server"))
        window(width, stream) {
            awaitHostLine()
            assertTrue(hostHasText("server"), "host line should show confirmed host name at $width")
            val bounds = hostLines().single().boundsInRoot.toDp(this)
            val inside = bounds.left >= -Slack && bounds.right <= width + Slack
            assertTrue(inside, "host line $bounds leaves the window at $width")
            assertTrue(bounds.bottom - bounds.top <= LettaDimens.Control.minTouchTarget, "host line stays one line at $width")
        }
    }

    @Test
    fun tappingRunOnOpensExecutionPickerAtEveryWidth() = Widths.forEach { width ->
        val stream = MutableStateFlow<AgentReplication?>(AgentReplication(ReplicationIndicator.CaughtUp, "server"))
        window(width, stream) {
            awaitHostLine()
            assertTrue(
                onAllNodesWithTag(ExecutionPickerTags.MODULE, useUnmergedTree = true).fetchSemanticsNodes().isEmpty(),
                "picker should not mount before tap at $width",
            )
            onNodeWithTag(ComposerTestTags.TOUCH_PLUS).performClick()
            onNode(hasText("Run on…")).performClick()
            waitUntil(timeoutMillis = 10_000) {
                onAllNodesWithTag(ExecutionPickerTags.MODULE, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
        }
    }

    @Test
    fun hostLineChangesHostOnlyAfterMoveIsConfirmed() {
        val stream = MutableStateFlow<AgentReplication?>(AgentReplication(ReplicationIndicator.CaughtUp, "server"))
        window(1200.dp, stream) {
            awaitHostLine()
            assertTrue(hostHasText("server"), "initial confirmed host should be server")

            // Move begins toward desktop: host line must keep showing server until confirmed.
            stream.value = AgentReplication(ReplicationIndicator.Moving, "desktop")
            waitForIdle()
            assertTrue(hostHasText("server"), "host line must stay on server while moving")
            assertTrue(!hostHasText("desktop"), "host line must not switch to unconfirmed target desktop")

            // Move completes on desktop: host line updates to desktop.
            stream.value = AgentReplication(ReplicationIndicator.CaughtUp, "desktop")
            waitUntil(timeoutMillis = 10_000) { hostHasText("desktop") }
            assertTrue(!hostHasText("server"), "host line should no longer show previous host server")
        }
    }

    @Test
    fun confirmedHostNameRulesHoldAcrossAllIndicatorStates() {
        assertEquals("server", confirmedHostName(AgentReplication(ReplicationIndicator.CaughtUp, "server"), null, "This device"))
        assertEquals("server", confirmedHostName(AgentReplication(ReplicationIndicator.Behind(3), "server"), null, "This device"))
        assertEquals(
            "server",
            confirmedHostName(
                AgentReplication(ReplicationIndicator.HolderOffline(Instant.fromEpochMilliseconds(1)), "server"),
                null,
                "This device",
            ),
        )
        assertEquals("laptop", confirmedHostName(AgentReplication(ReplicationIndicator.HeldHere, "laptop"), null, "This device"))
        assertEquals("This device", confirmedHostName(AgentReplication(ReplicationIndicator.HeldHere, null), null, "This device"))
        assertEquals("server", confirmedHostName(AgentReplication(ReplicationIndicator.Moving, "desktop"), "server", "This device"))
        assertNull(confirmedHostName(AgentReplication(ReplicationIndicator.Moving, "desktop"), null, "This device"))
        assertNull(confirmedHostName(AgentReplication(ReplicationIndicator.NoHolder, null), "server", "This device"))
        assertNull(confirmedHostName(null, "server", "This device"))
    }

    private fun workspaceState(layout: ShellWorkspaceLayout) = LettaShellWorkspaceState(
        header = ShellWorkspaceHeaderState(title = "Window title"),
        navigation = ShellWorkspaceNavigation(
            page = ShellDestination.Chat(OpenAgent),
            rail = ShellLibraryRailState(agents = listOf(OpenAgent to "Ada"), focus = ShellRailFocus(selectedAgentId = OpenAgent)),
            panel = ShellAgentPanelState(agent = ShellPanelAgent(name = "Ada", agentId = OpenAgent)),
        ),
        layout = layout,
    )

    private fun workspaceHost() = LettaShellWorkspaceHost(
        actions = ShellWorkspaceNavigationActions(),
        slots = LettaShellWorkspaceSlots(
            main = { modifier ->
                Box(modifier.testTag(PageTag)) {
                    val draft = ChatComposerUiState(text = "ready", model = ChatModelUiState("m", "Neon"))
                    ChatComposerPanel(ComposerInputs(draft, RecordingChatActions(), inChat = true))
                }
            },
            agentCard = {},
            sidePane = {},
            overlays = {},
        ),
        chrome = ShellWindowChrome.Inline,
        drawer = ShellWorkspaceDrawer(),
        events = ShellWorkspaceEvents(),
    )

    private object StubPickerFactory : ExecutionPickerFactory, ExecutionPickerActions {
        override fun create(agent: AgentId, scope: CoroutineScope): ExecutionPicker = ExecutionPicker(
            agent = agent,
            input = flowOf(
                ExecutionPickerInput(
                    agent = agent,
                    roster = ConstellationRoster(
                        "c0ffee",
                        PhoneId,
                        listOf(
                            ConstellationMember(PhoneId, "phone", MemberState.ACTIVE, setOf("node.execute", "store")),
                            ConstellationMember(ServerId, "server", MemberState.ACTIVE, setOf("node.execute", "store")),
                        ),
                    ),
                    placement = AgentPlacement(agent, ServerId.hex, 1, ServerId.hex, "active", null),
                    moveTargets = MoveTargets(1, ServerId.hex, emptySet(), mapOf(PhoneId to true)),
                    canMove = true,
                ),
            ),
            actions = this,
            scope = scope,
        )

        override suspend fun runNextTurn(agent: AgentId, target: CoreNodeId): Result<Unit> = Result.success(Unit)
        override suspend fun moveNow(agent: AgentId, target: CoreNodeId): Result<Unit> = Result.success(Unit)
    }
}

private fun Rect.toDp(test: ComposeUiTest): DpRect = with(test.density) { DpRect(left.toDp(), top.toDp(), right.toDp(), bottom.toDp()) }

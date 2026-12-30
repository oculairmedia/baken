@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.desktop

import ca.oculair.baken.data.shell.layout.ShellLayoutConfig
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import ca.oculair.baken.data.chat.runtime.NowActiveStatus
import ca.oculair.baken.data.desktopshell.ConversationTabsState
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.shell.ShellDestination
import ca.oculair.baken.data.shell.ShellWorkspaceState
import ca.oculair.baken.ui.shell.rememberShellWorkspaceState
import ca.oculair.baken.ui.components.tabs.LettaTab
import ca.oculair.baken.ui.host.LettaHost
import ca.oculair.baken.ui.host.desktopPointer
import ca.oculair.baken.ui.shell.nowactive.NowActiveBarState
import ca.oculair.baken.ui.shell.rail.ShellLibraryRailState
import ca.oculair.baken.ui.shell.rail.ShellRailFocus
import ca.oculair.baken.ui.shell.sidebar.ShellAgentPanelState
import ca.oculair.baken.ui.shell.sidebar.ShellPanelAgent
import ca.oculair.baken.ui.shell.workspace.LettaShellWorkspace
import ca.oculair.baken.ui.shell.workspace.LettaShellWorkspaceHost
import ca.oculair.baken.ui.shell.workspace.LettaShellWorkspaceSlots
import ca.oculair.baken.ui.shell.workspace.LettaShellWorkspaceState
import ca.oculair.baken.ui.shell.workspace.ShellSidebarControl
import ca.oculair.baken.ui.shell.workspace.ShellWindowChrome
import ca.oculair.baken.ui.shell.workspace.ShellWorkspaceDrawer
import ca.oculair.baken.ui.shell.workspace.ShellWorkspaceEvents
import ca.oculair.baken.ui.shell.workspace.ShellWorkspaceLayout
import ca.oculair.baken.ui.shell.workspace.ShellWorkspaceNavigation
import ca.oculair.baken.ui.shell.workspace.ShellWorkspaceNavigationActions
import ca.oculair.baken.ui.shell.workspace.ShellConversationTabs
import ca.oculair.baken.ui.shell.workspace.ShellMinimalHeader
import ca.oculair.baken.ui.shell.workspace.ShellWorkspaceHeaderState
import ca.oculair.baken.ui.shell.workspace.barHeight
import dev.nucleusframework.window.styling.TitleBarStyle
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class DesktopJewelWindowTest {
    @Test
    fun titleBarDecorationFollowsTheWindow() = runComposeUiTest {
        mainClock.autoAdvance = false
        val header = mutableStateOf<ShellWorkspaceHeaderState?>(
            ShellWorkspaceHeaderState(
                identity = NowActiveBarState("Chat", "Bob", status = NowActiveStatus.Idle, backgroundWorkAgentName = "Ada"),
            ),
        )
        var active by mutableStateOf(true)
        setContent { DesktopHostedTitleBarHeader("Chat", header, LettaHost.desktopPointer { "" }, active) }
        fun moves(): Boolean {
            val before = onNodeWithText("Ada is working").captureChip()
            mainClock.advanceTimeBy(300)
            return !before.contentEquals(onNodeWithText("Ada is working").captureChip())
        }
        mainClock.advanceTimeBy(100)
        assertTrue(moves(), "the running dot pulses while the window is in use")
        active = false
        mainClock.advanceTimeBy(100)
        assertFalse(moves(), "the running dot rests while another window is in use")
    }

    private fun SemanticsNodeInteraction.captureChip(): IntArray = captureToImage().toPixelMap().buffer

    @Test
    fun aMissingCatalogRowRemainsInTheOpenTabs() = runComposeUiTest {
        var result: List<LettaTab> = emptyList()
        setContent {
            val tabs = rememberOpenTabs(ConversationTabsState(transientConversationId = "deleted-chat"), emptyList())
            SideEffect { result = tabs }
        }
        waitForIdle()
        runOnIdle {
            assertEquals(listOf("deleted-chat"), result.map { it.key })
            assertTrue(result.single().isTransient)
        }
    }

    @Test
    fun anUnavailableTargetIsLabeledInTheOpenTabs() = runComposeUiTest {
        var result: List<LettaTab> = emptyList()
        val workspace = ShellWorkspaceState().apply {
            bindSource("test-source", 1)
            selectFocus(ca.oculair.baken.data.shell.CurrentFocus("chat", AgentId("agent-1"), ConversationId("deleted-chat"),
                ca.oculair.baken.data.shell.CurrentFocusChatMode.Exact))
            reportAvailability(requestToken(), conversation = ca.oculair.baken.data.shell.FocusAvailability.Unavailable)
        }
        setContent {
            val tabs = rememberOpenTabs(
                ConversationTabsState(transientConversationId = "deleted-chat"), emptyList(), workspace,
            )
            SideEffect { result = tabs }
        }
        waitForIdle()
        runOnIdle {
            assertEquals("Unavailable conversation", result.single().title)
        }
    }

    @Test
    fun workspaceHolderRestoresFocusTabsAndEditorAfterLayoutChange() = runComposeUiTest {
        var mounted by mutableStateOf(true)
        var width by mutableStateOf(900)
        var registry by mutableStateOf(SaveableStateRegistry(null) { true })
        var current: ShellWorkspaceState? = null
        var saved: Map<String, List<Any?>>? = null
        setContent {
            if (mounted) {
                CompositionLocalProvider(LocalSaveableStateRegistry provides registry) {
                    val workspace = rememberShellWorkspaceState(ShellDestination.Home)
                    SideEffect { current = workspace }
                    Box(Modifier.width(width.dp).height(200.dp)) {}
                }
            }
        }
        waitForIdle()
        val original = requireNotNull(current)
        runOnIdle {
            original.bindSource("test-source", 1)
            original.navigate(ShellDestination.Chat("agent-1", "conv-1"))
            original.tabs = ConversationTabsState(listOf("conv-1"), "conv-2")
            original.navigate(ShellDestination.AgentEditor("agent-2"))
            original.railExpanded = false
            width = 500
        }
        waitForIdle()
        runOnIdle {
            assertSame(original, current)
            assertEquals(AgentId("agent-1"), original.currentFocus.agentId)
            assertEquals(ConversationId("conv-1"), original.currentFocus.conversationId)
            saved = registry.performSave()
            mounted = false
        }
        waitForIdle()
        runOnIdle {
            registry = SaveableStateRegistry(saved) { true }
            mounted = true
        }
        waitForIdle()
        runOnIdle {
            val restored = requireNotNull(current)
            restored.bindSource("test-source", 1)
            assertEquals(AgentId("agent-1"), restored.currentFocus.agentId)
            assertEquals(ConversationId("conv-1"), restored.currentFocus.conversationId)
            assertEquals(ConversationTabsState(listOf("conv-1"), "conv-2"), restored.tabs)
            assertEquals(ShellDestination.AgentEditor("agent-2"), restored.agentEditor)
            assertFalse(restored.railExpanded)
        }
    }

    @Test
    fun idleHoistedHeaderDoesNotRecomposeContent() = runDesktopComposeUiTest(width = 1440, height = 900) {
        mainClock.autoAdvance = false
        val header = mutableStateOf<ShellWorkspaceHeaderState?>(null)
        val title = mutableStateOf("Workspace title")
        var contentPasses = 0
        setContent {
            val style = rememberDesktopTitleBarStyle(header)
            val frame = Any()
            SideEffect { contentPasses++ }
            Column {
                DesktopTitleBarHeader("Fallback", header, Modifier.width(1440.dp).height(style.metrics.height))
                // The old window binding and DesktopShellFrame had a fresh identity on each pass.
                HeaderLoopWorkspace(header, title, frame)
            }
        }
        repeat(10) { mainClock.advanceTimeByFrame() }
        val settled = contentPasses
        repeat(60) { mainClock.advanceTimeByFrame() }
        println("desktop workspace tracer: settle=$settled, after60=$contentPasses")
        assertTrue(settled > 0 && header.value != null, "the workspace must compose and hoist its header")
        assertEquals(settled, contentPasses, "idle window content must settle across 60 frames")
        runOnIdle { title.value = "Renamed workspace" }
        repeat(5) { mainClock.advanceTimeByFrame() }
        onNodeWithText("Renamed workspace").assertExists()
        assertEquals(settled, contentPasses, "a real workspace header update stays in the title bar")
    }

    @Test
    fun headerUpdatesStayInTitleBarAndIdleContentSettles() = runComposeUiTest {
        mainClock.autoAdvance = false
        val header = mutableStateOf<ShellWorkspaceHeaderState?>(null)
        var contentPasses = 0
        var observedStyle: TitleBarStyle? = null
        setContent {
            val style = rememberDesktopTitleBarStyle(header)
            SideEffect {
                contentPasses++
                observedStyle = style
            }
            Column {
                DesktopTitleBarHeader("Fallback", header, Modifier.width(900.dp).height(style.metrics.height))
                Text("Window content")
            }
        }
        repeat(10) { mainClock.advanceTimeByFrame() }
        val settled = contentPasses
        repeat(60) { mainClock.advanceTimeByFrame() }
        assertTrue(settled > 0, "window content must have composed")
        assertEquals(settled, contentPasses, "idle content must settle across 60 frames")
        onNodeWithText("Fallback").assertExists()
        runOnIdle { header.value = ShellWorkspaceHeaderState(title = "Updated title") }
        repeat(2) { mainClock.advanceTimeByFrame() }
        onNodeWithText("Updated title").assertExists()
        println("desktop header tracer: settled=$settled, after60=$settled, afterTitle=$contentPasses")
        assertEquals(settled, contentPasses, "a title-only update must stay in the title bar")

        runOnIdle {
            header.value = ShellWorkspaceHeaderState(
                tabs = ShellConversationTabs(listOf(LettaTab("chat", "Open chat")), activeKey = "chat"),
            )
        }
        repeat(2) { mainClock.advanceTimeByFrame() }
        onNodeWithText("Open chat").assertExists()
        assertEquals(Color.Transparent, checkNotNull(observedStyle).colors.border, "tabs join the page without a hairline")
        runOnIdle { header.value = ShellWorkspaceHeaderState(title = "Compact", minimal = ShellMinimalHeader(null, {})) }
        repeat(2) { mainClock.advanceTimeByFrame() }
        onNodeWithText("Compact").assertExists()
        assertEquals(checkNotNull(header.value).barHeight(48.dp), checkNotNull(observedStyle).metrics.height)
    }

    @Test
    fun `window host retains Nucleus native decoration contract`() {
        val project = desktopProjectDirectory()
        val source = project.resolve(
            "src/main/kotlin/ca/oculair/baken/desktop/DesktopJewelWindow.kt",
        ).readText()
        val build = project.resolve("build.gradle.kts").readText()

        assertContains(source, "DecoratedWindow(")
        assertContains(source, "BasicTitleBar(")
        assertContains(source, "style = titleBarStyle")
        assertFalse(source.lineSequence().any { it.trim().startsWith("undecorated = true") })
        // Nucleus 3 has one window runtime (Tao), which nucleus-application brings; the AWT and JNI
        // decorated-window backends are gone and must not come back.
        assertContains(source, "import dev.nucleusframework.application.DecoratedWindow")
        assertContains(build, "libs.nucleus.application")
        listOf("decorated.window.awt", "decorated.window.jni", "decorated-window-awt", "decorated-window-jni").forEach {
            assertFalse(build.contains(it), "build.gradle.kts must not bring back the $it backend")
        }
    }
}

/** The real shared workspace over a changing frame, without an AWT window or backend services. */
@Composable
private fun HeaderLoopWorkspace(header: MutableState<ShellWorkspaceHeaderState?>, title: State<String>, frame: Any) {
    val host = remember {
        LettaShellWorkspaceHost(
            actions = ShellWorkspaceNavigationActions(),
            slots = LettaShellWorkspaceSlots(main = { Text("Content", it) }, agentCard = {}, sidePane = {}, overlays = {}),
            chrome = ShellWindowChrome.Hoisted { header.value = it },
            drawer = ShellWorkspaceDrawer(),
            events = ShellWorkspaceEvents(),
        )
    }
    LettaShellWorkspace(
        state = LettaShellWorkspaceState(
            header = ShellWorkspaceHeaderState(
                title = title.value,
                sidebar = ShellSidebarControl(false, onToggle = { frame.hashCode() }),
            ),
            navigation = ShellWorkspaceNavigation(
                ShellLibraryRailState(emptyList(), ShellRailFocus()),
                ShellAgentPanelState(ShellPanelAgent(name = "", agentId = "")),
            ),
            layout = ShellWorkspaceLayout(lanes = ShellLayoutConfig.Default, reducedMotion = true),
        ),
        host = host,
    )
}

internal fun desktopProjectDirectory(): File {
    val workingDirectory = File(System.getProperty("user.dir"))
    return generateSequence(workingDirectory) { it.parentFile }
        .flatMap { root ->
            sequenceOf(root.resolve("desktop"), root.resolve("android-compose/desktop"))
        }
        .firstOrNull { candidate -> candidate.resolve("build.gradle.kts").isFile }
        ?: error("Could not locate the desktop Gradle project from $workingDirectory")
}

@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.shell.workspace

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.runDesktopComposeUiTest
import ca.oculair.baken.data.shell.ShellDestination
import ca.oculair.baken.data.shell.layout.ModuleSlot
import ca.oculair.baken.data.shell.layout.ShellLayoutConfigStore
import ca.oculair.baken.data.shell.layout.ShellViews
import ca.oculair.baken.data.storage.InMemorySecureSettingsStore
import ca.oculair.baken.ui.markdown.LocalBrowserUriHandler
import ca.oculair.baken.ui.shell.rail.ShellLibraryRailState
import ca.oculair.baken.ui.shell.rail.ShellRailFocus
import ca.oculair.baken.ui.shell.sidebar.ShellAgentPanelState
import ca.oculair.baken.ui.shell.sidebar.ShellPanelAgent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ShellPageContinuityTest {
    private val store = ShellLayoutConfigStore(InMemorySecureSettingsStore(), "page-links")
    private val page = mutableStateOf<ShellDestination>(ShellDestination.Home)
    private val opened = mutableListOf<String>()
    private val external = object : UriHandler {
        override fun openUri(uri: String) { opened += uri }
    }
    private lateinit var handler: UriHandler
    private lateinit var identity: Any
    private var disposals = 0

    private val host = LettaShellWorkspaceHost(
        actions = ShellWorkspaceNavigationActions(),
        slots = LettaShellWorkspaceSlots(
            main = { _ ->
                val token = remember { Any() }
                val links = LocalBrowserUriHandler.current ?: LocalUriHandler.current
                SideEffect {
                    identity = token
                    handler = links
                }
                DisposableEffect(Unit) { onDispose { disposals++ } }
            },
            agentCard = {}, sidePane = {}, overlays = {},
        ),
        chrome = ShellWindowChrome.Hoisted {},
        drawer = ShellWorkspaceDrawer(),
        events = ShellWorkspaceEvents(),
    )

    private fun state() = LettaShellWorkspaceState(
        header = ShellWorkspaceHeaderState(title = "Window title"),
        navigation = ShellWorkspaceNavigation(
            rail = ShellLibraryRailState(agents = listOf("agent-a" to "Ada"), focus = ShellRailFocus(selectedAgentId = "agent-a")),
            panel = ShellAgentPanelState(agent = ShellPanelAgent(name = "Ada", agentId = "agent-a")),
            page = page.value,
        ),
        layout = ShellWorkspaceLayout(lanes = ca.oculair.baken.data.shell.layout.ShellLayoutConfig.Default, lanesStore = store),
    )

    @Test
    fun pageSurvivesChatWhileLinksChangeTarget() = runDesktopComposeUiTest(width = 1200, height = 800) {
        setContent {
            CompositionLocalProvider(LocalUriHandler provides external, LocalBrowserSupport provides { true }) {
                LettaShellWorkspace(state(), host, Modifier)
            }
        }
        val initial = runOnIdle { identity }
        runOnIdle {
            handler.openUri("https://example.com/home")
            page.value = ShellDestination.Chat()
        }
        val chatUrl = "https://example.com/chat"
        runOnIdle {
            assertSame(initial, identity)
            assertEquals(0, disposals)
            handler.openUri(chatUrl)
            assertTrue(ModuleSlot(ShellViews.BROWSER, chatUrl) in store.config.value.sideLane())
            page.value = ShellDestination.Memory()
        }
        runOnIdle {
            assertSame(initial, identity)
            assertEquals(0, disposals)
            handler.openUri("https://example.com/memory")
            assertEquals(listOf("https://example.com/home", "https://example.com/memory"), opened)
        }
    }
}

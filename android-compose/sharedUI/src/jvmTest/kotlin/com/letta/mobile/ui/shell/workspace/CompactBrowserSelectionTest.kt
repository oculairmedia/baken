@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.letta.mobile.ui.shell.workspace

import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import com.letta.mobile.data.shell.ShellDestination
import com.letta.mobile.data.shell.layout.ModuleSlot
import com.letta.mobile.data.shell.layout.ShellLanes
import com.letta.mobile.data.shell.layout.ShellLayoutConfig
import com.letta.mobile.data.shell.layout.ShellLayoutConfigStore
import com.letta.mobile.data.shell.layout.ShellViews
import com.letta.mobile.data.storage.InMemorySecureSettingsStore
import com.letta.mobile.ui.markdown.LocalBackgroundLink
import com.letta.mobile.ui.markdown.LocalBrowserUriHandler
import com.letta.mobile.ui.shell.rail.ShellRailFocus
import com.letta.mobile.ui.shell.rail.ShellLibraryRailState
import com.letta.mobile.ui.shell.sidebar.ShellAgentPanelState
import com.letta.mobile.ui.shell.sidebar.ShellPanelAgent
import kotlin.test.Test
import kotlin.test.assertEquals

class CompactBrowserSelectionTest {
    @Test
    fun reopensAnEarlierSideBrowser() = browserSelection(startInMain = false)

    @Test
    fun reopensAnEarlierMainBrowser() = browserSelection(startInMain = true)

    @Test
    fun unsupportedProviderOpensExternallyWithoutAllocatingSlot() = browserSelection(startInMain = false, supported = false)

    private fun browserSelection(startInMain: Boolean, supported: Boolean = true) = runDesktopComposeUiTest(width = 360, height = 800) {
        val a = "https://a.example"
        val b = "https://b.example"
        val slotA = ModuleSlot(ShellViews.BROWSER, a)
        val slotB = ModuleSlot(ShellViews.BROWSER, b)
        val store = ShellLayoutConfigStore.forBackend(InMemorySecureSettingsStore(), null)
        val mainSlots = listOf(ModuleSlot(ShellViews.PAGE)) + if (startInMain) listOf(slotA) else emptyList()
        val default = ShellLayoutConfig.Default
        store.save(default.copy(lanes = default.lanes + mapOf(ShellLanes.MAIN to mainSlots, ShellLanes.SIDE to emptyList())))
        val openedExternally = mutableListOf<String>()
        val external = object : UriHandler {
            override fun openUri(uri: String) { openedExternally += uri }
        }
        lateinit var foreground: UriHandler
        var background: ((String) -> Unit)? = null
        val host = LettaShellWorkspaceHost(
            actions = ShellWorkspaceNavigationActions(),
            slots = LettaShellWorkspaceSlots(main = {
                foreground = checkNotNull(LocalBrowserUriHandler.current)
                background = LocalBackgroundLink.current
            }, agentCard = {}, sidePane = {}, overlays = {}),
            chrome = ShellWindowChrome.Hoisted {},
            drawer = ShellWorkspaceDrawer(),
            events = ShellWorkspaceEvents(),
        )
        setContent { CompactBrowserWorkspace(store, host, external, supported) }
        runOnIdle { foreground.openUri(a) }
        if (!supported) {
            assertEquals(listOf(a), openedExternally)
            assertEquals(emptyList(), store.config.value.sideLane())
            onNodeWithText(a, substring = true).assertDoesNotExist()
            return@runDesktopComposeUiTest
        }
        assertEquals(emptyList(), openedExternally)
        fun assertSelected(url: String) {
            onNodeWithText("Page: $url").assertIsDisplayed()
            onNode(hasContentDescription("Browser address") and hasText(url)).assertIsDisplayed()
        }
        assertSelected(a)
        runOnIdle { foreground.openUri(b) }
        assertSelected(b)
        runOnIdle { foreground.openUri(a) }
        assertSelected(a)
        onNodeWithText(b, substring = true).assertDoesNotExist()
        val c = "https://c.example"
        runOnIdle {
            val openBackground = checkNotNull(background)
            openBackground(b)
            openBackground(a)
            openBackground(c)
        }
        assertSelected(a)
        onNodeWithText(c, substring = true).assertDoesNotExist()
        val slots = listOf(slotA, slotB, ModuleSlot(ShellViews.BROWSER, c))
        val mainCount = if (startInMain) 1 else 0
        assertBrowserSlots(store, expectedMain = slots.take(mainCount), expectedSide = slots.drop(mainCount))
    }

    private fun assertBrowserSlots(
        store: ShellLayoutConfigStore,
        expectedMain: List<ModuleSlot>,
        expectedSide: List<ModuleSlot>,
    ) {
        val config = store.config.value
        assertEquals(expectedSide, config.sideLane().filter { it.view == ShellViews.BROWSER })
        assertEquals(expectedMain, config.mainLane().filter { it.view == ShellViews.BROWSER })
    }
}

@Composable
private fun CompactBrowserWorkspace(
    store: ShellLayoutConfigStore,
    host: LettaShellWorkspaceHost,
    external: UriHandler,
    supported: Boolean,
) {
        val lanes = store.config.collectAsState().value
        CompositionLocalProvider(
            LocalUriHandler provides external,
            LocalBrowserSupport provides { supported },
            LocalBrowserPane provides { url, modifier, _ -> Text("Page: $url", modifier) },
        ) {
            LettaShellWorkspace(
                LettaShellWorkspaceState(
                    header = ShellWorkspaceHeaderState(title = "Browser test"),
                    navigation = ShellWorkspaceNavigation(
                        ShellLibraryRailState(emptyList(), ShellRailFocus()),
                        ShellAgentPanelState(ShellPanelAgent(name = "Ada", agentId = "agent-a")),
                        page = ShellDestination.Chat(),
                    ),
                    layout = ShellWorkspaceLayout(lanes = lanes, lanesStore = store),
                ),
                host,
                Modifier.size(360.dp, 800.dp),
            )
        }
}

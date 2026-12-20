@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.shell.workspace

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material3.TextField
import androidx.compose.runtime.remember
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.platform.testTag
import ca.oculair.baken.ui.markdown.SharedMarkdownText
import ca.oculair.baken.ui.share.OutgoingShare
import ca.oculair.baken.ui.share.OutgoingShareResult
import ca.oculair.baken.ui.share.OutgoingShareSheet
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import ca.oculair.baken.data.shell.ShellDestination
import ca.oculair.baken.data.shell.layout.ModuleSlot
import ca.oculair.baken.data.shell.layout.ShellLanes
import ca.oculair.baken.data.shell.layout.ShellLayoutConfig
import ca.oculair.baken.data.shell.layout.ShellLayoutConfigStore
import ca.oculair.baken.data.shell.layout.ShellViews
import ca.oculair.baken.data.storage.InMemorySecureSettingsStore
import ca.oculair.baken.ui.markdown.LocalBackgroundLink
import ca.oculair.baken.ui.markdown.LocalBrowserUriHandler
import ca.oculair.baken.ui.shell.rail.ShellRailFocus
import ca.oculair.baken.ui.shell.rail.ShellLibraryRailState
import ca.oculair.baken.ui.shell.sidebar.ShellAgentPanelState
import ca.oculair.baken.ui.shell.sidebar.ShellPanelAgent
import kotlin.test.Test
import kotlin.test.assertEquals

class CompactBrowserSelectionTest {
    @Test
    fun listingTapShowsShareAndCloseReturnsToDraft() = runDesktopComposeUiTest(width = 360, height = 800) {
        val url = "https://www.kijiji.ca/v-servers/toronto/listing/123"
        val store = ShellLayoutConfigStore.forBackend(InMemorySecureSettingsStore(), null)
        val initial = store.config.value
        val external = object : UriHandler {
            override fun openUri(uri: String) = error("Unexpected external navigation: $uri")
        }
        val host = LettaShellWorkspaceHost(
            actions = ShellWorkspaceNavigationActions(),
            slots = LettaShellWorkspaceSlots(main = {
                val draft = remember { mutableStateOf("") }
                Column {
                    TextField(draft.value, { draft.value = it }, Modifier.testTag("draft"))
                    SharedMarkdownText("[Server listing]($url)")
                }
            }, agentCard = {}, sidePane = {}, overlays = {}),
            chrome = ShellWindowChrome.Hoisted {},
            drawer = ShellWorkspaceDrawer(),
            events = ShellWorkspaceEvents(),
        )
        val shared = mutableListOf<String?>()
        val sheet = object : OutgoingShareSheet {
            override val isSupported = true
            override suspend fun share(share: OutgoingShare): OutgoingShareResult {
                shared += share.text
                return OutgoingShareResult.Shown
            }
        }
        setContent {
            CompositionLocalProvider(LocalBrowserShareSheet provides sheet) {
                CompactBrowserWorkspace(store, host, external, true)
            }
        }
        onNodeWithTag("draft").performTextInput("Which one?")
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("Server listing")).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithText("Server listing").performTouchInput { click(androidx.compose.ui.geometry.Offset(12f, centerY)) }
        onNodeWithText("Page: $url").assertIsDisplayed()
        onNodeWithContentDescription("Browser address").performTextReplacement("https://draft.example")
        onNodeWithText("Share").assertIsDisplayed().performClick()
        runOnIdle { assertEquals(url, shared.single()) }
        onNodeWithText("Close").performClick()
        onNodeWithText("Page: $url").assertDoesNotExist()
        onNodeWithText("Which one?").assertIsDisplayed()
        assertEquals(initial, store.config.value)
    }

    @Test
    fun reopensAnEarlierSideBrowser() = browserSelection(startInMain = false)

    @Test
    fun reopensAnEarlierMainBrowser() = browserSelection(startInMain = true)

    @Test
    fun unsupportedProviderOpensExternallyWithoutAllocatingSlot() = browserSelection(startInMain = false, supported = false)

    @Test
    fun unsupportedSavedBrowserCanOpenOnlyAValidWebAddress() = runDesktopComposeUiTest(width = 360, height = 320) {
        val url = "https://saved.example/dashboard"
        val saved = ModuleSlot(ShellViews.BROWSER, url)
        val store = ShellLayoutConfigStore.forBackend(InMemorySecureSettingsStore(), null)
        val initial = ShellLayoutConfig.Default
        store.save(initial.copy(lanes = initial.lanes + (ShellLanes.SIDE to listOf(saved))))
        val selected = mutableStateOf(store.config.value.sideLane().single())
        val opened = mutableListOf<String>()
        val external = object : UriHandler {
            override fun openUri(uri: String) { opened += uri }
        }
        setContent {
            CompositionLocalProvider(
                LocalBrowserLayout provides store,
                LocalUriHandler provides external,
                LocalBrowserSupport provides { false },
                LocalBrowserPane provides { _, _, _ -> error("An unsupported provider must not mount") },
            ) {
                ShellBrowserModule(selected.value, Modifier.size(360.dp, 320.dp))
            }
        }

        onNodeWithText("Browser unavailable").assertIsDisplayed()
        onNodeWithContentDescription("Browser address").assertDoesNotExist()
        onNodeWithText("Open externally").assertIsDisplayed().performClick()
        runOnIdle {
            assertEquals(listOf(url), opened)
            assertEquals(listOf(saved), store.config.value.sideLane())
            selected.value = saved.copy(objectRef = "javascript:alert(1)")
        }
        onNodeWithText("Browser unavailable").assertIsDisplayed()
        onNodeWithText("Open externally").assertDoesNotExist()
        assertEquals(listOf(url), opened)
    }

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

package ca.oculair.baken.ui.shell

import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import ca.oculair.baken.data.home.FleetSortKey
import ca.oculair.baken.data.home.HomePageActions
import ca.oculair.baken.data.home.HomePageState
import ca.oculair.baken.data.home.HomeShortcut
import ca.oculair.baken.data.shell.ShellDestination
import ca.oculair.baken.ui.icons.LettaIcons
import ca.oculair.baken.ui.shell.header.HeaderAction
import ca.oculair.baken.ui.shell.header.HeaderControls
import ca.oculair.baken.ui.shell.header.HeaderNav
import ca.oculair.baken.ui.shell.header.HeaderTitle
import ca.oculair.baken.ui.shell.header.ShellHeader
import ca.oculair.baken.ui.shell.header.ShellHeaderDefaults
import ca.oculair.baken.ui.shell.header.ShellHeaderTags
import ca.oculair.baken.ui.shell.header.UnifiedSearchSources
import ca.oculair.baken.ui.shell.header.ShellSearchContext
import ca.oculair.baken.ui.shell.header.rememberShellSearchSlot
import ca.oculair.baken.ui.shell.pages.home.HomePageCallbacks
import ca.oculair.baken.ui.shell.pages.home.HomePageNavigation
import ca.oculair.baken.ui.shell.pages.home.HomePageOptions
import ca.oculair.baken.ui.shell.pages.home.HomePageTags
import ca.oculair.baken.ui.shell.scaffold.LettaPageScaffold
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.jupiter.api.Tag
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The Android root and pushed pages at phone size, framed as the Android screens frame them
 * (letta-mobile-kg4vy): the shared [ShellHeader] in [LettaPageScaffold]'s header slot on a touch host.
 * The header must sit at the top, right under the status bar, at its app-bar height, and the page
 * must fill the rest of the window. The regression: the header's free-width lane filled the slot's
 * whole height, so the header took the full page, centred its row mid-screen and left the content
 * zero height.
 *
 * Robolectric reports no system bars, so the phone's are dispatched as an edge-to-edge window gets them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, qualifiers = "w411dp-h891dp-xxhdpi")
@Tag("integration")
class ShellHeaderPageLayoutTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun homeHeaderSitsAtTheTopAndTheHomePageFillsTheRest() {
        show(content = { modifier -> HomeContent(modifier) }) {
            // As HomeScreen: menu, title with the backend label, the Home search and Settings.
            ShellHeader(
                title = HeaderTitle.Text("Admin", "Iroh · 100.93.254.12:4501", onSubtitleClick = {}),
                search = rememberShellSearchSlot(home = NoopHome, context = ShellSearchContext(onHome = true), sources = UnifiedSearchSources(), onOpen = {}),
                controls = HeaderControls(
                    nav = HeaderNav.Menu(onClick = {}),
                    actions = listOf(HeaderAction.Icon(LettaIcons.Settings, "Settings") {}),
                ),
            )
        }
        assertHeaderAtTopAndContentFills(HOME_PAGE)
        assertTrue("the Home composer is laid out", bounds(HOME_COMPOSER).height > 0.dp)
    }

    @Test
    fun channelsHeaderSitsAtTheTopAndThePageFillsTheRest() = assertPushedPage(PushedPage.Channels)

    @Test
    fun memoryHeaderSitsAtTheTopAndThePageFillsTheRest() = assertPushedPage(PushedPage.Memory)

    @Test
    fun skillsHeaderSitsAtTheTopAndThePageFillsTheRest() = assertPushedPage(PushedPage.Skills)

    /** Channels, Memory and Skills: a back arrow and a title, as their screens draw them. */
    private fun assertPushedPage(page: PushedPage) {
        show(content = { modifier -> Box(modifier.fillMaxSize().testTag(CONTENT.value)) }) {
            ShellHeader(
                title = HeaderTitle.Text(page.name),
                controls = HeaderControls(nav = HeaderNav.Back(onClick = {})),
            )
        }
        assertHeaderAtTopAndContentFills(CONTENT)
    }

    private fun show(content: @Composable (Modifier) -> Unit, header: @Composable () -> Unit) {
        lateinit var view: View
        composeRule.setContent {
            view = LocalView.current
            MaterialTheme {
                LettaPageScaffold(
                    containerColor = MaterialTheme.colorScheme.surfaceContainer,
                    header = header,
                ) { padding -> content(Modifier.padding(padding)) }
            }
        }
        composeRule.runOnIdle { dispatchPhoneInsets(view) }
        composeRule.waitForIdle()
        density = view.resources.displayMetrics.density
    }

    @Composable
    private fun HomeContent(modifier: Modifier) {
        ShellPage(
            destination = ShellDestination.Home,
            deps = ShellPageDeps(
                home = shellHomePage(
                    state = HomePageState(),
                    callbacks = HomePageCallbacks(NoopHome, NoopNavigation),
                    // The shell binding's prompt bar is the shared chat composer; a sized stand-in is enough to lay out.
                    options = HomePageOptions(
                        showTitle = false,
                        showSearch = false,
                        touch = true,
                        promptBar = { _, _, modifier -> Box(modifier.height(PROMPT_BAR_HEIGHT)) },
                    ),
                ),
            ),
            modifier = modifier,
        )
    }

    private var density = 1f

    private fun assertHeaderAtTopAndContentFills(content: PageTag) {
        val status = (STATUS_BAR_PX / density).dp
        val nav = (NAV_BAR_PX / density).dp
        val window = composeRule.onRoot().getBoundsInRoot().bottom
        val headerHeight = ShellHeaderDefaults.TouchMinHeight
        val header = bounds(HEADER)
        val page = bounds(content)

        assertDpEquals(Expected.HeaderTop, status, header.top)
        assertDpEquals(Expected.HeaderHeight, headerHeight, header.height)
        assertDpEquals(Expected.ContentTop, status + headerHeight, page.top)
        assertDpEquals(Expected.ContentBottom, window - nav, page.bottom)
    }

    private fun dispatchPhoneInsets(view: View) {
        val insets = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, STATUS_BAR_PX, 0, 0))
            .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, NAV_BAR_PX))
            .build()
        ViewCompat.dispatchApplyWindowInsets(view, insets)
    }

    private fun bounds(tag: PageTag): DpRect = composeRule.onNodeWithTag(tag.value, useUnmergedTree = true).getBoundsInRoot()

    private fun assertDpEquals(expectation: Expected, expected: Dp, actual: Dp) =
        assertEquals(expectation.message, expected.value, actual.value, 1f)

    /** A node the layout is measured by. */
    @JvmInline
    private value class PageTag(val value: String)

    /** The pages pushed under Home that frame a back-arrow header the same way. */
    private enum class PushedPage { Channels, Memory, Skills }

    /** What each layout assertion checks. */
    private enum class Expected(val message: String) {
        HeaderTop("header starts right under the status bar"),
        HeaderHeight("header keeps its app-bar height"),
        ContentTop("content starts under the header"),
        ContentBottom("content fills down to the navigation bar"),
    }

    private object NoopHome : HomePageActions {
        override fun refresh() = Unit
        override fun updateSearchQuery(query: String) = Unit
        override fun clearSearch() = Unit
        override fun selectSort(key: FleetSortKey) = Unit
        override fun reorderPins(keys: List<String>) = Unit
        override fun setShortcutPinned(shortcut: HomeShortcut, pinned: Boolean) = Unit
        override fun setAgentPinned(agentId: String, pinned: Boolean) = Unit
    }

    private companion object {
        /** A phone's status bar (24dp) and gesture bar (16dp) at xxhdpi. */
        const val STATUS_BAR_PX = 72
        const val NAV_BAR_PX = 48
        val CONTENT = PageTag("content")
        val HEADER = PageTag(ShellHeaderTags.HEADER)
        val HOME_PAGE = PageTag(HomePageTags.PAGE)
        val HOME_COMPOSER = PageTag(HomePageTags.COMPOSER)
        val PROMPT_BAR_HEIGHT = 72.dp

        val NoopNavigation = HomePageNavigation(
            onSubmitPrompt = {},
            onOpenConversation = {},
            onOpenAgent = {},
            onOpenShortcut = {},
        )
    }
}

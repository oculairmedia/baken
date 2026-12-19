@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.shell.workspace

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import ca.oculair.baken.data.shell.layout.ModuleSlot
import ca.oculair.baken.data.shell.layout.ShellViews
import ca.oculair.baken.ui.browser.BrowserToolbar
import ca.oculair.baken.ui.browser.BrowserToolbarActions
import ca.oculair.baken.ui.browser.BrowserToolbarState
import kotlin.test.Test
import kotlin.test.assertEquals

class BrowserPaneRecompositionTest {
    @Test
    fun sameDocumentHistoryUpdatesTheAddressAndActionsWithoutClearingErrors() = runDesktopComposeUiTest(width = 640, height = 240) {
        val first = "https://example.test/dashboard"
        val next = "$first#activity"
        var state by mutableStateOf(BrowserToolbarState(currentUrl = first, error = "offline"))
        val opened = mutableListOf<String>()
        val actions = BrowserToolbarActions(openExternal = { opened += it })
        setContent { BrowserToolbar(first, state, actions) }

        val back = onNodeWithContentDescription("Back")
        val forward = onNodeWithContentDescription("Forward")
        val address = onNodeWithContentDescription("Browser address")
        back.assertIsNotEnabled()
        runOnIdle { state = state.withBrowserHistory(next, canGoBack = true, canGoForward = false) }
        address.assertTextContains(next)
        back.assertIsEnabled()
        forward.assertIsNotEnabled()
        onNodeWithText("Load failed: offline").assertIsDisplayed()
        onNodeWithContentDescription("Open externally").performClick()
        assertEquals(listOf(next), opened)

        runOnIdle { state = state.withBrowserHistory(first, canGoBack = false, canGoForward = true) }
        address.assertTextContains(first)
        back.assertIsNotEnabled()
        forward.assertIsEnabled()
        runOnIdle { state = state.withBrowserHistory("file:///private", canGoBack = false, canGoForward = true) }
        address.assertTextContains(first)
        onNodeWithContentDescription("Open externally").performClick()
        assertEquals(listOf(next, first), opened)
    }

    @Test
    fun fragmentFinishKeepsStopUntilTheDocumentCompletesOrTheUserStopsIt() = runDesktopComposeUiTest(width = 640, height = 240) {
        val first = "https://example.test/dashboard"
        val fragment = "$first#activity"
        var state by mutableStateOf(BrowserToolbarState(currentUrl = first, isLoading = true))
        val actions = BrowserToolbarActions(stop = { state = state.withBrowserProgress(45, stopped = true) })
        setContent { BrowserToolbar(first, state, actions) }

        val stop = onNodeWithContentDescription("Stop loading")
        val reload = onNodeWithContentDescription("Refresh")
        runOnIdle {
            state = state.withBrowserHistory(fragment, canGoBack = true, canGoForward = false)
                .withBrowserProgress(45)
        }
        onNodeWithContentDescription("Browser address").assertTextContains(fragment)
        onNodeWithContentDescription("Back").assertIsEnabled()
        stop.assertIsDisplayed()
        reload.assertDoesNotExist()

        runOnIdle { state = state.withBrowserProgress(100) }
        stop.assertDoesNotExist()
        reload.assertIsDisplayed()

        runOnIdle { state = state.copy(isLoading = true) }
        stop.performClick()
        runOnIdle { state = state.withBrowserProgress(65) }
        stop.assertDoesNotExist()
        reload.assertIsDisplayed()
        runOnIdle { state = state.copy(error = "offline").withBrowserProgress(100) }
        onNodeWithText("Load failed: offline").assertIsDisplayed()
    }

    @Test
    fun recompositionAndResizeKeepTheBrowserPaneMounted() = runDesktopComposeUiTest(width = 640, height = 480) {
        var recomposition by mutableIntStateOf(0)
        var width by mutableIntStateOf(640)
        var measuredWidth = 0
        var mounts = 0
        var disposals = 0
        setContent {
            BrowserPaneHarness(
                browserModifier = Modifier.size(width.dp, 480.dp).onSizeChanged { measuredWidth = it.width },
                revision = recomposition,
                onBrowserMounted = { mounts += 1 },
                onBrowserDisposed = { disposals += 1 },
            )
        }
        runOnIdle {
            assertEquals(640, measuredWidth)
            assertEquals(1, mounts)
            assertEquals(0, disposals)
            recomposition += 1
        }
        runOnIdle {
            assertEquals(1, mounts, "recomposition must not replace the browser pane")
            assertEquals(0, disposals)
            width = 420
        }
        runOnIdle {
            assertEquals(420, measuredWidth)
            assertEquals(1, mounts, "resize modifier changes must not replace the browser pane")
            assertEquals(0, disposals)
        }
    }
}

@Composable
private fun BrowserPaneHarness(
    revision: Int,
    browserModifier: Modifier,
    onBrowserMounted: () -> Unit,
    onBrowserDisposed: () -> Unit,
) {
    val slot = ModuleSlot(ShellViews.BROWSER, "https://example.test")
    CompositionLocalProvider(
        LocalUriHandler provides NoopUriHandler,
        LocalBrowserPane provides { _, modifier, _ ->
            BrowserMountProbe(modifier, onBrowserMounted, onBrowserDisposed)
        },
    ) {
        ShellBrowserModule(slot, browserModifier.then(Modifier.layoutId(revision)))
    }
}

@Composable
private fun BrowserMountProbe(modifier: Modifier, onMounted: () -> Unit, onDisposed: () -> Unit) {
    androidx.compose.runtime.DisposableEffect(Unit) {
        onMounted()
        onDispose(onDisposed)
    }
    Box(modifier)
}

private object NoopUriHandler : UriHandler {
    override fun openUri(uri: String) = Unit
}

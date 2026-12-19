@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.browser

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runDesktopComposeUiTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BrowserToolbarTest {
    @Test
    fun redirectsDoNotOverwriteDraftOrRedirectExternalOpenToUnsubmittedText() = runDesktopComposeUiTest(width = 360, height = 200) {
        val state = mutableStateOf(BrowserToolbarState(currentUrl = "https://first.test"))
        val calls = mutableListOf<String>()
        val actions = BrowserToolbarActions(navigate = { calls += "go:$it" }, openExternal = { calls += "open:$it" })
        setContent { BrowserToolbar("https://first.test", state.value, actions) }
        val field = onNodeWithContentDescription("Browser address")
        field.performTextReplacement("https://draft.test")
        runOnIdle { state.value = state.value.copy(currentUrl = "https://redirect.test") }
        field.assertTextContains("https://draft.test")
        onNodeWithContentDescription("Open externally").performClick()
        field.performImeAction()
        assertEquals(listOf("open:https://redirect.test", "go:https://draft.test"), calls)
    }

    @Test
    fun invalidAddressShowsRecoveryWithoutNavigating() = runDesktopComposeUiTest(width = 360, height = 200) {
        val actions = BrowserToolbarActions(navigate = { error("Invalid URL reached the browser") })
        setContent { BrowserToolbar("https://first.test", BrowserToolbarState(), actions) }
        val field = onNodeWithContentDescription("Browser address")
        field.performTextReplacement("javascript:alert(1)")
        field.performImeAction()
        onNodeWithText("Enter an http:// or https:// address.").assertExists()
    }

    @Test
    fun controlsExposeBoundStateAndCallbacks() {
        val calls = mutableListOf<String>()
        val controls = BrowserPaneControls()
        controls.bind(
            BrowserToolbarState(
                currentUrl = "https://example.test/current",
                canGoBack = true,
                canGoForward = true,
                isLoading = true,
                error = "offline",
            ),
            BrowserToolbarActions(
                back = { calls += "back" },
                forward = { calls += "forward" },
                reload = { calls += "reload" },
                stop = { calls += "stop" },
                navigate = { calls += it },
            ),
        )

        assertEquals("https://example.test/current", controls.state.currentUrl)
        assertTrue(controls.state.canGoBack)
        assertTrue(controls.state.canGoForward)
        assertTrue(controls.state.isLoading)
        assertEquals("offline", controls.state.error)

        controls.back()
        controls.forward()
        controls.reload()
        controls.stop()
        controls.navigate("https://next.test/path")
        assertEquals(listOf("back", "forward", "reload", "stop", "https://next.test/path"), calls)
    }

    @Test
    fun navigationRejectsNonHttpSchemes() {
        var navigation: String? = null
        val controls = BrowserPaneControls()
        controls.bind(BrowserToolbarState(), BrowserToolbarActions(navigate = { navigation = it }))

        controls.navigate("file:///tmp/private")
        assertEquals(null, navigation)
        controls.navigate("https://example.test")
        assertEquals("https://example.test", navigation)
        assertFalse(isBrowserUrl("javascript:alert(1)"))
    }
}

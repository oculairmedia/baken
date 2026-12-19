@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.shell.workspace

import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.test.runDesktopComposeUiTest
import ca.oculair.baken.ui.browser.BrowserToolbarActions
import dev.nucleusframework.webview.web.rememberWebViewNavigator
import kotlin.test.Test
import kotlin.test.assertEquals

class BrowserNavigatorActionsTest {
    @Test
    fun navigationCallbacksFollowTheNavigatorNotEachRender() = runDesktopComposeUiTest {
        val frame = mutableIntStateOf(0)
        val bindings = mutableListOf<BrowserToolbarActions>()
        setContent {
            val index = frame.intValue
            key(index / FRAMES_PER_SESSION) {
                val navigator = rememberWebViewNavigator()
                val actions = rememberBrowserActions(navigator)
                SideEffect { if (bindings.size == index) bindings += actions }
            }
        }
        repeat(FRAMES_PER_SESSION * SESSIONS) { index ->
            runOnIdle { frame.intValue = index }
            waitForIdle()
        }
        assertEquals(FRAMES_PER_SESSION * SESSIONS, bindings.size)
        assertEquals(SESSIONS, bindings.distinct().size)
        bindings.chunked(FRAMES_PER_SESSION).forEach { assertEquals(1, it.distinct().size) }
    }

    private companion object {
        const val FRAMES_PER_SESSION = 20
        const val SESSIONS = 3
    }
}

@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.letta.mobile.ui.shell.workspace

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.swipe
import kotlin.test.Test
import kotlin.test.assertEquals

class CompactBrowserCardTest {
    @Test
    fun handleSwipeDismissesWithoutTakingComposerFocus() = runComposeUiTest {
        val visible = mutableStateOf(true)
        val focus = FocusRequester()
        setContent {
            Box {
                BasicTextField("", {}, Modifier.focusRequester(focus).testTag("composer"))
                if (visible.value) CompactBrowserCard { BrowserDismissHandle { visible.value = false } }
            }
        }
        runOnIdle { focus.requestFocus() }
        onNodeWithTag("browser-dismiss-handle").performTouchInput { swipe(center, center.copy(y = centerY + 160f)) }
        onNodeWithTag("browser-dismiss-handle").assertDoesNotExist()
        onNodeWithTag("composer").assertIsFocused()
    }

    @Test
    fun actionsUseNavigatedAddress() = runComposeUiTest {
        val address = BrowserAddress("https://example.com/start")
        val opened = mutableListOf<String>()
        val shared = mutableListOf<String>()
        setContent { CompactBrowserActions(address, { opened += it }, { shared += it }) }
        runOnIdle { address.navigated("https://example.com/dashboard") }
        onNodeWithContentDescription("Open externally").performClick()
        onNodeWithContentDescription("Share link").performClick()
        assertEquals(listOf("https://example.com/dashboard"), opened)
        assertEquals(opened, shared)
    }
}

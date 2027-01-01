@file:OptIn(ExperimentalTestApi::class)

package ca.oculair.baken.ui.chat.surface.composer

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import ca.oculair.baken.data.transport.appserver.AppServerPermissionMode
import ca.oculair.baken.ui.chat.session.ChatComposerUiState
import ca.oculair.baken.ui.chat.session.ChatPermissionModeUiState
import ca.oculair.baken.ui.chat.surface.LocalChatSurfaceImeInsets
import ca.oculair.baken.ui.chat.surface.RecordingChatActions
import ca.oculair.baken.ui.host.LettaHost
import ca.oculair.baken.ui.host.LettaInput
import ca.oculair.baken.ui.host.LocalLettaHost
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BarMenuUiTest {
    private val standard = AppServerPermissionMode.Standard
    private val option = ComposerTestTags.PERMISSION_MODE_OPTION + standard.name
    private val popup = ComposerTestTags.PERMISSION_MODE_POPOVER

    private fun ComposeUiTest.openShield(text: String = "", input: LettaInput = LettaInput.Touch): RecordingChatActions {
        val actions = RecordingChatActions()
        val permission = ChatPermissionModeUiState(selected = AppServerPermissionMode.Unrestricted)
        val composer = ChatComposerUiState(text = text, canSend = true, permissionMode = permission)
        val keyboard = mutableStateOf(0.dp)
        lateinit var focus: FocusManager
        setContent {
            focus = LocalFocusManager.current
            CompositionLocalProvider(
                LocalLettaHost provides LettaHost(input = input),
                LocalChatSurfaceImeInsets provides WindowInsets(bottom = keyboard.value),
            ) {
                MaterialTheme { ChatComposerPanel(ComposerInputs(composer = composer, actions = actions, inChat = true)) }
            }
        }
        onNodeWithTag(ComposerTestTags.INPUT).performClick()
        if (input == LettaInput.Touch) runOnIdle { keyboard.value = 300.dp }
        waitForIdle()
        onNodeWithTag(ComposerTestTags.PERMISSION_MODE_LINE).performClick()
        runOnIdle {
            keyboard.value = 0.dp
            if (input == LettaInput.Pointer) focus.clearFocus()
        }
        waitForIdle()
        return actions
    }

    @Test fun emptyTouchPick() = runComposeUiTest {
        val actions = openShield()
        onNodeWithTag(ComposerTestTags.CONTROLS).assertExists()
        onNodeWithTag(popup).assertExists()
        onNodeWithTag(option).performClick()
        onNodeWithTag(popup).assertDoesNotExist()
        onNodeWithTag(ComposerTestTags.CONTROLS).assertDoesNotExist()
        assertEquals(listOf(standard), actions.permissionModes)
    }

    @Test fun draftPick() = runComposeUiTest {
        val actions = openShield("draft")
        onNodeWithTag(option).performClick()
        assertEquals(listOf(standard), actions.permissionModes)
        onNodeWithTag(popup).assertDoesNotExist()
        onNodeWithTag(ComposerTestTags.CONTROLS).assertExists()
    }

    @Test fun outsideTap() = runComposeUiTest {
        val actions = openShield()
        onNodeWithTag(popup).assertExists()
        onNodeWithTag(ComposerTestTags.INPUT).performTouchInput { click() }
        onNodeWithTag(popup).assertDoesNotExist()
        assertTrue(actions.permissionModes.isEmpty())
        onNodeWithTag(ComposerTestTags.CONTROLS).assertDoesNotExist()
    }

    @Test fun pointerPick() = runComposeUiTest {
        val actions = openShield(input = LettaInput.Pointer)
        onNodeWithTag(ComposerTestTags.CONTROLS).assertExists()
        onNodeWithTag(option).performClick()
        assertEquals(listOf(standard), actions.permissionModes)
        onNodeWithTag(popup).assertDoesNotExist()
        onNodeWithTag(ComposerTestTags.CONTROLS).assertDoesNotExist()
    }
}

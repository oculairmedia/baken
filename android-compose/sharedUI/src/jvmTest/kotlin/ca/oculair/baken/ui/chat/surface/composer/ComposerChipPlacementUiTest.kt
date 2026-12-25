@file:OptIn(ExperimentalTestApi::class)

package ca.oculair.baken.ui.chat.surface.composer

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import ca.oculair.baken.data.context.ContextWindowUsage
import ca.oculair.baken.data.context.ContextWindowUsageState
import ca.oculair.baken.data.transport.appserver.AppServerPermissionMode
import ca.oculair.baken.ui.chat.session.ChatComposerUiState
import ca.oculair.baken.ui.chat.session.ChatModelUiState
import ca.oculair.baken.ui.chat.session.ChatPermissionModeUiState
import ca.oculair.baken.ui.chat.surface.ChatSurfacePlatform
import ca.oculair.baken.ui.chat.surface.RecordingChatActions
import kotlin.test.Test
import kotlin.test.assertTrue
import ca.oculair.baken.ui.host.LettaInput
import ca.oculair.baken.ui.host.LettaHost
import ca.oculair.baken.ui.host.LocalLettaHost

/**
 * Where the permission mode and the context chip sit: the mode is a quiet line under the pointer
 * card, never in the control row (the Touch bar offers it in its "+" sheet instead); the context
 * chip ends the line under the card where the platform shows the keyboard hint, and stays in the
 * control row otherwise.
 */
class ComposerChipPlacementUiTest {
    private val composer = ChatComposerUiState(
        text = "",
        model = ChatModelUiState(currentHandle = null, currentLabel = "Model"),
        permissionMode = ChatPermissionModeUiState(selected = AppServerPermissionMode.Unrestricted),
        contextUsage = ContextWindowUsageState(usage = ContextWindowUsage.total(usedTokens = 36_000, windowTokens = 100_000)),
    )

    private fun ComposeUiTest.showPanel(
        width: Dp = 800.dp,
        keyboardHints: Boolean = true,
        style: LettaInput = LettaInput.Pointer,
        composer: ChatComposerUiState = this@ComposerChipPlacementUiTest.composer,
    ) = setContent {
        MaterialTheme {
            CompositionLocalProvider(LocalLettaHost provides LettaHost(input = style)) {
                Box(Modifier.width(width)) {
                    ChatComposerPanel(
                        ComposerInputs(
                            composer = composer,
                            actions = RecordingChatActions(),
                            platform = ChatSurfacePlatform(showKeyboardHints = keyboardHints),
                        ),
                    )
                }
            }
        }
    }

    private fun chipIn(chip: String, container: String): SemanticsMatcher =
        hasTestTag(chip) and hasAnyAncestor(hasTestTag(container))

    private fun ComposeUiTest.count(matcher: SemanticsMatcher): Int = onAllNodes(matcher).fetchSemanticsNodes().size

    private fun ComposeUiTest.waitUntilExactlyOneExists(matcher: SemanticsMatcher) =
        waitUntil(timeoutMillis = WAIT_MILLIS) { count(matcher) == 1 }

    private fun ComposeUiTest.waitUntilDoesNotExist(matcher: SemanticsMatcher) =
        waitUntil(timeoutMillis = WAIT_MILLIS) { count(matcher) == 0 }

    private companion object {
        const val WAIT_MILLIS = 5_000L
    }

    @Test
    fun warningAttachesOnlyAtHighUsage() = runComposeUiTest {
        val usage = ContextWindowUsageState(usage = ContextWindowUsage.total(usedTokens = 95_000, windowTokens = 100_000))
        showPanel(composer = composer.copy(contextUsage = usage))
        waitUntilExactlyOneExists(hasTestTag(ComposerTestTags.CONTEXT_WARNING))
    }

    @Test
    fun compactModeOpensThePicker() = runComposeUiTest {
        showPanel(composer = composer.copy(text = "draft"))
        onNodeWithTag(ComposerTestTags.PERMISSION_MODE_LINE).performClick()
        waitUntilExactlyOneExists(hasTestTag(ComposerTestTags.PERMISSION_MODE_POPOVER))
    }

    @Test
    fun ordinaryUsageNeedsNoWarning() = runComposeUiTest {
        showPanel()
        waitUntilExactlyOneExists(hasTestTag(ComposerTestTags.CARD))
        onNodeWithTag(ComposerTestTags.CONTEXT_WARNING).assertDoesNotExist()
    }

    @Test
    fun theModeNoteStaysAboveTheCard() = runComposeUiTest {
        val locked = composer.permissionMode!!.copy(unavailableReason = "Not supported over Iroh yet")
        showPanel(composer = composer.copy(permissionMode = locked))

        waitUntilExactlyOneExists(hasTestTag(ComposerTestTags.PERMISSION_MODE_NOTE))
        waitUntilDoesNotExist(chipIn(ComposerTestTags.PERMISSION_MODE_NOTE, ComposerTestTags.CARD))
        val note = onNodeWithTag(ComposerTestTags.PERMISSION_MODE_NOTE).getUnclippedBoundsInRoot()
        val card = onNodeWithTag(ComposerTestTags.CARD).getUnclippedBoundsInRoot()
        assertTrue(note.bottom <= card.top, "note $note is not above the card $card")
    }

    @Test
    fun modeStaysInTheCardWithoutHints() = runComposeUiTest {
        showPanel(keyboardHints = false, composer = composer.copy(text = "draft"))
        waitUntilExactlyOneExists(chipIn(ComposerTestTags.PERMISSION_MODE_LINE, ComposerTestTags.CARD))
    }

    @Test
    fun withNeitherHintsNorAModeThereIsNoLineUnderTheCard() = runComposeUiTest {
        showPanel(keyboardHints = false, composer = composer.copy(permissionMode = null))

        waitUntilExactlyOneExists(hasTestTag(ComposerTestTags.CARD))
        waitUntilDoesNotExist(hasTestTag("composer-hint-footer"))
    }

    @Test
    fun narrowCardKeepsTheControlsInside() = runComposeUiTest {
        showPanel(width = 360.dp, keyboardHints = false, composer = composer.copy(text = "draft", canSend = true))
        val card = onNodeWithTag(ComposerTestTags.CARD).getUnclippedBoundsInRoot()
        for (tag in listOf(ComposerTestTags.TOUCH_PLUS, ComposerTestTags.PERMISSION_MODE_LINE, ComposerTestTags.SEND)) {
            val bounds = onNodeWithTag(tag).getUnclippedBoundsInRoot()
            assertTrue(bounds.left >= card.left && bounds.right <= card.right, "$tag $bounds overflows the card $card")
        }
    }

    /** The Touch bar carries no mode line: its "+" sheet offers the mode (TouchComposerBarUiTest). */
    @Test
    fun theTouchBarHasNoModeLineOrChip() = runComposeUiTest {
        showPanel(width = 360.dp, keyboardHints = false, style = LettaInput.Touch)

        waitUntilExactlyOneExists(hasTestTag(ComposerTestTags.TOUCH_BAR))
        waitUntilDoesNotExist(hasTestTag(ComposerTestTags.PERMISSION_MODE_LINE))
        waitUntilDoesNotExist(hasTestTag("composer-hint-footer"))
    }
}

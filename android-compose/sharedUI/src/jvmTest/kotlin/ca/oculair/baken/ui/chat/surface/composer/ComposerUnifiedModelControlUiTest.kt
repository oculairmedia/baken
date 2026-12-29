@file:OptIn(ExperimentalTestApi::class)

package ca.oculair.baken.ui.chat.surface.composer

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import ca.oculair.baken.data.repository.modelcontrol.ReasoningEffortChoice
import ca.oculair.baken.data.transport.appserver.AppServerPermissionMode
import ca.oculair.baken.ui.chat.session.ChatComposerUiState
import ca.oculair.baken.ui.chat.session.ChatModelOption
import ca.oculair.baken.ui.chat.session.ChatModelUiState
import ca.oculair.baken.ui.chat.session.ChatPermissionModeUiState
import ca.oculair.baken.ui.chat.session.ChatSurfaceHost
import ca.oculair.baken.ui.chat.surface.ChatSurfacePlatform
import ca.oculair.baken.ui.chat.surface.RecordingChatActions
import ca.oculair.baken.ui.host.LettaHost
import ca.oculair.baken.ui.host.LettaInput
import ca.oculair.baken.ui.host.ProvideLettaHost
import ca.oculair.baken.ui.modelcontrol.ModelPickerEffortTags
import ca.oculair.baken.ui.modelcontrol.ModelPickerTags
import ca.oculair.baken.ui.modelcontrol.RecordedPicks
import ca.oculair.baken.ui.modelcontrol.pickerModel
import ca.oculair.baken.ui.modelcontrol.testModelPicker
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.theme.TouchComposerDimens
import kotlinx.collections.immutable.persistentListOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The prompt bar's one model control (model and effort in one picker) and the permission mode (a
 * line under the pointer card, a row of the Touch bar's "+" sheet), at the phone (360), tablet
 * (700, 760) and desktop (1200) widths, for the pointer card and the Touch bar.
 */
class ComposerUnifiedModelControlUiTest {
    private val withEfforts = ChatModelOption(
        handle = "openai/a",
        label = "Model A",
        provider = "OpenAI",
        reasoningEfforts = persistentListOf("high", "low"),
    )
    private val withoutEfforts = ChatModelOption(handle = "anthropic/b", label = "Model B", provider = "Anthropic")

    private fun composer(current: ChatModelOption = withEfforts, effort: String? = "high") = ChatComposerUiState(
        text = "ready",
        canSend = true,
        model = ChatModelUiState(
            currentHandle = current.handle,
            currentLabel = current.label,
            currentEffort = effort,
            options = persistentListOf(withEfforts, withoutEfforts),
        ),
        permissionMode = ChatPermissionModeUiState(selected = AppServerPermissionMode.AcceptEdits),
    )

    /** One composer at [width] under [input], in a window wide and tall enough for the picker. */
    private class Scene(val width: Dp, val input: LettaInput, val composer: ChatComposerUiState) {
        val actions = RecordingChatActions()
        val picks = RecordedPicks()
        val picker = testModelPicker(
            models = listOf(pickerModel("openai/a", "Model A"), pickerModel("anthropic/b", "Model B")),
            picks = picks,
        )
    }

    private fun scene(
        width: Dp,
        input: LettaInput,
        composer: ChatComposerUiState = composer(),
        check: ComposeUiTest.(Scene) -> Unit,
    ) {
        val scene = Scene(width, input, composer)
        runDesktopComposeUiTest(width = WINDOW_WIDTH, height = WINDOW_HEIGHT) {
            setContent {
                MaterialTheme {
                    ProvideLettaHost(if (input == LettaInput.Pointer) LettaHost.Pointer else LettaHost(input = input)) {
                        Box(Modifier.width(width)) {
                            ChatComposerPanel(
                                ComposerInputs(
                                    composer = scene.composer,
                                    actions = scene.actions,
                                    host = ChatSurfaceHost(modelPicker = scene.picker),
                                    platform = ChatSurfacePlatform(showKeyboardHints = input == LettaInput.Pointer),
                                ),
                            )
                        }
                    }
                }
            }
            waitForIdle()
            check(scene)
        }
    }

    private fun ComposeUiTest.count(tag: String): Int = onAllNodesWithTag(tag).fetchSemanticsNodes().size

    @Test
    fun pointerUsesHostPickerWithoutInlineChips() = WIDTHS.forEach { width ->
        scene(width, LettaInput.Pointer) { scene ->
            assertEquals(0, count("composer-model"))
            assertEquals(0, count(OLD_EFFORT_CHIP))
            runOnIdle { scene.picker.open() }
            onNodeWithTag(ModelPickerEffortTags.GROUP).assertExists()
        }
    }

    @Test
    fun theTouchBarHasNoModelOrEffortControlAndOffersTheModeInItsPlusSheet() = WIDTHS.forEach { width ->
        scene(width, LettaInput.Touch) { scene ->
            assertEquals(0, count("composer-model"), "model controls in the Touch bar at $width")
            assertEquals(0, count(OLD_EFFORT_CHIP), "a separate effort control at $width")
            assertEquals(1, count(ComposerTestTags.PERMISSION_MODE_LINE), "one compact mode control at $width")
            // The bar is main's: full width, the same height, the row untouched.
            val bar = onNodeWithTag(ComposerTestTags.TOUCH_BAR).getUnclippedBoundsInRoot()
            assertEquals(0.dp, bar.left, "bar start at $width")
            assertEquals(width, bar.right - bar.left, "bar width at $width")
            val controls = onNodeWithTag(ComposerTestTags.TOUCH_PLUS).getUnclippedBoundsInRoot()
            assertTrue(controls.bottom <= bar.bottom, "expanded controls fit at $width")
            val input = onNodeWithTag(ComposerTestTags.INPUT).getUnclippedBoundsInRoot()
            assertTrue(input.right - input.left >= width - TOUCH_ROW_CHROME, "field $input narrowed at $width")

            onNodeWithContentDescription("Add to message").performClick()
            onNodeWithText("Permission mode: Accept edits").performClick()
            onNodeWithTag(ComposerTestTags.PERMISSION_MODE_OPTION + AppServerPermissionMode.Strict.name).performClick()
            runOnIdle { assertEquals(listOf(AppServerPermissionMode.Strict), scene.actions.permissionModes, "mode pick at $width") }
        }
    }

    @Test
    fun choosingAModelAndAnEffortSendsWhatTheTwoControlsSent() = WIDTHS.forEach { width ->
        scene(width, LettaInput.Pointer) { scene ->
            runOnIdle { scene.picker.open() }
            onNodeWithTag(ModelPickerTags.ROW_PREFIX + "anthropic/b").performClick()
            runOnIdle {
                assertEquals(listOf("anthropic/b"), scene.picks.models, "model pick at $width")
                assertFalse(scene.picker.pickerOpen)
            }

            runOnIdle { scene.picker.open() }
            onNodeWithTag(ModelPickerEffortTags.GROUP).assertExists()
            val group = onNodeWithTag(ModelPickerEffortTags.GROUP).fetchSemanticsNode().config
            assertEquals(listOf("Effort for Model A"), group.getOrNull(SemanticsProperties.ContentDescription))
            assertEquals(true, choice("high").config.getOrNull(SemanticsProperties.Selected), "current effort at $width")
            onNodeWithTag(ModelPickerEffortTags.CHOICE_PREFIX + ModelPickerEffortTags.DEFAULT_CHOICE).performClick()
            runOnIdle { assertFalse(scene.picker.pickerOpen, "an effort pick closes the picker at $width") }

            runOnIdle { scene.picker.open() }
            onNodeWithTag(ModelPickerEffortTags.CHOICE_PREFIX + "low").performClick()
            val expected = listOf(
                "openai/a" to ReasoningEffortChoice.ProviderDefault,
                "openai/a" to ReasoningEffortChoice.Named("low"),
            )
            runOnIdle { assertEquals(expected, scene.actions.models, "effort picks at $width") }
        }
    }

    private fun ComposeUiTest.choice(effort: String) =
        onNodeWithTag(ModelPickerEffortTags.CHOICE_PREFIX + effort).fetchSemanticsNode()

    @Test
    fun theEffortChoicesFollowTheLadderWithDefaultFirst() = scene(360.dp, LettaInput.Pointer) { scene ->
        runOnIdle { scene.picker.open() }
        val order = listOf(ModelPickerEffortTags.DEFAULT_CHOICE, "low", "high")
            .map { onNodeWithTag(ModelPickerEffortTags.CHOICE_PREFIX + it).getUnclippedBoundsInRoot() }
        order.zipWithNext().forEach { (before, after) ->
            assertTrue(after.left > before.left || after.top > before.top, "choice $after is not after $before")
        }
    }

    @Test
    fun aModelWithoutEffortLevelsSaysSoInsteadOfOfferingChoices() = WIDTHS.forEach { width ->
        scene(width, LettaInput.Pointer, composer(current = withoutEfforts, effort = null)) { scene ->
            runOnIdle { scene.picker.open() }
            onNodeWithTag(ModelPickerEffortTags.UNAVAILABLE).assertTextContains("Model B has no effort levels")
            assertEquals(0, count(ModelPickerEffortTags.GROUP), "effort choices for a model without them at $width")
        }
    }

    @Test
    fun theCompactModeSitsInTheCardOpensThePickerAndLeavesTheFieldAndSendTheirRoom() = WIDTHS.forEach { width ->
        scene(width, LettaInput.Pointer) { scene ->
            val card = onNodeWithTag(ComposerTestTags.CARD).getUnclippedBoundsInRoot()
            val mode = onNodeWithTag(ComposerTestTags.PERMISSION_MODE_LINE).getUnclippedBoundsInRoot()
            assertTrue(mode.top >= card.top && mode.bottom <= card.bottom, "mode line $mode is not inside the card $card at $width")
            assertTrue(mode.left >= card.left && mode.right <= card.right, "mode line $mode overflows $card at $width")
            assertTrue(mode.bottom - mode.top == TouchComposerDimens.attachButton, "mode line $mode is more than one line at $width")
            val controls = onAllNodesWithTag(ComposerTestTags.PERMISSION_MODE_LINE).fetchSemanticsNodes()
            assertEquals(1, controls.size)
            val inCard = hasTestTag(ComposerTestTags.PERMISSION_MODE_LINE) and hasAnyAncestor(hasTestTag(ComposerTestTags.CARD))
            assertEquals(1, onAllNodes(inCard).fetchSemanticsNodes().size, "mode control inside the card at $width")

            val input = onNodeWithTag(ComposerTestTags.INPUT).getUnclippedBoundsInRoot()
            val send = onNodeWithTag(ComposerTestTags.SEND).getUnclippedBoundsInRoot()
            val before = card.right - card.left - FIELD_RESERVE_BEFORE - ROUNDING
            assertTrue(input.right - input.left >= before, "field $input narrowed in $card at $width")
            assertTrue(input.bottom <= send.top, "field $input runs under Send $send at $width")
            assertTrue(send.left >= card.left && send.right <= card.right, "Send $send overflows $card at $width")
            assertTrue(send.right - send.left >= LettaDimens.Control.actionButton, "Send $send shrank at $width")

            onNodeWithTag(ComposerTestTags.PERMISSION_MODE_LINE).performClick()
            onNodeWithTag(ComposerTestTags.PERMISSION_MODE_OPTION + AppServerPermissionMode.Strict.name).performClick()
            runOnIdle { assertEquals(listOf(AppServerPermissionMode.Strict), scene.actions.permissionModes, "mode pick at $width") }
        }
    }

    @Test
    fun aLongModeKeepsTheCompactButtonAndFullAccessibleLabel() {
        val long = composer().copy(
            permissionMode = ChatPermissionModeUiState(
                selected = AppServerPermissionMode.Standard,
                unconfirmed = AppServerPermissionMode.AcceptEdits,
            ),
        )
        scene(360.dp, LettaInput.Pointer, long) {
            val mode = onNodeWithTag(ComposerTestTags.PERMISSION_MODE_LINE).getUnclippedBoundsInRoot()
            assertEquals(TouchComposerDimens.attachButton, mode.bottom - mode.top)
            val semantics = onNodeWithTag(ComposerTestTags.PERMISSION_MODE_LINE).fetchSemanticsNode().config
            assertEquals("Accept edits (unconfirmed)", semantics.getOrNull(SemanticsProperties.StateDescription))
        }
    }

    private companion object {
        val WIDTHS = listOf(360.dp, 700.dp, 760.dp, 1200.dp)
        const val WINDOW_WIDTH = 1300
        const val WINDOW_HEIGHT = 900

        /** The removed effort control's tag: nothing may carry it now. */
        const val OLD_EFFORT_CHIP = "composer-effort"

        /**
         * What the card's field gave up before the model and effort controls merged: the card's
         * 12 dp insets on each side and the 42 dp it kept clear of Send. The field may only get wider.
         */
        val FIELD_RESERVE_BEFORE = 66.dp
        val ROUNDING = 0.5.dp

        /** The Touch bar's height on main (its rendered height before this change): the bar is unchanged. */

        /** The Touch row's chrome around its field: the bar's insets, the "+" and Send targets, gaps and field padding. */
        val TOUCH_ROW_CHROME = 160.dp
    }
}

@file:OptIn(ExperimentalTestApi::class)

package ca.oculair.baken.ui.chat.surface.composer

import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.graphics.toPixelMap
import ca.oculair.baken.ui.chat.surface.LocalChatSurfaceImeInsets
import androidx.compose.runtime.mutableStateOf
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import ca.oculair.baken.data.transport.appserver.AppServerPermissionMode
import ca.oculair.baken.ui.chat.session.ChatComposerCommand
import ca.oculair.baken.ui.chat.session.ChatComposerUiState
import ca.oculair.baken.ui.chat.session.ChatPermissionModeUiState
import ca.oculair.baken.ui.chat.session.ChatSurfaceHost
import ca.oculair.baken.ui.chat.session.ChatSurfaceMode
import ca.oculair.baken.ui.chat.surface.RecordingChatActions
import kotlinx.collections.immutable.persistentListOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import ca.oculair.baken.ui.host.LettaInput
import ca.oculair.baken.ui.host.LettaHost
import ca.oculair.baken.ui.host.LocalLettaHost

/** Far enough from an edge to be past any line drawn on it. */
private const val INSIDE_PX = 6

/** letta-mobile-bglj6.1.9 / bglj6.1.23: the Touch composer bar's parity with the legacy composer. */
class TouchComposerBarUiTest {
    @Composable
    private fun TouchPanel(inputs: ComposerInputs) {
        MaterialTheme {
            CompositionLocalProvider(LocalLettaHost provides LettaHost(input = LettaInput.Touch)) {
                ChatComposerPanel(inputs)
            }
        }
    }

    private fun ready(text: String = "ready") = ChatComposerUiState(text = text, canSend = true)

    /** The chat page's bar holding [text], tapped open over a message list the test can drag. */
    private fun androidx.compose.ui.test.ComposeUiTest.openChatBar(text: String): MutableInteractionSource {
        val timeline = MutableInteractionSource()
        setContent {
            CompositionLocalProvider(LocalComposerFocusHandoff provides ComposerFocusHandoff(timeline)) {
                TouchPanel(ComposerInputs(composer = ready(text), actions = RecordingChatActions(), inChat = true))
            }
        }
        onNodeWithTag(ComposerTestTags.INPUT).performClick()
        onNodeWithTag(ComposerTestTags.INPUT).assertIsFocused()
        onNodeWithTag(ComposerTestTags.CONTROLS).assertExists()
        return timeline
    }

    @Test
    fun draggingTheMessagesRestsAnEmptyBar() = runComposeUiTest {
        val timeline = openChatBar("")
        runOnIdle { assertTrue(timeline.tryEmit(DragInteraction.Start())) }
        waitForIdle()
        onNodeWithTag(ComposerTestTags.INPUT).assertIsNotFocused()
        onNodeWithTag(ComposerTestTags.CONTROLS).assertDoesNotExist()
    }

    /** The wheel rests the bar but not the prompt: the next key still lands in it. */
    @Test
    fun theWheelRestsAnEmptyBarAndKeepsTheFocus() = runComposeUiTest {
        val handoff = ComposerFocusHandoff(MutableInteractionSource())
        setContent {
            CompositionLocalProvider(LocalComposerFocusHandoff provides handoff) {
                TouchPanel(ComposerInputs(composer = ready(""), actions = RecordingChatActions(), inChat = true))
            }
        }
        onNodeWithTag(ComposerTestTags.INPUT).performClick()
        onNodeWithTag(ComposerTestTags.CONTROLS).assertExists()
        runOnIdle { assertTrue(handoff.readerScrolls.tryEmit(Unit)) }
        waitForIdle()
        onNodeWithTag(ComposerTestTags.CONTROLS).assertDoesNotExist()
        onNodeWithTag(ComposerTestTags.INPUT).assertIsFocused()
        onNodeWithTag(ComposerTestTags.INPUT).performClick()
        waitForIdle()
        onNodeWithTag(ComposerTestTags.CONTROLS).assertExists()
    }

    /** Another conversation brings another message list; the bar keeps its focus and follows the new list. */
    @Test
    fun anotherListKeepsTheFocusAndRestsTheBarToo() = runComposeUiTest {
        val handoff = ComposerFocusHandoff(MutableInteractionSource())
        val next = MutableInteractionSource()
        setContent {
            CompositionLocalProvider(LocalComposerFocusHandoff provides handoff) {
                TouchPanel(ComposerInputs(composer = ready(""), actions = RecordingChatActions(), inChat = true))
            }
        }
        onNodeWithTag(ComposerTestTags.INPUT).performClick()
        runOnIdle { handoff.timeline = next }
        waitForIdle()
        onNodeWithTag(ComposerTestTags.INPUT).assertIsFocused()
        assertTrue(handoff.focused, "the shortcuts still see a focused prompt")
        runOnIdle { assertTrue(next.tryEmit(DragInteraction.Start())) }
        waitForIdle()
        onNodeWithTag(ComposerTestTags.INPUT).assertIsNotFocused()
    }

    @Test
    fun draggingTheMessagesLeavesATypedDraftOpen() = runComposeUiTest {
        val timeline = openChatBar("a draft")
        runOnIdle { assertTrue(timeline.tryEmit(DragInteraction.Start())) }
        waitForIdle()
        onNodeWithTag(ComposerTestTags.INPUT).assertIsFocused()
        onNodeWithTag(ComposerTestTags.CONTROLS).assertExists()
    }

    /** Opens the bar holding [text] with the keyboard up, then closes the keyboard. */
    private fun androidx.compose.ui.test.ComposeUiTest.closeTheKeyboardOver(text: String) {
        val keyboard = mutableStateOf(0.dp)
        setContent {
            CompositionLocalProvider(LocalChatSurfaceImeInsets provides WindowInsets(0.dp, 0.dp, 0.dp, keyboard.value)) {
                TouchPanel(ComposerInputs(composer = ready(text), actions = RecordingChatActions(), inChat = true))
            }
        }
        onNodeWithTag(ComposerTestTags.INPUT).performClick()
        waitForIdle()
        onNodeWithTag(ComposerTestTags.INPUT).assertIsFocused()
        for (height in listOf(120.dp, 300.dp, 260.dp)) {
            runOnIdle { keyboard.value = height }
            waitForIdle()
            onNodeWithTag(ComposerTestTags.INPUT).assertIsFocused()
        }
        runOnIdle { keyboard.value = 0.dp }
        waitForIdle()
    }

    @Test
    fun closingTheKeyboardRestsAnEmptyBar() = runComposeUiTest {
        closeTheKeyboardOver("")
        onNodeWithTag(ComposerTestTags.INPUT).assertIsNotFocused()
        onNodeWithTag(ComposerTestTags.CONTROLS).assertDoesNotExist()
    }

    @Test
    fun closingTheKeyboardLeavesATypedDraftOpen() = runComposeUiTest {
        closeTheKeyboardOver("a draft")
        onNodeWithTag(ComposerTestTags.INPUT).assertIsFocused()
        onNodeWithTag(ComposerTestTags.CONTROLS).assertExists()
    }

    /** On touch a highlight is a line along the top edge; the sides and the foot show the bar's own fill. */
    private fun assertOnlyTheTopEdgeIsLit(mode: ChatSurfaceMode, input: String) = runComposeUiTest {
        setContent { TouchPanel(ComposerInputs(composer = ready(""), actions = RecordingChatActions(), inChat = true, mode = mode)) }
        onNodeWithTag(input).performClick()
        waitForIdle()
        onNodeWithTag(input).assertIsFocused()
        val pixels = onNodeWithTag(ComposerTestTags.TOUCH_BAR).captureToImage().toPixelMap()
        val middle = pixels.height / 2
        val inside = INSIDE_PX
        assertEquals(pixels[inside, middle], pixels[0, middle], "left edge in $mode")
        assertEquals(pixels[pixels.width - 1 - inside, middle], pixels[pixels.width - 1, middle], "right edge in $mode")
        val center = pixels.width / 2
        assertEquals(pixels[center, pixels.height - 1 - inside], pixels[center, pixels.height - 1], "foot in $mode")
        assertTrue(pixels[center, 0] != pixels[center, inside], "the top edge is lit in $mode")
    }

    @Test
    fun aFocusedBarInTheFullChatLightsOnlyItsTopEdge() =
        assertOnlyTheTopEdgeIsLit(ChatSurfaceMode.FullScreen, ComposerTestTags.INPUT)

    @Test
    fun aFocusedBarInTheCanvasCardLightsOnlyItsTopEdge() =
        assertOnlyTheTopEdgeIsLit(ChatSurfaceMode.Docked, ComposerTestTags.DOCKED_INPUT)

    @Test
    fun theRestingChatBarHasRoomAroundItsControls() = runComposeUiTest {
        val inputs = ComposerInputs(composer = ready(""), actions = RecordingChatActions(), inChat = true)
        setContent { TouchPanel(inputs) }
        onNodeWithTag(ComposerTestTags.TOUCH_BAR).assertHeightIsEqualTo(72.dp)
    }

    @Test
    fun plusAnnouncesAttachImageWhenThatIsAllItDoes() = runComposeUiTest {
        setContent { TouchPanel(ComposerInputs(composer = ready(), actions = RecordingChatActions())) }
        onNodeWithContentDescription("Attach image").assertExists()
        assertEquals(0, onAllNodesWithContentDescriptionCount("Add to message"))
    }

    @Test
    fun plusAnnouncesTheSheetWhenItOffersMoreThanOneThing() = runComposeUiTest {
        setContent {
            TouchPanel(
                ComposerInputs(
                    composer = ready(),
                    actions = RecordingChatActions(),
                    host = ChatSurfaceHost(openCanvas = {}),
                ),
            )
        }
        onNodeWithContentDescription("Add to message").assertExists()
    }

    /** The permission mode is a row of the "+" sheet, not a chip floating above the bar. */
    @Test
    fun thePlusSheetOffersThePermissionModeAndItsPicker() = runComposeUiTest {
        val actions = RecordingChatActions()
        val mode = ChatPermissionModeUiState(selected = AppServerPermissionMode.Unrestricted)
        setContent { TouchPanel(ComposerInputs(composer = ready().copy(permissionMode = mode), actions = actions)) }

        // With a draft the unified controls show the mode as well as the sheet.
        onNodeWithTag(ComposerTestTags.PERMISSION_MODE_LINE).assertExists()
        onNodeWithContentDescription("Add to message").performClick()
        val row = hasTestTag(ComposerTestTags.TOUCH_SHEET_ROW) and hasAnyDescendant(hasText("Permission mode: Approve all"))
        // The row shares the under-card line's entry: the same state for screen readers.
        assertEquals("Approve all", onNode(row).fetchSemanticsNode().config.getOrNull(SemanticsProperties.StateDescription))
        onNodeWithText("Permission mode: Approve all").performClick()
        onNodeWithTag(ComposerTestTags.PERMISSION_MODE_POPOVER).assertExists()
        onNodeWithTag(ComposerTestTags.PERMISSION_MODE_OPTION + AppServerPermissionMode.Standard.name).performClick()

        runOnIdle { assertEquals(listOf(AppServerPermissionMode.Standard), actions.permissionModes) }
        onNodeWithTag(ComposerTestTags.PERMISSION_MODE_POPOVER).assertDoesNotExist()
    }

    @Test
    fun aLockedModeStaysInTheSheetGreyedWithItsReasonAboveTheBar() = runComposeUiTest {
        val locked = ChatPermissionModeUiState(
            selected = AppServerPermissionMode.Standard,
            unavailableReason = "Not supported over Iroh yet",
        )
        setContent { TouchPanel(ComposerInputs(composer = ready().copy(permissionMode = locked), actions = RecordingChatActions())) }

        onNodeWithText("Not supported over Iroh yet").assertExists()
        onNodeWithContentDescription("Add to message").performClick()
        onNodeWithText("Permission mode: Ask for approval").assertExists()
        onNode(hasTestTag(ComposerTestTags.TOUCH_SHEET_ROW) and hasAnyDescendant(hasText("Permission mode: Ask for approval")))
            .assertIsNotEnabled()
    }

    @Test
    fun theCanvasDockLeavesThePermissionModeOutOfThePlus() = runComposeUiTest {
        val mode = ChatPermissionModeUiState(selected = AppServerPermissionMode.Unrestricted)
        setContent {
            TouchPanel(
                ComposerInputs(
                    composer = ready().copy(permissionMode = mode),
                    actions = RecordingChatActions(),
                    mode = ChatSurfaceMode.Docked,
                ),
            )
        }
        // With the mode left out the "+" is attach-only again, and nothing sits under the bar.
        onNodeWithContentDescription("Attach image").assertExists()
        onNodeWithTag(ComposerTestTags.PERMISSION_MODE_LINE).assertDoesNotExist()
    }

    @Test
    fun theFieldIsGreyedWhileTheOwnerTakesNoInput() = runComposeUiTest {
        setContent {
            val composer = ready(text = "").copy(canSend = false, acceptsInput = false)
            TouchPanel(ComposerInputs(composer = composer, actions = RecordingChatActions()))
        }
        onNodeWithTag(ComposerTestTags.INPUT).assertIsNotEnabled()
    }

    @Test
    fun theFieldTakesInputByDefault() = runComposeUiTest {
        setContent { TouchPanel(ComposerInputs(composer = ready(text = ""), actions = RecordingChatActions())) }
        onNodeWithTag(ComposerTestTags.INPUT).assertIsEnabled()
    }

    @Test
    fun slashSuggestionsAreAChipStripThatRunsAndUninstalls() = runComposeUiTest {
        val action = ChatComposerCommand(id = "new", label = "/new", description = "Start a new conversation")
        val skill = ChatComposerCommand(id = "/review", label = "/review", fillsComposer = true, removable = true)
        val actions = RecordingChatActions()
        setContent {
            TouchPanel(ComposerInputs(composer = ready("/").copy(commands = persistentListOf(action, skill)), actions = actions))
        }
        // Chips, not the pointer card's rows: no description text and no overflow buttons.
        onNodeWithTag(ComposerTestTags.COMMAND_SUGGESTIONS).assertExists()
        assertEquals(0, onAllNodesWithContentDescriptionCount("More options for /review"))
        onNodeWithText("Start a new conversation").assertDoesNotExist()

        onNodeWithTag(ComposerTestTags.COMMAND_ROW + "/review").performTouchInput { longClick() }
        onNodeWithText("Uninstall /review").performClick()
        runOnIdle { assertEquals(listOf(skill), actions.uninstalled) }

        onNodeWithTag(ComposerTestTags.COMMAND_ROW + "new").performClick()
        runOnIdle { assertTrue(actions.commandsRun.contains(action)) }
    }

    @Test
    fun dockedReaderDragRespectsDraft() {
        for (draft in listOf("", "draft")) runComposeUiTest {
            val timeline = MutableInteractionSource()
            val handoff = ComposerFocusHandoff().apply { cardTimeline = timeline }
            setContent {
                CompositionLocalProvider(LocalComposerFocusHandoff provides handoff) {
                    TouchPanel(ComposerInputs(ready(draft), RecordingChatActions(), mode = ChatSurfaceMode.Docked))
                }
            }
            val field = onNodeWithTag(ComposerTestTags.DOCKED_INPUT)
            field.performClick().assertIsFocused()
            runOnIdle { assertTrue(timeline.tryEmit(DragInteraction.Start())) }
            if (draft.isEmpty()) field.assertIsNotFocused() else field.assertIsFocused()
        }
    }

    private fun androidx.compose.ui.test.ComposeUiTest.onAllNodesWithContentDescriptionCount(label: String): Int =
        onAllNodes(androidx.compose.ui.test.hasContentDescription(label)).fetchSemanticsNodes().size
}

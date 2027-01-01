@file:OptIn(ExperimentalTestApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)

package ca.oculair.baken.ui.chat.surface.composer

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.rightClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import ca.oculair.baken.data.chat.send.ConversationSendQueue
import ca.oculair.baken.data.attachment.AttachmentLimits
import ca.oculair.baken.data.chat.runtime.ChatComposerError
import ca.oculair.baken.data.chat.send.QueueConversationId
import ca.oculair.baken.data.chat.send.QueuedChatSend
import ca.oculair.baken.data.chat.send.QueuedSendId
import ca.oculair.baken.data.chat.stop.ChatStop
import ca.oculair.baken.data.composer.MentionKind
import ca.oculair.baken.data.composer.Mentionable
import ca.oculair.baken.data.repository.modelcontrol.ModelPickerCatalog
import ca.oculair.baken.data.repository.modelcontrol.ReasoningEffortChoice
import ca.oculair.baken.ui.chat.ChatColumnMaxWidth
import ca.oculair.baken.ui.chat.QueuedSendsPanelTestTags
import ca.oculair.baken.ui.chat.render.ChatUiState
import ca.oculair.baken.ui.chat.session.ChatActions
import ca.oculair.baken.ui.chat.session.TimelineComposerDraft
import ca.oculair.baken.ui.chat.session.ChatComposerCommand
import ca.oculair.baken.ui.chat.session.ChatComposerUiState
import ca.oculair.baken.ui.chat.session.ChatModelOption
import ca.oculair.baken.ui.chat.session.ChatModelUiState
import ca.oculair.baken.ui.chat.session.ChatSurfaceCapabilities
import ca.oculair.baken.ui.chat.session.ChatSurfaceHost
import ca.oculair.baken.ui.chat.session.ChatSurfaceIntent
import ca.oculair.baken.ui.chat.session.ChatSurfaceMode
import ca.oculair.baken.ui.chat.session.ChatWorkingDirectoryUiState
import ca.oculair.baken.ui.chat.session.message
import ca.oculair.baken.ui.chat.surface.ChatSurfacePlatform
import ca.oculair.baken.ui.chat.surface.RecordingChatActions
import ca.oculair.baken.ui.chat.surface.composer.actionseat.LocalActionSeatClock
import ca.oculair.baken.ui.modelcontrol.ModelPickerEffortTags
import ca.oculair.baken.ui.modelcontrol.ModelPickerTags
import ca.oculair.baken.ui.modelcontrol.RecordedPicks
import ca.oculair.baken.ui.modelcontrol.pickerModel
import ca.oculair.baken.ui.modelcontrol.testModelPicker
import dev.nucleusframework.application.contextmenu.NativeContextMenuProvider
import dev.nucleusframework.core.runtime.Platform
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.flow.MutableStateFlow
import java.awt.datatransfer.StringSelection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import ca.oculair.baken.ui.chat.surface.setPointerContent

/**
 * The shared composer's UI behaviour. The first cases are ported from desktop's
 * DesktopChatInteractionUiTest; the rest cover what the shared panel adds (modes, the queue,
 * autocomplete routing through ChatActions).
 */
private const val CLIPBOARD_READ_TIMEOUT_MS = 5_000L

class ChatComposerPanelUiTest {
    @Composable
    private fun Panel(inputs: ComposerInputs) {
        MaterialTheme {
            ChatComposerPanel(inputs)
        }
    }

    private fun ready(text: String = "ready") = ChatComposerUiState(
        text = text,
        canSend = true,
        model = ChatModelUiState(currentHandle = null, currentLabel = "Model"),
    )

    private fun ComposeUiTest.showEditableDraft(initial: String, error: ChatComposerError? = null): MutableState<TimelineComposerDraft> {
        val initialDraft = TimelineComposerDraft().withText(initial)
        val draft = mutableStateOf(initialDraft.copy(state = initialDraft.state.copy(error = error)))
        val actions = object : ChatActions by RecordingChatActions() {
            override fun updateComposerText(text: String) { draft.value = draft.value.withText(text) }
            override fun reportComposerError(message: String) { draft.value = draft.value.copy(hostError = message) }
            override fun clearComposerError() { draft.value = draft.value.cleared() }
        }
        setPointerContent {
            val errorMessage = draft.value.hostError ?: draft.value.state.error?.message(AttachmentLimits.Default)
            Panel(ComposerInputs(composer = ready(draft.value.state.text).copy(error = errorMessage), actions = actions))
        }
        return draft
    }

    @Test
    fun typedControlReportsNeutralValidationError() = runComposeUiTest {
        val actions = RecordingChatActions()
        setPointerContent { Panel(ComposerInputs(composer = ready("draft"), actions = actions)) }
        onNodeWithTag(ComposerTestTags.INPUT).requestFocus().performTextInput("\u001a")
        runOnIdle {
            assertEquals(listOf("That text contains unsupported control characters."), actions.composerErrors)
        }
    }

    @Test
    fun validEditClearsRejectedPasteError() = runComposeUiTest {
        val draft by showEditableDraft("draft")
        val input = onNodeWithTag(ComposerTestTags.INPUT).requestFocus()
        input.performTextInput("PNG\n\u001a")
        runOnIdle {
            assertEquals(
                "Could not attach that image: the clipboard did not contain an image the app could read",
                draft.hostError,
            )
        }
        input.performTextInput("!")
        runOnIdle {
            assertEquals("draft!", draft.state.text)
            assertEquals(null, draft.hostError)
        }
    }

    @Test
    fun validEditPreservesAttachmentLimitError() = runComposeUiTest {
        val draft by showEditableDraft("draft", ChatComposerError.MaxAttachmentCountExceeded)
        val message = ChatComposerError.MaxAttachmentCountExceeded.message(AttachmentLimits.Default)
        onNodeWithText(message).assertExists()
        onNodeWithTag(ComposerTestTags.INPUT).requestFocus().performTextInput("!")
        runOnIdle {
            assertEquals("draft!", draft.state.text)
            assertEquals(ChatComposerError.MaxAttachmentCountExceeded, draft.state.error)
        }
        onNodeWithText(message).assertExists()
    }

    @Test
    fun readableGifSignatureSentenceUpdatesDraft() = runComposeUiTest {
        val draft by showEditableDraft("")
        val sentence = "GIF89a is the GIF file signature"
        onNodeWithTag(ComposerTestTags.INPUT).requestFocus().performTextInput(sentence)
        runOnIdle {
            assertEquals(sentence, draft.state.text)
            assertEquals(null, draft.hostError)
        }
    }

    @Test
    fun existingControlDoesNotBlockUnrelatedEdit() = runComposeUiTest {
        val draft by showEditableDraft("old\u001a")
        onNodeWithTag(ComposerTestTags.INPUT).requestFocus().performTextInput("!")
        runOnIdle {
            assertEquals("old\u001a!", draft.state.text)
            assertEquals(null, draft.hostError)
        }
    }

    @Test
    fun bm25TextUpdatesDraft() = runComposeUiTest {
        val draft by showEditableDraft("")
        onNodeWithTag(ComposerTestTags.INPUT).requestFocus().performTextInput("BM25 results")
        runOnIdle {
            assertEquals("BM25 results", draft.state.text)
            assertEquals(null, draft.hostError)
        }
    }

    @Test
    fun binaryTextIsRejectedAtTheComposerField() = runComposeUiTest {
        var text by mutableStateOf("draft")
        val actions = RecordingChatActions(onText = { text = it })
        setPointerContent { Panel(ComposerInputs(composer = ready(text), actions = actions)) }
        val rawHeader = byteArrayOf(
            0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a,
            0, 0, 0, 0x0d, 0x49, 0x48, 0x44, 0x52,
        ).decodeToString()
        val input = onNodeWithTag(ComposerTestTags.INPUT).requestFocus()
        listOf("PNG\n\u001a", rawHeader).forEachIndexed { index, binary ->
            input.performTextInput(binary)
            runOnIdle {
                assertEquals("draft", text)
                assertEquals(index + 1, actions.composerErrors.size)
                assertEquals(
                    "Could not attach that image: the clipboard did not contain an image the app could read",
                    actions.composerErrors.last(),
                )
            }
            input.assertTextEquals("draft")
        }
    }

    @Test
    fun ordinaryMultilingualTextRemainsEditable() = runComposeUiTest {
        var text by mutableStateOf("")
        val actions = RecordingChatActions(onText = { text = it })
        setPointerContent { Panel(ComposerInputs(composer = ready(text), actions = actions)) }
        val input = onNodeWithTag(ComposerTestTags.INPUT).requestFocus()
        val legitimate = listOf("PNG", "BMW and BM25", "\nsecond line", "\ttab", "\r\nCRLF", " 🙂 世界")
        legitimate.forEach { input.performTextInput(it) }
        runOnIdle {
            assertEquals(legitimate.joinToString(""), text)
            assertEquals(0, actions.count("reportComposerError"))
        }
    }

    @Test
    fun imageSignaturesAndForbiddenControlsAreRejected() = runComposeUiTest {
        var text by mutableStateOf("draft")
        val actions = RecordingChatActions(onText = { text = it })
        setPointerContent { Panel(ComposerInputs(composer = ready(text), actions = actions)) }
        val input = onNodeWithTag(ComposerTestTags.INPUT).requestFocus()
        val signatures = listOf(
            "\ufffdPNG", "\u00ff\u00d8\u00ff", "\ufffd\ufffd\ufffd",
            "GIF87a\t\n\r \t\n\u0080", "GIF89a\t\n\r \t\n\u0080",
            "RIFF\u0080\u0080\u0080\u0080WEBP",
        )
        val controls = (0..31).filterNot { it == 9 || it == 10 || it == 13 }.map { it.toChar().toString() } + "\u007f"
        (signatures + controls).forEachIndexed { index, value ->
            input.performTextInput(value)
            runOnIdle {
                assertEquals("draft", text, "accepted $value")
                assertEquals(index + 1, actions.composerErrors.size, "no error for $value")
            }
        }
        input.assertTextEquals("draft")
    }

    @Test
    fun keyboardPasteRejectsUnreadableClipboardText() = runComposeUiTest {
        var text by mutableStateOf("draft")
        val actions = RecordingChatActions(onText = { text = it })
        val clipboard = object : Clipboard {
            override suspend fun getClipEntry(): ClipEntry = ClipEntry(StringSelection("PNG\n\u001a"))
            override suspend fun setClipEntry(clipEntry: ClipEntry?) = Unit
        }
        setPointerContent {
            CompositionLocalProvider(LocalClipboard provides clipboard) {
                Panel(ComposerInputs(composer = ready(text), actions = actions))
            }
        }
        onNodeWithTag(ComposerTestTags.INPUT).requestFocus().performKeyInput {
            keyDown(Key.CtrlLeft)
            pressKey(Key.V)
            keyUp(Key.CtrlLeft)
        }
        // The clipboard is read on a coroutine after the key event, so wait for the rejection itself
        // (a positive condition with a deadline), not for an idle moment that may precede it.
        waitUntil(timeoutMillis = CLIPBOARD_READ_TIMEOUT_MS) { actions.composerErrors.size == 1 }
        runOnIdle {
            assertEquals("draft", text)
            assertEquals(1, actions.composerErrors.size)
        }
        onNodeWithTag(ComposerTestTags.INPUT).assertTextEquals("draft")
    }

    /**
     * Right-click Paste reads the window's clipboard through the field's own text menu. Compose
     * enables the item only when that clipboard is backed by an AWT clipboard holding text.
     */
    @Test
    fun rightClickPastePutsClipboardTextInTheField() = runComposeUiTest {
        var text by mutableStateOf("")
        val actions = RecordingChatActions(onText = { text = it })
        val clipboard = menuClipboard("pasted")
        setPointerContent {
            CompositionLocalProvider(LocalClipboard provides clipboard) {
                Panel(ComposerInputs(composer = ready(text), actions = actions))
            }
        }
        onNodeWithTag(ComposerTestTags.INPUT).requestFocus().performMouseInput { rightClick() }
        onNodeWithText("Paste").assertIsEnabled().performClick()
        waitUntil(timeoutMillis = CLIPBOARD_READ_TIMEOUT_MS) { text == "pasted" }
        onNodeWithTag(ComposerTestTags.INPUT).assertTextEquals("pasted")
    }

    @Test
    fun rightClickPasteReplacesOnlyTheSelectionAndKeepsEditing() = runComposeUiTest {
        var text by mutableStateOf("one old three")
        val actions = RecordingChatActions(onText = { text = it })
        val clipboard = menuClipboard("new words")
        setPointerContent {
            CompositionLocalProvider(LocalClipboard provides clipboard) {
                // Windows and Linux share the flyout click handler. A test scene has no HWND or AppKit menu.
                NativeContextMenuProvider(enabled = Platform.Current != Platform.MacOS) {
                    Panel(ComposerInputs(composer = ready(text), actions = actions))
                }
            }
        }
        val input = onNodeWithTag(ComposerTestTags.INPUT).requestFocus()
        input.performTextInputSelection(TextRange(4, 7))
        input.performMouseInput { rightClick() }
        runOnIdle { assertEquals("one old three", text) }
        onNodeWithText("Paste").assertIsEnabled().performMouseInput { click() }
        waitUntil(timeoutMillis = CLIPBOARD_READ_TIMEOUT_MS) { text == "one new words three" }
        input.assertIsFocused().assertTextEquals("one new words three")
        input.assert(
            SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, TextRange("one new words".length)),
        )
        runOnIdle {
            assertEquals(listOf("one new words three"), actions.texts)
            assertEquals(0, actions.count("send"))
            assertEquals(0, actions.count("sendText"))
        }
    }

    private fun menuClipboard(text: String): Clipboard = object : Clipboard {
        override val nativeClipboard = java.awt.datatransfer.Clipboard("test").apply {
            setContents(StringSelection(text), null)
        }
        override suspend fun getClipEntry(): ClipEntry = ClipEntry(nativeClipboard.getContents(null))
        override suspend fun setClipEntry(clipEntry: ClipEntry?) = Unit
    }

    @Test
    fun externalComposerResetMovesCaretToEnd() = runComposeUiTest {
        var text by mutableStateOf("draft")
        val actions = RecordingChatActions(onText = { text = it })
        setPointerContent { Panel(ComposerInputs(composer = ready(text), actions = actions)) }

        runOnIdle { text = "externally reset" }
        val input = onNodeWithTag(ComposerTestTags.INPUT)
        input.assertTextEquals("externally reset")
        input.assert(
            SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, TextRange("externally reset".length)),
        )
    }

    @Test
    fun narrowComposerKeepsEveryControlAndSendReachable() = runComposeUiTest {
        val actions = RecordingChatActions()
        setPointerContent { Box(Modifier.width(420.dp)) { Panel(ComposerInputs(composer = ready(), actions = actions)) } }

        onNodeWithTag(ComposerTestTags.TOUCH_PLUS).assertIsEnabled()
        onNodeWithTag(ComposerTestTags.INPUT).assertExists()
        onNodeWithTag(ComposerTestTags.SEND).assertExists().assertIsEnabled().performClick()
        runOnIdle { assertEquals(1, actions.count("send")) }
    }

    @Test
    fun unifiedBarHasNoLegacyHintFooter() = runComposeUiTest {
        setPointerContent { Panel(ComposerInputs(composer = ready(text = ""), actions = RecordingChatActions())) }
        assertEquals(0, onAllNodesWithTag("composer-hint", useUnmergedTree = true).fetchSemanticsNodes().size)
    }

    @Test
    fun touchHostsHideTheKeyboardHints() = runComposeUiTest {
        setPointerContent {
            Panel(
                ComposerInputs(
                    composer = ready(text = ""),
                    actions = RecordingChatActions(),
                    platform = ChatSurfacePlatform(showKeyboardHints = false),
                ),
            )
        }
        assertEquals(0, onAllNodesWithTag("composer-hint", useUnmergedTree = true).fetchSemanticsNodes().size)
    }

    /** Send only appears once there is something to send; Stop is unaffected. */
    @Test
    fun sendHidesWithoutAPayload() = runComposeUiTest {
        setPointerContent { Panel(ComposerInputs(composer = ready(text = ""), actions = RecordingChatActions())) }
        onNodeWithTag(ComposerTestTags.SEND).assertDoesNotExist()
    }

    @Test
    fun composerStopsGrowingOnAWideWindow() {
        val wide = 1600.dp
        var measured: Dp = Dp.Unspecified
        runComposeUiTest {
            setPointerContent { Box(Modifier.width(wide)) { Panel(ComposerInputs(composer = ready(), actions = RecordingChatActions())) } }
            measured = onNodeWithTag(ComposerTestTags.CONTROLS).getUnclippedBoundsInRoot().width
        }
        assertTrue(measured <= ChatColumnMaxWidth, "composer spanned $measured of a $wide window")
    }

    @Test
    fun composerDrawsTheOwnersStopState() = runComposeUiTest {
        val stop = MutableStateFlow<ChatStop>(ChatStop.Hidden)
        val actions = RecordingChatActions()
        setContent {
            Panel(ComposerInputs(ready(text = ""), actions, ChatUiState(isStreaming = true), stop = stop.collectAsState().value))
        }
        onNodeWithTag(ComposerTestTags.STOP).assertDoesNotExist()
        var presses = 0
        stop.value = stopOffer { presses++ }
        onNodeWithTag(ComposerTestTags.STOP).performClick()
        assertEquals(1, presses)
        stop.value = ChatStop.Stopping
        onNodeWithTag(ComposerTestTags.STOP).assertIsNotEnabled()
        assertEquals(0, actions.count("stopRun"))
    }

    @Test
    fun pressUsesTheDrawnOfferAfterTheFlowMovesOn() = runComposeUiTest {
        val actions = RecordingChatActions()
        val pressed = mutableListOf<String>()
        val stop = MutableStateFlow<ChatStop>(stopOffer { pressed += "T" })
        setContent { Panel(ComposerInputs(ready(text = ""), actions, stop = stop.collectAsState().value)) }
        val click = onNodeWithTag(ComposerTestTags.STOP).fetchSemanticsNode().config[SemanticsActions.OnClick].action
        runOnIdle {
            stop.value = stopOffer { pressed += "U" }
            checkNotNull(click).invoke()
            assertEquals(listOf("T"), pressed)
        }
    }

    @Test
    fun stopDoesNotTurnIntoAnAccidentalSendOfTheSameDraft() = runComposeUiTest {
        var time = 0L
        val stop = MutableStateFlow<ChatStop>(stopOffer {})
        val actions = RecordingChatActions()
        setPointerContent {
            CompositionLocalProvider(LocalActionSeatClock provides { time }) {
                Panel(ComposerInputs(ready(), actions, stop = stop.collectAsState().value))
            }
        }
        onNodeWithTag(ComposerTestTags.STOP).assertExists()
        runOnIdle { stop.value = ChatStop.Hidden }
        onNodeWithTag(ComposerTestTags.SEND).performClick()
        assertEquals(0, actions.count("send"))
        time = 700
        onNodeWithTag(ComposerTestTags.SEND).performClick()
        assertEquals(1, actions.count("send"))
    }

    @Test
    fun replacementStopWaitsAtTheSameSeat() = replacementStopWaits(null)

    @Test
    fun replacementStopWaitsAcrossHidden() = replacementStopWaits(ChatStop.Hidden)

    @Test
    fun replacementStopWaitsAcrossStopping() = replacementStopWaits(ChatStop.Stopping)

    private fun replacementStopWaits(between: ChatStop?) = runComposeUiTest {
        var time = 0L
        var pressed = 0
        val actions = RecordingChatActions()
        val stop = MutableStateFlow<ChatStop>(stopOffer { pressed++ })
        setPointerContent {
            CompositionLocalProvider(LocalActionSeatClock provides { time }) {
                Panel(ComposerInputs(ready(text = ""), actions, stop = stop.collectAsState().value))
            }
        }
        val button = onNodeWithTag(ComposerTestTags.STOP)
        button.performClick()
        assertEquals(1, pressed)
        if (between != null) {
            runOnIdle { stop.value = between }
            waitForIdle()
            time = 160
        }
        runOnIdle { stop.value = stopOffer { pressed++ } }
        button.performClick()
        assertEquals(1, pressed)
        time = 699
        button.performClick()
        assertEquals(1, pressed)
        time = 700
        button.performClick()
        assertEquals(2, pressed)
    }

    @Test
    fun anEqualOfferCanBePressedImmediatelyAfterStopping() = runComposeUiTest {
        var pressed = 0
        val press = { pressed++; Unit }
        val stop = MutableStateFlow<ChatStop>(EqualStopOffer(press))
        setPointerContent {
            CompositionLocalProvider(LocalActionSeatClock provides { 0L }) {
                Panel(ComposerInputs(ready(text = ""), RecordingChatActions(), stop = stop.collectAsState().value))
            }
        }
        val button = onNodeWithTag(ComposerTestTags.STOP)
        button.assertExists()
        runOnIdle { stop.value = ChatStop.Stopping }
        button.assertIsNotEnabled()
        runOnIdle { stop.value = EqualStopOffer(press) }
        button.performClick()
        assertEquals(1, pressed)
    }

    private data class EqualStopOffer(val onPress: () -> Unit) : ChatStop.Offered {
        override fun press() = onPress()
    }

    private fun stopOffer(onPress: () -> Unit): ChatStop.Offered = object : ChatStop.Offered {
        override fun press() = onPress()
    }

    @Test
    fun stopButtonStopsTheRunWhileStreaming() = runComposeUiTest {
        val actions = RecordingChatActions()
        setPointerContent {
            Panel(ComposerInputs(composer = ready(text = ""), actions = actions, uiState = ChatUiState(isStreaming = true)))
        }
        onNodeWithTag(ComposerTestTags.SEND).assertDoesNotExist()
        onNodeWithTag(ComposerTestTags.STOP).performClick()
        runOnIdle { assertEquals(1, actions.count("stopRun")) }
    }

    @Test
    fun swipeUpOnTheFullScreenCardOpensTheCanvas() = runComposeUiTest {
        val intents = mutableListOf<ChatSurfaceIntent>()
        setPointerContent {
            Panel(
                ComposerInputs(
                    composer = ready(),
                    actions = RecordingChatActions(),
                    onIntent = { intents += it },
                    host = ChatSurfaceHost(openCanvas = {}),
                ),
            )
        }

        onNodeWithTag(ComposerTestTags.CARD).performTouchInput { swipeUp() }
        runOnIdle { assertEquals(listOf<ChatSurfaceIntent>(ChatSurfaceIntent.OpenCanvas), intents) }
    }

    @Test
    fun swipeUpDoesNothingWhenTheHostHasNoCanvas() = runComposeUiTest {
        val intents = mutableListOf<ChatSurfaceIntent>()
        setPointerContent { Panel(ComposerInputs(composer = ready(), actions = RecordingChatActions(), onIntent = { intents += it })) }

        onNodeWithTag(ComposerTestTags.CARD).performTouchInput { swipeUp() }
        runOnIdle { assertTrue(intents.isEmpty(), "got $intents") }
    }

    @Test
    fun swipeUpDoesNothingWhileARunStreams() = runComposeUiTest {
        val intents = mutableListOf<ChatSurfaceIntent>()
        setPointerContent {
            Panel(
                ComposerInputs(
                    composer = ready(),
                    actions = RecordingChatActions(),
                    uiState = ChatUiState(isStreaming = true),
                    onIntent = { intents += it },
                ),
            )
        }

        onNodeWithTag(ComposerTestTags.CARD).performTouchInput { swipeUp() }
        runOnIdle { assertTrue(intents.isEmpty(), "got $intents") }
    }

    @Test
    fun dockedBarExpandsAndSendsTheSameDraft() = runComposeUiTest {
        val intents = mutableListOf<ChatSurfaceIntent>()
        val actions = RecordingChatActions()
        setPointerContent {
            Panel(ComposerInputs(composer = ready(), actions = actions, mode = ChatSurfaceMode.Docked, onIntent = { intents += it }))
        }

        onNodeWithTag(ComposerTestTags.CARD).assertDoesNotExist()
        onNodeWithTag(ComposerTestTags.DOCKED_INPUT).assertTextEquals("ready")
        onNodeWithTag(ComposerTestTags.EXPAND).performClick()
        onNodeWithTag(ComposerTestTags.SEND).performClick()
        runOnIdle {
            assertEquals(listOf<ChatSurfaceIntent>(ChatSurfaceIntent.Expand), intents)
            assertEquals(1, actions.count("send"))
        }
    }

    @Test
    fun slashActionCommandRunsInsteadOfSending() = runComposeUiTest {
        val command = ChatComposerCommand(id = "new", label = "new", description = "New chat")
        var text by mutableStateOf("/ne")
        val actions = RecordingChatActions(onText = { text = it })
        setPointerContent { Panel(ComposerInputs(composer = ready(text).copy(commands = persistentListOf(command)), actions = actions)) }

        onNodeWithTag(ComposerTestTags.COMMAND_ROW + "new").performClick()
        runOnIdle {
            assertEquals(listOf(command), actions.commandsRun)
            assertEquals("", text)
            assertEquals(0, actions.count("send"))
        }
    }

    @Test
    fun enterRunsTheTypedSlashActionCommand() = runComposeUiTest {
        val command = ChatComposerCommand(id = "new", label = "new")
        val actions = RecordingChatActions()
        setPointerContent { Panel(ComposerInputs(composer = ready("/new").copy(commands = persistentListOf(command)), actions = actions)) }

        onNodeWithTag(ComposerTestTags.INPUT).requestFocus().performKeyInput { pressKey(Key.Enter) }
        runOnIdle {
            assertEquals(listOf(command), actions.commandsRun)
            assertEquals(0, actions.count("send"))
        }
    }

    @Test
    fun slashFillCommandPutsItsTextInTheDraftAndRemovableOnesUninstall() = runComposeUiTest {
        val skill = ChatComposerCommand(id = "/review", label = "/review", fillsComposer = true, removable = true)
        var text by mutableStateOf("/rev")
        val actions = RecordingChatActions(onText = { text = it })
        setPointerContent { Panel(ComposerInputs(composer = ready(text).copy(commands = persistentListOf(skill)), actions = actions)) }

        onNodeWithContentDescription("More options for /review").performClick()
        onNodeWithText("Uninstall /review").performClick()
        runOnIdle { assertEquals(listOf(skill), actions.uninstalled) }

        onNodeWithTag(ComposerTestTags.COMMAND_ROW + "/review").performClick()
        runOnIdle {
            assertEquals("/review ", text)
            assertTrue(actions.commandsRun.isEmpty())
        }
    }

    @Test
    fun mentionSelectionInsertsTheMention() = runComposeUiTest {
        val mention = Mentionable(id = "f1", label = "main.kt", sublabel = "src", kind = MentionKind.File)
        var text by mutableStateOf("look at @ma")
        val actions = RecordingChatActions(onText = { text = it })
        setPointerContent {
            Panel(ComposerInputs(composer = ready(text).copy(mentionables = persistentListOf(mention)), actions = actions))
        }

        onNodeWithText("main.kt").performClick()
        runOnIdle { assertEquals("look at @main.kt ", text) }
    }

    @Test
    fun queuePanelActionsRouteToChatActions() = runComposeUiTest {
        val conversation = QueueConversationId("c1")
        val queue = ConversationSendQueue(
            items = listOf(QueuedChatSend(QueuedSendId("q1"), conversation, "follow up")),
            paused = true,
        )
        val actions = RecordingChatActions()
        setPointerContent { Panel(ComposerInputs(composer = ready(), actions = actions, uiState = ChatUiState(sendQueue = queue))) }

        onNodeWithTag(QueuedSendsPanelTestTags.CANCEL + "q1").performClick()
        onNodeWithTag(QueuedSendsPanelTestTags.SEND_NOW + "q1").performClick()
        onNodeWithTag(QueuedSendsPanelTestTags.RESUME).performClick()
        runOnIdle {
            assertTrue("cancelQueuedSend:q1" in actions.calls)
            assertTrue("sendQueuedNow:q1" in actions.calls)
            assertTrue("resumeSendQueue" in actions.calls)
        }
    }

    @Test
    fun composerErrorShowsInlineAndDismisses() = runComposeUiTest {
        val actions = RecordingChatActions()
        setPointerContent { Panel(ComposerInputs(composer = ready().copy(error = "Image too large"), actions = actions)) }

        onNodeWithText("Image too large").assertExists()
        onNodeWithContentDescription("Dismiss").performClick()
        runOnIdle { assertEquals(1, actions.count("clearComposerError")) }
    }

    @Test
    fun hostOpensTheSharedPickerWithoutAnInlineChip() = runComposeUiTest {
        val picker = testModelPicker()
        var capabilities by mutableStateOf(ChatSurfaceCapabilities.Default)
        setPointerContent {
            Panel(
                ComposerInputs(
                    composer = ready(),
                    actions = RecordingChatActions(),
                    capabilities = capabilities,
                    host = ChatSurfaceHost(modelPicker = picker),
                ),
            )
        }

        runOnIdle { picker.open() }
        runOnIdle { assertTrue(picker.pickerOpen) }
        onNodeWithTag(ModelPickerTags.PANE).assertExists()
        picker.close()
        capabilities = ChatSurfaceCapabilities(modelSwitch = false)
        onNodeWithTag("composer-model").assertDoesNotExist()
    }

    @Test
    fun withoutAHostPickerThereIsNoChipOrPane() = runComposeUiTest {
        setPointerContent { Panel(ComposerInputs(composer = ready(), actions = RecordingChatActions(), host = ChatSurfaceHost())) }

        onNodeWithTag("composer-model").assertDoesNotExist()
        onNodeWithTag(ModelPickerTags.PANE).assertDoesNotExist()
    }

    @Test
    fun sharedPickerListsRecentsAndProvidersAndPicksOnceThroughTheHost() = runComposeUiTest {
        val model = ChatModelUiState(
            currentHandle = "openai/a",
            currentLabel = "Model A",
            options = persistentListOf(
                ChatModelOption(
                    handle = "openai/a", label = "Model A", provider = "OpenAI", reasoningEfforts = persistentListOf("low", "high"),
                ),
                ChatModelOption(handle = "anthropic/b", label = "Model B", provider = "Anthropic"),
            ),
        )
        val picks = RecordedPicks()
        val picker = testModelPicker(
            models = listOf(pickerModel("openai/a", "Model A"), pickerModel("anthropic/b", "Model B")),
            picks = picks,
            recents = listOf("anthropic/b"),
        )
        val actions = RecordingChatActions()
        val inputs = ComposerInputs(composer = ready().copy(model = model), actions = actions, host = ChatSurfaceHost(modelPicker = picker))
        setPointerContent { Panel(inputs) }

        runOnIdle { picker.open() }
        onNodeWithTag(ModelPickerTags.PANE).assertExists()
        onNodeWithTag(ModelPickerTags.GROUP_PREFIX + ModelPickerCatalog.RECENTS_GROUP_KEY).assertExists()
        onNodeWithTag(ModelPickerTags.REFRESH).assertExists()
        // "Model B" is listed under Recent and under its provider: the first pick closes the picker.
        onAllNodesWithTag(ModelPickerTags.ROW_PREFIX + "anthropic/b")[0].performClick()
        runOnIdle {
            assertEquals(listOf("anthropic/b"), picks.models)
            assertFalse(picker.pickerOpen)
        }
        onNodeWithTag(ModelPickerTags.PANE).assertDoesNotExist()
        // The effort is not a control of its own: the one model control's picker offers it under the list.
        runOnIdle { picker.open() }
        onNodeWithTag(ModelPickerEffortTags.CHOICE_PREFIX + "high").performClick()
        val expected: List<Pair<String, ReasoningEffortChoice>> = listOf("openai/a" to ReasoningEffortChoice.Named("high"))
        runOnIdle {
            assertEquals(expected, actions.models)
            assertFalse(picker.pickerOpen)
        }
    }

    @Test
    fun workingDirectoryShowsOnlyWithTheCapabilityAndPicksThroughTheHost() = runComposeUiTest {
        var picks = 0
        var capabilities by mutableStateOf(ChatSurfaceCapabilities(workingDirectory = true))
        setPointerContent {
            Panel(
                ComposerInputs(
                    composer = ready().copy(workingDirectory = ChatWorkingDirectoryUiState(path = "/repo")),
                    actions = RecordingChatActions(),
                    capabilities = capabilities,
                    host = ChatSurfaceHost(pickWorkingDirectory = { picks++ }),
                ),
            )
        }

        onNodeWithText("/repo").performClick()
        runOnIdle { assertEquals(1, picks) }
        capabilities = ChatSurfaceCapabilities(workingDirectory = false)
        onNodeWithTag(ComposerTestTags.WORKING_DIRECTORY).assertDoesNotExist()
    }

    @Test
    fun backgroundProcessShelfRendersAndInvokesStop() = runComposeUiTest {
        val actions = RecordingChatActions()
        val process = ca.oculair.baken.data.transport.appserver.AppServerBackgroundProcess(
            id = "proc-1",
            type = "bash",
            description = "npm run build",
            ageSeconds = 42,
        )
        setPointerContent {
            Panel(
                ComposerInputs(
                    composer = ready().copy(
                        backgroundProcesses = persistentListOf(process),
                        stopScopedBackgroundProcess = { actions.stoppedProcesses += it },
                    ),
                    actions = actions,
                ),
            )
        }

        onNodeWithTag("background_process_shelf").assertExists()
        onNodeWithText("1 task running").performClick()
        onNodeWithText("npm run build").assertExists()
        onNodeWithContentDescription("Stop process proc-1").performClick()
        onNodeWithText("Stop").performClick()
        runOnIdle {
            assertEquals(listOf("proc-1"), actions.stoppedProcesses)
        }
    }
}

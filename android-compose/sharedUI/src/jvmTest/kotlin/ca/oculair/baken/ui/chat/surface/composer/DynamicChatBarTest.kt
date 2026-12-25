@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.chat.surface.composer

import ca.oculair.baken.ui.chat.session.ChatSurfaceHost
import ca.oculair.baken.ui.modelcontrol.ModelPickerTags
import ca.oculair.baken.ui.modelcontrol.testModelPicker
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.waitUntilExactlyOneExists
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.placement.AgentReplication
import ca.oculair.baken.data.node.placement.AgentReplicationSource
import ca.oculair.baken.data.node.placement.ReplicationIndicator
import ca.oculair.baken.data.storage.InMemorySecureSettingsStore
import ca.oculair.baken.data.transport.appserver.AppServerPermissionMode
import ca.oculair.baken.data.voice.loop.VoiceLoopRuntime
import ca.oculair.baken.data.voice.session.MicrophoneAccess
import ca.oculair.baken.data.voice.session.VoiceChatSessions
import ca.oculair.baken.data.voice.session.VoiceEngineFactory
import ca.oculair.baken.data.voice.session.VoiceModeController
import ca.oculair.baken.data.voice.session.VoiceSetupStore
import ca.oculair.baken.ui.chat.render.ChatUiState
import ca.oculair.baken.ui.chat.session.ChatPermissionModeUiState
import ca.oculair.baken.ui.chat.voice.LocalVoiceMode
import ca.oculair.baken.ui.host.LettaHost
import ca.oculair.baken.ui.host.LocalLettaHost
import ca.oculair.baken.ui.host.LocalPaneWindowClass
import ca.oculair.baken.ui.host.PaneWindowClass
import ca.oculair.baken.ui.chat.voice.VoiceModeHandle
import ca.oculair.baken.ui.chat.voice.VoiceModeTags
import kotlinx.coroutines.Dispatchers
import ca.oculair.baken.ui.chat.session.ChatComposerUiState
import ca.oculair.baken.ui.chat.session.ChatModelUiState
import ca.oculair.baken.ui.chat.surface.RecordingChatActions
import ca.oculair.baken.ui.shell.placement.LocalAgentReplicationSource
import ca.oculair.baken.ui.shell.sidebar.LocalExecutionToggle
import ca.oculair.baken.ui.shell.sidebar.SideViewToggle
import ca.oculair.baken.ui.shell.sideview.MembersWayIn
import ca.oculair.baken.ui.shell.sideview.ProvideShellReplication
import ca.oculair.baken.ui.theme.SharedMaterialTheme
import java.io.File
import javax.imageio.ImageIO
import ca.oculair.baken.ui.components.field.LettaFieldState
import ca.oculair.baken.ui.components.field.LettaFieldStateKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.MutableStateFlow

class DynamicChatBarTest {
    @Test
    fun outlineFollowsFieldFocus() = runDesktopComposeUiTest(width = 360, height = 640) {
        panel()
        fun outline() = onNodeWithTag(ComposerTestTags.CARD).fetchSemanticsNode().config[LettaFieldStateKey]
        assertEquals(LettaFieldState.Rest, outline())
        onNodeWithTag(ComposerTestTags.INPUT).performClick()
        assertEquals(LettaFieldState.Focus, outline())
    }

    private val agent = AgentId("agent-a")
    private val placement = MutableStateFlow<AgentReplication?>(null)
    private val streaming = MutableStateFlow(false)
    private var opens = 0

    private fun ComposeUiTest.panel(
        text: String = "",
        host: ChatSurfaceHost = ChatSurfaceHost(),
        bottomAligned: Boolean = false,
        window: PaneWindowClass = PaneWindowClass.Compact,
    ) {
        val source = AgentReplicationSource { id ->
            assertEquals(agent, id)
            placement
        }
        val actions = RecordingChatActions()
        val composer = ChatComposerUiState(
            text = text,
            model = ChatModelUiState("openai/a", "Neon"),
            permissionMode = ChatPermissionModeUiState(selected = AppServerPermissionMode.Standard),
        )
        setContent {
            val scope = rememberCoroutineScope()
            val voice = remember {
                val controller = VoiceModeController(
                    VoiceChatSessions { null },
                    VoiceSetupStore(InMemorySecureSettingsStore(), null),
                    VoiceEngineFactory { error("The test does not open the microphone") },
                    MicrophoneAccess.Granted,
                    VoiceLoopRuntime(scope, Dispatchers.Unconfined),
                )
                VoiceModeHandle(controller)
            }
            SharedMaterialTheme(darkTheme = true) {
                CompositionLocalProvider(
                    LocalLettaHost provides LettaHost.Pointer,
                    LocalVoiceMode provides voice,
                    LocalPaneWindowClass provides window,
                    LocalAgentReplicationSource provides source,
                    LocalExecutionToggle provides SideViewToggle(false) { opens++ },
                ) {
                    ProvideShellReplication(agent, MembersWayIn(null, true, false)) {
                        val state = ChatUiState(isStreaming = streaming.collectAsState().value)
                        val inputs = ComposerInputs(composer, actions, state, host = host, inChat = true)
                        if (bottomAligned) {
                            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Bottom) { ChatComposerPanel(inputs) }
                        } else {
                            ChatComposerPanel(inputs)
                        }
                    }
                }
            }
        }
    }

    @Test
    fun desktopModelsActionOpensOnePickerWithoutAComposerChip() = runComposeUiTest {
        val picker = testModelPicker()
        panel(host = ChatSurfaceHost(modelPicker = picker))
        onNodeWithTag(ComposerTestTags.MODEL_CHIP).assertDoesNotExist()
        runOnIdle { picker.open() }
        onNodeWithTag(ModelPickerTags.PANE).assertExists()
    }

    @Test
    fun focusExpandsTheSameFieldAboveTheControls() = runDesktopComposeUiTest(width = 360, height = 640) {
        panel()
        onNodeWithText("Steer or ask").assertExists()
        onNodeWithTag(ComposerTestTags.MODEL_CHIP).assertDoesNotExist()
        val plus = onNodeWithTag(ComposerTestTags.TOUCH_PLUS)
        val input = onNodeWithTag(ComposerTestTags.INPUT)
        assertTrue(plus.getUnclippedBoundsInRoot().bottom > input.getUnclippedBoundsInRoot().top)
        onNodeWithTag(VoiceModeTags.BUTTON).assertExists()
        capture("collapsed")
        input.performClick()
        onNodeWithTag(ComposerTestTags.MODEL_CHIP).assertDoesNotExist()
        onNodeWithTag(ComposerTestTags.CONTROLS).assertExists()
        assertTrue(plus.getUnclippedBoundsInRoot().top >= input.getUnclippedBoundsInRoot().bottom)
        onNodeWithTag(VoiceModeTags.BUTTON).assertExists()
        onNodeWithTag(ComposerTestTags.PERMISSION_MODE_LINE).assertExists()
        capture("expanded")
    }

    /** The window's lowest rows, over the bar's own width: drawn by the bar or left to the page. */
    private fun ComposeUiTest.gapBelowTheBar(): Float {
        val root = onRoot().fetchSemanticsNode().boundsInRoot
        return root.bottom - onNodeWithTag(ComposerTestTags.CARD).fetchSemanticsNode().boundsInRoot.bottom
    }

    /** The bar's bottom-left pixel shows its own fill when that corner is square, the page behind when it is round. */
    private fun ComposeUiTest.bottomCornerIsRound(): Boolean {
        val image = onNodeWithTag(ComposerTestTags.CARD).captureToImage().toAwtImage()
        return image.getRGB(0, image.height - 1) != image.getRGB(image.width / 2, image.height - 1)
    }

    @Test
    fun aWideDesktopBarFloatsAtRestAndExpanded() = runDesktopComposeUiTest(width = 1200, height = 640) {
        panel(bottomAligned = true, window = PaneWindowClass.Wide)
        assertEquals(16f, gapBelowTheBar(), "resting gap")
        assertTrue(bottomCornerIsRound(), "a floating bar rounds its bottom corners")
        capture("wide-collapsed")
        onNodeWithTag(ComposerTestTags.INPUT).performClick()
        waitForIdle()
        assertEquals(16f, gapBelowTheBar(), "expanded gap")
        capture("wide-expanded")
    }

    @Test
    fun aNarrowWindowsBarIsFlushWithASquareBottom() = runDesktopComposeUiTest(width = 360, height = 640) {
        panel(bottomAligned = true)
        assertEquals(0f, gapBelowTheBar(), "resting gap")
        assertTrue(!bottomCornerIsRound(), "a flush bar keeps its bottom square")
        onNodeWithTag(ComposerTestTags.INPUT).performClick()
        waitForIdle()
        assertEquals(0f, gapBelowTheBar(), "expanded gap")
        assertTrue(!bottomCornerIsRound(), "a flush bar keeps its bottom square when expanded")
    }

    @Test
    fun theControlsTravelBetweenTheTwoShapes() = runDesktopComposeUiTest(width = 360, height = 640) {
        panel()
        val plus = onNodeWithTag(ComposerTestTags.TOUCH_PLUS)
        val input = onNodeWithTag(ComposerTestTags.INPUT)
        val plusId = plus.fetchSemanticsNode().id
        val restTop = plus.getUnclippedBoundsInRoot().top
        val restLeft = input.getUnclippedBoundsInRoot().left
        mainClock.autoAdvance = false
        input.performClick()
        mainClock.advanceTimeBy(100)
        val midTop = plus.getUnclippedBoundsInRoot().top
        val midLeft = input.getUnclippedBoundsInRoot().left
        mainClock.autoAdvance = true
        waitForIdle()
        val openTop = plus.getUnclippedBoundsInRoot().top
        val openLeft = input.getUnclippedBoundsInRoot().left
        assertTrue(midTop > restTop && midTop < openTop, "the plus is on its way down: $restTop, $midTop, $openTop")
        assertTrue(midLeft < restLeft && midLeft > openLeft, "the text is on its way out: $restLeft, $midLeft, $openLeft")
        assertEquals(plusId, plus.fetchSemanticsNode().id, "the same plus, not a second one")
    }

    @Test
    fun draftNeverDuplicatesTheHeaderPillDuringMoveOrDetach() = runDesktopComposeUiTest(width = 360, height = 640) {
        placement.value = AgentReplication(ReplicationIndicator.CaughtUp, "Server")
        panel("Review this")
        onNodeWithTag(ComposerTestTags.CONTROLS).assertExists()
        onNodeWithTag(ComposerTestTags.MODEL_CHIP).assertDoesNotExist()
        onNodeWithText("Server").assertDoesNotExist()
        runOnIdle { placement.value = AgentReplication(ReplicationIndicator.Moving, "Laptop") }
        onNodeWithText("Laptop").assertDoesNotExist()
        runOnIdle { placement.value = AgentReplication(ReplicationIndicator.CaughtUp, "Laptop") }
        onNodeWithText("Laptop").assertDoesNotExist()
        runOnIdle { placement.value = null }
        onNodeWithText("Review this").assertExists()
        capture("draft")
    }

    @Test
    fun runOnTracksTheTurnWhileTheSheetIsOpen() = runComposeUiTest() {
        panel()
        onNodeWithTag(ComposerTestTags.TOUCH_PLUS).performClick()
        waitUntilExactlyOneExists(hasText("Run on…"), timeoutMillis = 5_000)
        val runOn = onNode(hasTestTag(ComposerTestTags.TOUCH_SHEET_ROW) and hasAnyDescendant(hasText("Run on…")))
        runOn.assertIsEnabled()
        runOnIdle { streaming.value = true }
        runOn.assertIsEnabled()
        onNodeWithText("Available when this reply finishes").assertDoesNotExist()
        val directory = File("build/reports/dynamic-chat-bar").apply { mkdirs() }
        val sheet = onNodeWithTag(ComposerTestTags.TOUCH_SHEET)
        ImageIO.write(sheet.captureToImage().toAwtImage(), "png", directory.resolve("run-on.png"))
        runOnIdle { assertEquals(0, opens) }
        runOn.assertIsEnabled().performClick()
        runOnIdle { assertEquals(1, opens) }
    }

    private fun ComposeUiTest.capture(name: String) {
        val directory = File("build/reports/dynamic-chat-bar").apply { mkdirs() }
        ImageIO.write(onNodeWithTag(ComposerTestTags.CARD).captureToImage().toAwtImage(), "png", directory.resolve("$name.png"))
    }
}

@file:OptIn(ExperimentalTestApi::class)

package ca.oculair.baken.ui.chat.surface.composer

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.waitUntilExactlyOneExists
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import ca.oculair.baken.data.chat.stop.ChatStop
import ca.oculair.baken.data.repository.modelcontrol.ProviderManagementState
import ca.oculair.baken.data.shell.SessionShellChatPort
import ca.oculair.baken.data.shell.ShellDestination
import ca.oculair.baken.data.shell.ShellWorkspaceNavigator
import ca.oculair.baken.data.shell.ShellWorkspaceState
import ca.oculair.baken.data.storage.InMemorySecureSettingsStore
import ca.oculair.baken.data.transport.appserver.AppServerPermissionMode
import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.VoiceUtterance
import ca.oculair.baken.data.voice.engine.SpeechSegment
import ca.oculair.baken.data.voice.engine.VoiceEar
import ca.oculair.baken.data.voice.engine.VoiceEarEvent
import ca.oculair.baken.data.voice.engine.VoiceMouth
import ca.oculair.baken.data.voice.engine.VoiceMouthEvent
import ca.oculair.baken.data.voice.engine.VoiceReply
import ca.oculair.baken.data.voice.engine.VoiceResponder
import ca.oculair.baken.data.voice.loop.VoiceEngines
import ca.oculair.baken.data.voice.loop.VoiceLoopRuntime
import ca.oculair.baken.data.voice.responder.ClientMessageId
import ca.oculair.baken.data.voice.responder.SentUtterance
import ca.oculair.baken.data.voice.responder.VoiceChatSession
import ca.oculair.baken.data.voice.responder.VoiceChatState
import ca.oculair.baken.data.voice.responder.VoiceConversationKey
import ca.oculair.baken.data.voice.session.MicrophoneAccess
import ca.oculair.baken.data.voice.session.VoiceChatSessions
import ca.oculair.baken.data.voice.session.VoiceEngineFactory
import ca.oculair.baken.data.voice.session.VoiceEngineSet
import ca.oculair.baken.data.voice.session.VoiceModeController
import ca.oculair.baken.data.voice.session.VoiceModeState
import ca.oculair.baken.data.voice.session.VoiceSetupDraft
import ca.oculair.baken.data.voice.session.VoiceSetupStore
import ca.oculair.baken.ui.chat.session.ChatComposerUiState
import ca.oculair.baken.ui.chat.session.ChatPermissionModeUiState
import ca.oculair.baken.ui.chat.session.ChatSurfaceMode
import ca.oculair.baken.ui.chat.surface.RecordingChatActions
import ca.oculair.baken.ui.chat.surface.ChatSurfacePlatform
import ca.oculair.baken.ui.chat.surface.composer.actionseat.LocalActionSeatClock
import ca.oculair.baken.ui.chat.voice.LocalOpenVoiceSettings
import ca.oculair.baken.ui.chat.voice.LocalVoiceProviderPage
import ca.oculair.baken.ui.chat.voice.LocalVoiceSetup
import ca.oculair.baken.ui.chat.voice.LocalVoiceMode
import ca.oculair.baken.ui.chat.voice.LocalVoiceSetupPane
import ca.oculair.baken.ui.chat.voice.VoiceModeHandle
import ca.oculair.baken.ui.chat.voice.VoiceModeTags
import ca.oculair.baken.ui.chat.voice.VoiceSetupPaneHost
import ca.oculair.baken.ui.chat.voice.VoiceSetupAccess
import ca.oculair.baken.ui.modelcontrol.ProviderFormActions
import ca.oculair.baken.ui.modelcontrol.ProviderManagementActions
import ca.oculair.baken.ui.modelcontrol.ProviderSettingsActions
import ca.oculair.baken.ui.modelcontrol.ProviderSettingsPages
import ca.oculair.baken.ui.modelcontrol.ProviderSettingsPane
import ca.oculair.baken.ui.modelcontrol.ProviderSettingsTags
import ca.oculair.baken.ui.settings.VoiceProviderPage
import ca.oculair.baken.ui.shell.pages.VoiceProviderDestination
import ca.oculair.baken.ui.host.LettaHost
import ca.oculair.baken.ui.host.LettaInput
import ca.oculair.baken.ui.host.LocalLettaHost
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.theme.TouchComposerDimens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** An ear that opens and hears nothing: no microphone is touched. */
private class QuietEar : VoiceEar {
    override fun listen(): Flow<VoiceEarEvent> = flow {
        emit(VoiceEarEvent.ListeningStarted)
        awaitCancellation()
    }

    override fun commitTurn() = Unit
}

/** An ear that opens and, once the person speaks, reports their words so far as a live partial: no microphone. */
private class PartialEar(private val words: String) : VoiceEar {
    override fun listen(): Flow<VoiceEarEvent> = flow {
        emit(VoiceEarEvent.ListeningStarted)
        emit(VoiceEarEvent.SpeechStarted)
        emit(VoiceEarEvent.PartialTranscript(VoiceText(words)))
        awaitCancellation()
    }

    override fun commitTurn() = Unit
}

/** A mouth that never plays anything. */
private class QuietMouth : VoiceMouth {
    override val events: Flow<VoiceMouthEvent> = emptyFlow()

    override fun speak(segment: SpeechSegment) = Unit

    override fun flush() = Unit

    override suspend fun stop() = Unit
}

/** Nobody is asked anything in these tests. */
private object NoResponder : VoiceResponder {
    override fun respond(utterance: VoiceUtterance): VoiceReply = error("no turn is taken in these tests")
}

private class StillSession : VoiceChatSession {
    override val state: StateFlow<VoiceChatState> = MutableStateFlow(VoiceChatState(conversation = VoiceConversationKey("c1")))

    override suspend fun send(text: VoiceText): SentUtterance = SentUtterance(ClientMessageId("m1"))

    override fun stopRun() = Unit
}

/** One composer layout: its input idiom, its mode, and the tags of its bar and field. */
private enum class Layout(val style: LettaInput, val mode: ChatSurfaceMode, val bar: String, val field: String) {
    Card(LettaInput.Pointer, ChatSurfaceMode.FullScreen, ComposerTestTags.CARD, ComposerTestTags.INPUT),
    Docked(LettaInput.Pointer, ChatSurfaceMode.Docked, ComposerTestTags.DOCKED_BAR, ComposerTestTags.DOCKED_INPUT),
    Touch(LettaInput.Touch, ChatSurfaceMode.FullScreen, ComposerTestTags.TOUCH_BAR, ComposerTestTags.INPUT),
    TouchDocked(LettaInput.Touch, ChatSurfaceMode.Docked, ComposerTestTags.TOUCH_BAR, ComposerTestTags.DOCKED_INPUT),
}

/**
 * The chat bar's voice mode button: the first of the trailing actions, directly before Send, in
 * every composer layout; it never moves Send and never runs the prompt field under it, at the phone,
 * tablet and desktop widths. Voice mode's own arrangement around the prompt is VoiceOutlineUiTest's.
 */
class VoiceModeComposerUiTest {
    private val startedPipelines = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val callRequests = java.util.concurrent.atomic.AtomicInteger()
    private val voiceEvents = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val drafted = ChatComposerUiState(
        text = "ready",
        canSend = true,
        permissionMode = ChatPermissionModeUiState(selected = AppServerPermissionMode.Unrestricted),
    )

    /** What the composer holds; a test that empties or fills the draft sets it. */
    private var composer by mutableStateOf(drafted)
    private var chatStop by mutableStateOf<ChatStop?>(null)
    private var pressTime = 0L

    @Composable
    private fun rememberVoice(configured: Boolean, ear: () -> VoiceEar, live: Boolean, offersCall: Boolean = false): VoiceModeHandle {
        val scope = rememberCoroutineScope()
        return remember {
            val store = VoiceSetupStore(InMemorySecureSettingsStore(), InMemorySecureSettingsStore())
            if (configured) store.save(VoiceSetupDraft("http://127.0.0.1:8880", consent = true))
            val engines = object : VoiceEngineFactory {
                override fun create(request: ca.oculair.baken.data.voice.session.VoiceEngineRequest): VoiceEngineSet {
                    startedPipelines += request.setup.pipeline.name
                    return VoiceEngineSet(VoiceEngines(ear(), NoResponder, QuietMouth())) {}
                }

                override val liveCalls = if (live || offersCall) {
                    ca.oculair.baken.data.voice.live.call.LiveVoiceCalls { callRequests.incrementAndGet(); null }
                } else {
                    null
                }
            }
            val runtime = VoiceLoopRuntime(scope, Dispatchers.Default)
            VoiceModeHandle(
                VoiceModeController(
                    VoiceChatSessions { StillSession() }, store, engines, MicrophoneAccess.Granted, runtime,
                    telemetrySink = { _, name, fields -> voiceEvents += "$name $fields" },
                ),
                canCall = { offersCall },
                pipelineStore = store.takeIf { live },
            )
        }
    }

    /** Whether the voice setup is complete, whether the page offers voice mode, and who hears of its handle. */
    private class VoiceOptions(
        val configured: Boolean = true,
        val shown: () -> Boolean = { true },
        val onHandle: (VoiceModeHandle) -> Unit = {},
        val ear: () -> VoiceEar = { QuietEar() },
        val live: Boolean = false,
        val offersCall: Boolean = false,
    )

    /**
     * The composer at [width] in [style] and [mode], with voice mode while [voice] offers it,
     * anchored to the bottom of a fixed-height page as the chat page anchors it.
     */
    private fun ComposeUiTest.showComposer(
        width: Dp,
        style: LettaInput,
        mode: ChatSurfaceMode = ChatSurfaceMode.FullScreen,
        voice: VoiceOptions = VoiceOptions(),
    ) = setContent {
        val configured = voice.configured
        val withVoice = voice.shown
        val handle = rememberVoice(configured, voice.ear, voice.live, voice.offersCall).also(voice.onHandle)
        MaterialTheme {
            CompositionLocalProvider(
                LocalLettaHost provides LettaHost(input = style),
                LocalActionSeatClock provides { pressTime },
                LocalVoiceMode provides handle.takeIf { withVoice() },
                LocalVoiceSetupPane provides { _ -> Text("voice setup pane") },
            ) {
                Box(Modifier.width(width).height(PageHeight), contentAlignment = Alignment.BottomCenter) {
                    ChatComposerPanel(ComposerInputs(composer = composer, actions = RecordingChatActions(), mode = mode, stop = chatStop))
                }
                VoiceSetupPaneHost(handle.takeIf { withVoice() })
            }
        }
    }

    private fun ComposeUiTest.bounds(tag: String): DpRect = onNodeWithTag(tag, useUnmergedTree = true).getUnclippedBoundsInRoot()

    private fun DpRect.toRect(): Rect = Rect(left.value, top.value, right.value, bottom.value)

    private fun DpRect.overlaps(other: DpRect): Boolean = toRect().overlaps(other.toRect())

    private val DpRect.centreY: Dp get() = (top + bottom) / 2

    private fun ComposeUiTest.waitForState(handle: () -> VoiceModeHandle?, wanted: VoiceModeState) =
        waitUntil(timeoutMillis = 5_000) { handle()?.controller?.state?.value == wanted }

    /**
     * Turns voice mode on in [layout] at [width] and checks the button is the first trailing action:
     * inside the slot and the bar, left of Send with one gap, centred with it, clear of the field and
     * of Send, Send where it was, and the field at least [minimumField] wide.
     */
    private fun sitsBeforeSend(width: Dp, layout: Layout, minimumField: Dp) = runComposeUiTest {
        var voice by mutableStateOf(false)
        showComposer(width, layout.style, layout.mode, VoiceOptions(shown = { voice }))
        onNodeWithTag(VoiceModeTags.BUTTON).assertDoesNotExist()
        val sendBefore = bounds(ComposerTestTags.SEND_SLOT)
        val fieldBefore = bounds(layout.field)

        voice = true
        waitForIdle()
        val where = "at $width ($layout)"
        val button = bounds(VoiceModeTags.BUTTON)
        val send = bounds(ComposerTestTags.SEND_SLOT)
        val field = bounds(layout.field)
        val slot = bounds(ComposerTestTags.TRAILING_ACTIONS)
        assertEquals(sendBefore, send, "Send keeps its bounds $where")
        assertTrue(slot.contains(button), "the button is inside the trailing slot $where")
        assertTrue(slot.contains(send), "Send is inside the trailing slot $where")
        assertTrue(bounds(layout.bar).contains(button), "the button sits inside the bar $where")
        assertTrue(button.right <= send.left, "the button is left of Send $where")
        assertTrue(send.left - button.right <= LettaDimens.Space.sm, "the button sits one gap from Send $where")
        assertTrue(abs((button.centreY - send.centreY).value) < 0.5f, "the button is centred with Send $where")
        assertEquals(send.width, button.width, "the button is Send's size $where")
        assertFalse(button.overlaps(send), "the button stays clear of Send $where")
        assertFalse(button.overlaps(field), "the button stays clear of the field $where")
        assertTrue(field.bottom <= button.top, "the drafted field sits above the voice button $where")
        assertEquals(fieldBefore.left, field.left, "the field keeps its start $where")
        assertTrue(field.width >= minimumField, "the field keeps ${field.width} >= $minimumField $where")
    }

    /**
     * With no draft in [layout] at [width] the voice-mode button rests at the end of the trailing slot
     * where Send would be; a draft brings Send in at the end and pushes the button left by Send and its
     * gap; emptying the draft brings the button back. The field moves above the controls, then returns.
     */
    private fun slidesAsideForSend(width: Dp, layout: Layout) = runComposeUiTest {
        composer = drafted.copy(text = "", canSend = false)
        showComposer(width, layout.style, layout.mode)
        waitForIdle()
        val where = "at $width ($layout)"
        val restingButton = bounds(VoiceModeTags.BUTTON)
        val slot = bounds(ComposerTestTags.TRAILING_ACTIONS)
        val fieldStart = bounds(layout.field).left
        onNodeWithTag(ComposerTestTags.SEND).assertDoesNotExist()
        assertEquals(slot.right, restingButton.right, "the button rests at the slot's end $where")

        composer = drafted
        waitForIdle()
        val send = bounds(ComposerTestTags.SEND_SLOT)
        val button = bounds(VoiceModeTags.BUTTON)
        assertEquals(bounds(ComposerTestTags.TRAILING_ACTIONS).right, send.right, "Send arrives at the slot's end $where")
        assertTrue(button.right <= send.left, "the button moved left of Send $where")
        // The button gave up exactly the room Send (and its gap) now takes at the end, and the way its bare glyph
        // stood further out than a filled control does.
        val moved = restingButton.left - button.left - TouchComposerDimens.glyphShift
        assertEquals((send.right - button.right).value, moved.value, 0.5f, "the button moved by Send's seat and gap $where")
        assertTrue(bounds(layout.field).bottom <= button.top, "the field expands above the controls $where")

        composer = drafted.copy(text = "", canSend = false)
        waitForIdle()
        assertEquals(restingButton, bounds(VoiceModeTags.BUTTON), "the button returns to the end $where")
        assertEquals(fieldStart, bounds(layout.field).left, "the field returns to its start $where")
    }

    /**
     * A host that offers live calls takes the one voice control: pressing it goes to the controller's
     * live-call path, not the voice loop. This setup has no host route, so the controller then refuses
     * the call as unavailable; reaching that refusal proves the press asked for a call.
     */
    @Test
    fun theVoiceControlStartsALiveCallWhenTheHostOffersOne() = runComposeUiTest {
        var handle: VoiceModeHandle? = null
        showComposer(360.dp, LettaInput.Touch, voice = VoiceOptions(onHandle = { handle = it }, offersCall = true))
        waitForIdle()
        runOnIdle { checkNotNull(handle).press() }
        waitUntil(timeoutMillis = 5_000) { voiceEvents.any { it.startsWith("live.") } }
        assertTrue(voiceEvents.any { it.startsWith("live.refused") }, "the press reached the live-call path: $voiceEvents")
        assertEquals(emptyList<String>(), startedPipelines.toList(), "a live call does not open the voice loop")
    }

    /** Without a host live call, the same control still opens the voice loop. */
    @Test
    fun theVoiceControlOpensTheVoiceLoopWithoutAHostCall() = runComposeUiTest {
        var handle: VoiceModeHandle? = null
        showComposer(360.dp, LettaInput.Touch, voice = VoiceOptions(onHandle = { handle = it }))
        waitForIdle()
        runOnIdle { checkNotNull(handle).press() }
        waitUntil(timeoutMillis = 5_000) { startedPipelines.isNotEmpty() }
        assertEquals(0, callRequests.get(), "no live call is requested")
    }

    @Test
    fun theCardButtonSlidesAsideForSend() = slidesAsideForSend(1200.dp, Layout.Card)

    @Test
    fun theDockedBarButtonSlidesAsideForSend() = slidesAsideForSend(760.dp, Layout.Docked)

    @Test
    fun theTouchBarButtonSlidesAsideForSend() = slidesAsideForSend(700.dp, Layout.Touch)

    @Test
    fun theCardSeatsItBeforeSendAt360() = sitsBeforeSend(360.dp, Layout.Card, minimumField = 150.dp)

    @Test
    fun theCardSeatsItBeforeSendAt700() = sitsBeforeSend(700.dp, Layout.Card, minimumField = 400.dp)

    @Test
    fun theCardSeatsItBeforeSendAt760() = sitsBeforeSend(760.dp, Layout.Card, minimumField = 450.dp)

    @Test
    fun theCardSeatsItBeforeSendAt1200() = sitsBeforeSend(1200.dp, Layout.Card, minimumField = 450.dp)

    @Test
    fun theDockedBarSeatsItBeforeSendAt360() = sitsBeforeSend(360.dp, Layout.Docked, minimumField = 120.dp)

    @Test
    fun theDockedBarSeatsItBeforeSendAt760() = sitsBeforeSend(760.dp, Layout.Docked, minimumField = 400.dp)

    @Test
    fun theDockedBarSeatsItBeforeSendAt1200() = sitsBeforeSend(1200.dp, Layout.Docked, minimumField = 400.dp)

    @Test
    fun thePhoneBarSeatsItBeforeSendAt360() = sitsBeforeSend(360.dp, Layout.Touch, minimumField = TouchComposerDimens.minFieldWidth)

    @Test
    fun theTouchBarSeatsItBeforeSendAt700() = sitsBeforeSend(700.dp, Layout.Touch, minimumField = 400.dp)

    @Test
    fun theTouchBarSeatsItBeforeSendAt760() = sitsBeforeSend(760.dp, Layout.Touch, minimumField = 450.dp)

    @Test
    fun theTouchBarSeatsItBeforeSendAt1200() = sitsBeforeSend(1200.dp, Layout.Touch, minimumField = 450.dp)

    @Test
    fun theCanvasTouchBarSeatsItBeforeSendAt700() = sitsBeforeSend(700.dp, Layout.TouchDocked, minimumField = 400.dp)

    @Test
    fun thePhoneFieldIsAtLeastTheMinimumBesideTheButtonAt360() {
        // The "+", the voice-mode button and Send beside the field.
        assertTrue(touchFieldWidth(360.dp, controls = 3) >= TouchComposerDimens.minFieldWidth)
        assertEquals(212.dp, touchFieldWidth(360.dp, controls = 2))
    }

    @Test
    fun theCanvasTouchBarAt360OffersVoiceModeInThePlusSheet() = runComposeUiTest {
        var voice by mutableStateOf(false)
        var handle: VoiceModeHandle? = null
        showComposer(360.dp, LettaInput.Touch, ChatSurfaceMode.Docked, VoiceOptions(shown = { voice }, onHandle = { handle = it }))
        val sendBefore = bounds(ComposerTestTags.SEND_SLOT)
        voice = true
        waitForIdle()
        onNodeWithTag(VoiceModeTags.BUTTON).assertDoesNotExist()
        assertEquals(sendBefore, bounds(ComposerTestTags.SEND_SLOT), "Send keeps its bounds")
        onNodeWithTag(ComposerTestTags.TOUCH_PLUS).performClick()
        waitForIdle()
        onNodeWithText("Voice conversation").assertExists().performClick()
        waitForState({ handle }, VoiceModeState.Listening)
    }

    @Test
    fun voiceLivesInsideTheTouchBarAndTypingDoesNotStopTheCall() = runComposeUiTest {
        var handle: VoiceModeHandle? = null
        showComposer(360.dp, LettaInput.Touch, voice = VoiceOptions(onHandle = { handle = it }))
        onNodeWithTag(VoiceModeTags.CARD).assertDoesNotExist()

        onNodeWithTag(VoiceModeTags.BUTTON).performClick()
        waitForState({ handle }, VoiceModeState.Listening)
        waitUntilExactlyOneExists(hasTestTag(VoiceModeTags.CARD), timeoutMillis = 5_000)
        waitForIdle()
        onNodeWithTag(VoiceModeTags.CARD).assertExists()
        val card = bounds(VoiceModeTags.CARD)
        val controls = bounds(VoiceStripTags.CONTROLS)
        val bar = bounds(ComposerTestTags.TOUCH_BAR)
        assertTrue(bar.contains(card), "call controls stay inside the composer")
        assertTrue(controls.bottom - controls.top <= 72.dp, "call controls should occupy a single row")
        onNodeWithTag("voice-type").assertDoesNotExist()
        onNodeWithTag(ComposerTestTags.INPUT).assertIsNotFocused()
        onNodeWithTag(VoiceModeTags.BUTTON).assertDoesNotExist()
        onNodeWithTag("voice-input-target").performClick()
        onNodeWithTag(ComposerTestTags.INPUT).assertIsFocused()
        onNodeWithTag(VoiceModeTags.CARD_MIC).assertExists()
        onNodeWithTag(VoiceModeTags.CARD_SPEAKER_MUTE).assertExists()
        onNodeWithTag("voice-input-target").performClick()
        onNodeWithTag(ComposerTestTags.INPUT).assertIsFocused()
        assertEquals(bar, bounds(ComposerTestTags.TOUCH_BAR))
        assertEquals(listOf("CASCADE"), startedPipelines.toList())
        onNodeWithTag(VoiceModeTags.CARD_END)
            .assertContentDescriptionEquals("End voice conversation")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .performClick()
        waitForState({ handle }, VoiceModeState.Off)
        waitForIdle()
        onNodeWithTag(VoiceModeTags.CARD).assertDoesNotExist()
    }

    @Test
    fun touchVoiceFocusPreservesTheDraftThroughKeyboardDismissalAndPipelineChanges() = runComposeUiTest {
        var handle: VoiceModeHandle? = null
        showComposer(360.dp, LettaInput.Touch, voice = VoiceOptions(onHandle = { handle = it }, live = true))
        onNodeWithTag(VoiceModeTags.BUTTON).performClick()
        waitForState({ handle }, VoiceModeState.Listening)
        onNodeWithTag("voice-input-target").performClick()
        onNodeWithTag(ComposerTestTags.INPUT).assertIsFocused()
        onNodeWithTag(ComposerTestTags.INPUT).assertTextEquals("ready")
        assertEquals("ready", composer.text)

        // Losing focus is the keyboard-dismissal seam; it must not replace the session-owned draft.
        composer = composer.copy(text = "keep this draft", canSend = true)
        waitForIdle()
        onNodeWithTag("voice-input-target").performClick()
        onNodeWithTag(ComposerTestTags.INPUT).assertIsFocused()
        onNodeWithTag(ComposerTestTags.INPUT).assertTextEquals("keep this draft")
        assertEquals("keep this draft", composer.text)

        onNodeWithTag("voice-options").performClick()
        onNodeWithTag("voice-pipeline-HOST_TRIAGE").performClick()
        waitUntil(timeoutMillis = 5_000) { startedPipelines.lastOrNull() == "HOST_TRIAGE" }
        onNodeWithTag(ComposerTestTags.INPUT).assertTextEquals("keep this draft")
        assertEquals("keep this draft", composer.text)
        assertEquals(VoiceModeState.Listening, handle!!.controller.state.value)
    }

    /**
     * The real wiring: an ear's live partial (the desktop server ear sends one per stretch of voiced
     * audio) goes through the loop and the controller to the voice card, which shows the words as
     * they are heard, in its body.
     */
    @Test
    fun anEarsLivePartialReachesTheVoiceCard() = runComposeUiTest {
        var handle: VoiceModeHandle? = null
        showComposer(1200.dp, LettaInput.Pointer, voice = VoiceOptions(onHandle = { handle = it }, ear = { PartialEar(HEARD) }))
        onNodeWithTag(VoiceModeTags.BUTTON).performClick()
        waitUntil(timeoutMillis = 5_000) { handle?.controller?.partialTranscript?.value?.value == HEARD }
        waitForIdle()
        onNodeWithTag(VoiceModeTags.CARD_BODY, useUnmergedTree = true).assertTextEquals(HEARD)
        onNodeWithTag(VoiceModeTags.CARD_CAPTION, useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun aTapTurnsVoiceModeOnAndTheCardsEndTurnsItOff() = runComposeUiTest {
        var handle: VoiceModeHandle? = null
        showComposer(360.dp, LettaInput.Touch, voice = VoiceOptions(onHandle = { handle = it }))
        onNodeWithTag(VoiceModeTags.BUTTON)
            .assertContentDescriptionEquals("Start voice conversation")
            .assert(stateDescription("Off"))
        onNodeWithTag(VoiceModeTags.STRIP).assertDoesNotExist()

        onNodeWithTag(VoiceModeTags.BUTTON).performClick()
        waitForState({ handle }, VoiceModeState.Listening)
        waitForIdle()
        // Running, the voice card holds the controls and the glow: the bar's button steps aside.
        onNodeWithTag(VoiceModeTags.BUTTON).assertDoesNotExist()
        onNodeWithTag(VoiceModeTags.CARD, useUnmergedTree = true)
            .assert(SemanticsMatcher.expectValue(VoiceOutlineRoleKey, VoiceGlowRole.You))

        onNodeWithTag(VoiceModeTags.CARD_END).performClick()
        waitForState({ handle }, VoiceModeState.Off)
        waitForIdle()
        onNodeWithTag(VoiceModeTags.STRIP).assertDoesNotExist()
        onNodeWithTag(VoiceModeTags.BUTTON).assertContentDescriptionEquals("Start voice conversation")
    }

    @Test
    fun liveCapabilityDoesNotBypassCascadeAndTheCardSwitchesPipelines() = runComposeUiTest {
        var handle: VoiceModeHandle? = null
        showComposer(360.dp, LettaInput.Touch, voice = VoiceOptions(onHandle = { handle = it }, live = true))
        onNodeWithTag(VoiceModeTags.BUTTON).performClick()
        waitForState({ handle }, VoiceModeState.Listening)
        waitUntilExactlyOneExists(hasTestTag("voice-options"), timeoutMillis = 5_000)
        onNodeWithTag("voice-pipeline-HOST_TRIAGE").assertDoesNotExist()
        onNodeWithTag("voice-options").performClick()
        onNodeWithTag("voice-pipeline-HOST_TRIAGE").performClick()
        waitUntil(timeoutMillis = 5_000) { startedPipelines.lastOrNull() == "HOST_TRIAGE" }
        waitForState({ handle }, VoiceModeState.Listening)
        onNodeWithTag("voice-options").performClick()
        onNodeWithTag("voice-pipeline-CASCADE").performClick()
        waitUntil(timeoutMillis = 5_000) { startedPipelines.lastOrNull() == "CASCADE" }
        waitForState({ handle }, VoiceModeState.Listening)
        assertEquals(listOf("CASCADE", "HOST_TRIAGE", "CASCADE"), startedPipelines.toList())
    }

    @Test
    fun theComposerNoLongerAcceptsADictationButton() = runComposeUiTest {
        showComposer(360.dp, LettaInput.Touch)
        assertTrue(ChatSurfacePlatform::class.java.methods.none { it.name == "getVoiceInput" })
        onNodeWithTag("composer-touch-voice").assertDoesNotExist()
    }

    @Test
    fun lateStopTapIsIgnoredOnTouch() = lateStopTap(Layout.Touch)

    @Test
    fun lateStopTapIsIgnoredOnDockedTouch() = lateStopTap(Layout.TouchDocked)

    @Test
    fun lateStopTapIsIgnoredOnWidePointer() = lateStopTap(Layout.Card)

    @Test
    fun lateStopTapIsIgnoredOnDockedPointer() = lateStopTap(Layout.Docked)

    private fun lateStopTap(layout: Layout) = runComposeUiTest {
        composer = drafted.copy(text = "")
        chatStop = ChatStop.Stopping
        showComposer(760.dp, layout.style, layout.mode, VoiceOptions(configured = false))
        onNodeWithTag(ComposerTestTags.STOP).assertExists()
        runOnIdle { chatStop = ChatStop.Hidden }
        waitForIdle()
        assertVoiceTapIgnored()
        pressTime = 699
        assertVoiceTapIgnored()
        // A second disappearance starts a fresh window.
        runOnIdle { chatStop = ChatStop.Stopping }
        onNodeWithTag(ComposerTestTags.STOP).assertExists()
        runOnIdle { chatStop = ChatStop.Hidden }
        waitForIdle()
        pressTime = 1398
        assertVoiceTapIgnored()
        pressTime = 1399
        onNodeWithTag(VoiceModeTags.BUTTON).performClick()
        onNodeWithText("voice setup pane").assertExists()
    }

    private fun ComposeUiTest.assertVoiceTapIgnored() {
        onNodeWithTag(VoiceModeTags.BUTTON).performClick()
        onNodeWithText("voice setup pane").assertDoesNotExist()
    }

    @Test
    fun withoutASetupATapOpensTheVoiceSettingsAndStartsNothing() = runComposeUiTest {
        var handle: VoiceModeHandle? = null
        showComposer(360.dp, LettaInput.Touch, voice = VoiceOptions(configured = false, onHandle = { handle = it }))
        onNodeWithTag(VoiceModeTags.BUTTON).performClick()
        waitForIdle()
        onNodeWithText("voice setup pane").assertExists()
        onNodeWithText("Voice mode needs a speech server and your consent.").assertExists()
        onNodeWithTag(VoiceModeTags.BUTTON).assert(stateDescription("Needs setup"))
        assertFalse(handle!!.controller.state.value.active)
    }

    @Test
    fun missingSetupFromChatNavigatesToProvidersVoicePage() = runComposeUiTest {
        val workspace = ShellWorkspaceState(ShellDestination.Chat())
        val destination = VoiceProviderDestination(ShellWorkspaceNavigator(workspace, SessionShellChatPort()))
        val access = VoiceSetupAccess(VoiceSetupStore(InMemorySecureSettingsStore(), InMemorySecureSettingsStore())) { null }
        val actions = ProviderSettingsActions(
            management = ProviderManagementActions(
                onRefresh = {}, onQueryChange = {}, onFilterChange = {}, onToggleExpanded = {}, onExposedChange = {},
                onProviderExposedChange = { _, _ -> }, onConnect = {}, onDisconnect = {},
                form = ProviderFormActions(onChange = {}, onSubmit = {}, onDismiss = {}),
                onConfirmDisconnect = {}, onDismissDisconnect = {},
            ),
            onOpenSignIn = {}, onCheckSignIn = {}, onDismissSignIn = {}, onEdit = {},
        )
        setContent {
            val handle = rememberVoice(configured = false, ear = { QuietEar() }, live = false)
            MaterialTheme {
                CompositionLocalProvider(
                    LocalVoiceMode provides handle,
                    LocalVoiceSetup provides access,
                    LocalVoiceSetupPane provides { _ -> Text("voice setup pane") },
                    LocalVoiceProviderPage provides { modifier -> VoiceProviderPage(access, modifier) },
                    LocalOpenVoiceSettings provides destination::open,
                ) {
                    if (workspace.page is ShellDestination.Providers) {
                        val initial = remember { destination.takeInitialPage() }
                        ProviderSettingsPane(ProviderManagementState(), actions, pages = ProviderSettingsPages(initial))
                    } else {
                        ChatComposerPanel(ComposerInputs(composer = composer, actions = RecordingChatActions()))
                        VoiceSetupPaneHost(handle)
                    }
                }
            }
        }
        onNodeWithTag(VoiceModeTags.BUTTON).performClick()
        onNodeWithTag(ProviderSettingsTags.VOICE_BACK).assertExists()
        onNodeWithTag("settings-row-voice-url").assertExists()
        onNodeWithText("voice setup pane").assertDoesNotExist()
        onNodeWithTag(ProviderSettingsTags.VOICE_BACK).performClick()
        onNodeWithTag(ProviderSettingsTags.CARD_PREFIX + "voice").assertExists()
    }

    @Test
    fun providerRequestsAreNotConsumedByRecomposition() {
        val workspace = ShellWorkspaceState()
        fun rebound() = VoiceProviderDestination(ShellWorkspaceNavigator(workspace, SessionShellChatPort()))
        rebound().openKeys()
        repeat(2) { assertEquals("API_KEYS", rebound().takeInitialPage().name) }
        rebound().open()
        repeat(2) { assertEquals("VOICE", rebound().takeInitialPage().name) }
    }

    private fun stateDescription(text: String): SemanticsMatcher =
        SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, text)

    private companion object {
        const val HEARD = "can you hear me now"
        val PageHeight = 900.dp
    }
}

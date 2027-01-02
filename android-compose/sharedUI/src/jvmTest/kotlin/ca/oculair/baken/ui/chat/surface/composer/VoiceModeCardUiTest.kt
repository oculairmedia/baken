@file:OptIn(ExperimentalTestApi::class)

package ca.oculair.baken.ui.chat.surface.composer

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import ca.oculair.baken.data.storage.InMemorySecureSettingsStore
import ca.oculair.baken.data.voice.VoiceErrorCode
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
import ca.oculair.baken.data.voice.session.MicrophoneAccess
import ca.oculair.baken.data.voice.session.VoiceChatSessions
import ca.oculair.baken.data.voice.session.VoiceEngineFactory
import ca.oculair.baken.data.voice.session.VoiceEngineSet
import ca.oculair.baken.data.voice.session.VoiceModeController
import ca.oculair.baken.data.voice.session.VoiceModeState
import ca.oculair.baken.data.voice.session.VoiceSetupStore
import ca.oculair.baken.ui.chat.voice.VoiceCardFeed
import ca.oculair.baken.ui.chat.voice.VoiceCardSpeed
import ca.oculair.baken.ui.chat.voice.VoiceCardSwitch
import ca.oculair.baken.ui.chat.voice.VoiceCardConversation
import ca.oculair.baken.ui.chat.voice.VoiceModeHandle
import ca.oculair.baken.ui.chat.voice.VoiceModeTags
import ca.oculair.baken.data.voice.endpoint.SpeechSpeed
import ca.oculair.baken.data.voice.output.SpokenSegment
import ca.oculair.baken.ui.theme.LocalReducedMotion
import ca.oculair.baken.ui.theme.tokens.LettaControlTokens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import ca.oculair.baken.data.voice.session.words.LiveCallWords
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Engines that never run: the handle's state, words and feed are pinned by the test. */
internal object CardQuietEngines : VoiceEar, VoiceMouth, VoiceResponder {
    override fun listen(): Flow<VoiceEarEvent> = emptyFlow()

    override fun commitTurn() = Unit

    override val events: Flow<VoiceMouthEvent> = emptyFlow()

    override fun speak(segment: SpeechSegment) = Unit

    override fun flush() = Unit

    override suspend fun stop() = Unit

    override fun respond(utterance: VoiceUtterance): VoiceReply = error("no turn is taken in these tests")
}

/** A feed the test drives: its clock, the reply's pieces, and every control, each recording what was set. */
internal class FakeVoiceCardFeed(var clock: Long = 0L, controls: Boolean = true) : VoiceCardFeed {
    val micMuted = MutableStateFlow(false)
    val speakerMuted = MutableStateFlow(false)
    val speedValue = MutableStateFlow(SpeechSpeed.Normal)
    override val spokenSegments = MutableStateFlow<List<SpokenSegment>>(emptyList())
    override val microphoneMute: VoiceCardSwitch? = VoiceCardSwitch(micMuted) { micMuted.value = it }.takeIf { controls }
    override val speakerMute: VoiceCardSwitch? = VoiceCardSwitch(speakerMuted) { speakerMuted.value = it }.takeIf { controls }
    override val speed: VoiceCardSpeed? = VoiceCardSpeed(speedValue, { speedValue.value = it }).takeIf { controls }

    override fun now(): Long = clock
}

/**
 * The voice card: each running state's speaker and body (the person's words, the agent thinking,
 * the reply, a failed utterance with Retry), the turn timer, the reply lit as it is spoken (a piece at
 * a time under reduced motion), its labelled controls (mutes, speed, fold), and its header on one
 * line on a wide card, on two on a narrow one.
 */
class VoiceModeCardUiTest {
    @Test
    fun missingChatContextIsAnnouncedWhileTheCallCanContinue() = runComposeUiTest {
        val missing = MutableStateFlow(false)
        val warning = hasText("This call started without the chat context. You can still talk.")
        setContent { MaterialTheme { VoiceContextNotice(missing) } }
        onNode(warning).assertDoesNotExist()
        runOnIdle { missing.value = true }
        onNode(warning).assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        runOnIdle { missing.value = false }
        onNode(warning).assertDoesNotExist()
    }

    private val state = MutableStateFlow<VoiceModeState>(VoiceModeState.Listening)
    private val words = MutableStateFlow<VoiceText?>(null)
    private val liveWords = MutableStateFlow<LiveCallWords?>(null)
    private var reply by mutableStateOf<String?>(null)


    @Composable
    private fun rememberHandle(feed: VoiceCardFeed): VoiceModeHandle {
        val scope = rememberCoroutineScope()
        return remember {
            val engines = VoiceEngineFactory {
                VoiceEngineSet(VoiceEngines(CardQuietEngines, CardQuietEngines, CardQuietEngines)) {}
            }
            val controller = VoiceModeController(
                VoiceChatSessions { null },
                VoiceSetupStore(InMemorySecureSettingsStore(), null),
                engines,
                MicrophoneAccess.Granted,
                VoiceLoopRuntime(scope, Dispatchers.Default),
            )
            VoiceModeHandle(controller, state = state, partialTranscript = words, cardFeed = feed, liveWords = liveWords)
        }
    }

    private fun ComposeUiTest.showCard(feed: VoiceCardFeed, width: Dp = 760.dp, reducedMotion: Boolean = false) = setContent {
        val handle = rememberHandle(feed)
        MaterialTheme {
            CompositionLocalProvider(LocalReducedMotion provides reducedMotion) {
                Box(Modifier.width(width)) {
                    VoiceModeCard(handle, VoiceCardConversation("Scout", reply), seamGlow = { Color.Transparent })
                }
            }
        }
    }

    private fun ComposeUiTest.inCard(text: String) =
        onNode(hasText(text) and hasAnyAncestor(hasTestTag(VoiceModeTags.CARD)), useUnmergedTree = true)

    private fun ComposeUiTest.bounds(tag: String): DpRect = onNodeWithTag(tag, useUnmergedTree = true).getUnclippedBoundsInRoot()

    /** Two frames: one for the card's clock to read the feed, one for what it shows to recompose. */
    private fun ComposeUiTest.frame() {
        repeat(2) { mainClock.advanceTimeByFrame() }
        waitForIdle()
    }

    @Test
    fun assistantCaptionSurvivesAudioDrainMidResponse() = runComposeUiTest {
        val caption = VoiceText("The time in Lisbon is")
        val heard = VoiceText("what time is it")
        words.value = heard
        liveWords.value = LiveCallWords(caption, heard, awaitingTranscript = false)
        state.value = VoiceModeState.Speaking
        showCard(FakeVoiceCardFeed())
        inCard(caption.value).assertExists()

        // The player drains while the host response is still active.
        state.value = VoiceModeState.WaitingForReply
        inCard(caption.value).assertExists()
        inCard(heard.value).assertDoesNotExist()

        // SpeechStarted clears the caption; SpeechStopped awaits the next transcript.
        liveWords.value = LiveCallWords(null, null, awaitingTranscript = true)
        words.value = null
        inCard(caption.value).assertDoesNotExist()
        onNodeWithTag(VoiceModeTags.CARD_CAPTION, useUnmergedTree = true).assertExists()
    }

    @Test
    fun backToListeningAfterTheReplyShowsOnlyTheHeaderStatus() = runComposeUiTest {
        val heard = VoiceText("hello there")
        val caption = VoiceText("Hi, how can I help?")
        words.value = heard
        liveWords.value = LiveCallWords(null, heard, awaitingTranscript = false)
        state.value = VoiceModeState.WaitingForReply
        showCard(FakeVoiceCardFeed())
        inCard(heard.value).assertExists()

        liveWords.value = LiveCallWords(caption, heard, awaitingTranscript = false)
        state.value = VoiceModeState.Speaking
        inCard(caption.value).assertExists()

        // The controller publishes no finished-turn words once the call listens again.
        words.value = null
        liveWords.value = LiveCallWords(caption, null, awaitingTranscript = false)
        state.value = VoiceModeState.Listening
        waitForIdle()
        inCard(heard.value).assertDoesNotExist()
        onNodeWithTag(VoiceModeTags.CARD_STATUS, useUnmergedTree = true).assert(hasText("Listening"))
        onNodeWithTag(VoiceModeTags.CARD_CAPTION, useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun withTheMicrophoneOffTheBarSaysSoInPlaceOfListening() = runComposeUiTest {
        val feed = FakeVoiceCardFeed()
        showCard(feed)
        waitForIdle()
        onNodeWithTag(VoiceModeTags.CARD_STATUS, useUnmergedTree = true).assert(hasText("Listening"))
        feed.micMuted.value = true
        frame()
        onNodeWithTag(VoiceModeTags.CARD_STATUS, useUnmergedTree = true).assert(hasText("Microphone off"))
        state.value = VoiceModeState.WaitingForReply
        frame()
        onNodeWithTag(VoiceModeTags.CARD_STATUS, useUnmergedTree = true).assert(hasText("Thinking…"))
    }

    @Test
    fun eachRunningStateShowsWhoseTurnItIsAndWhatTheyAreSaying() = runComposeUiTest {
        showCard(FakeVoiceCardFeed())
        waitForIdle()
        onNodeWithTag(VoiceModeTags.CARD_SPEAKER, useUnmergedTree = true).assert(hasText("You"))
        // The header already says Listening; the body waits for actual words.
        onNodeWithTag(VoiceModeTags.CARD_STATUS, useUnmergedTree = true).assert(hasText("Listening"))
        onNodeWithTag(VoiceModeTags.CARD_CAPTION, useUnmergedTree = true).assertDoesNotExist()
        onNodeWithTag(VoiceModeTags.CARD_BODY, useUnmergedTree = true).assertDoesNotExist()

        state.value = VoiceModeState.Hearing
        words.value = VoiceText("what time is it in Lisbon")
        waitForIdle()
        inCard("what time is it in Lisbon").assertExists()
        onNodeWithTag(VoiceModeTags.CARD_STATUS, useUnmergedTree = true).assert(hasText("Hearing you"))

        state.value = VoiceModeState.WaitingForReply
        waitForIdle()
        onNodeWithTag(VoiceModeTags.CARD_SPEAKER, useUnmergedTree = true).assert(hasText("Scout"))
        onNodeWithTag(VoiceModeTags.CARD_STATUS, useUnmergedTree = true).assert(hasText("Thinking…"))
        // Ordinary chat already shows the submitted utterance.
        inCard("what time is it in Lisbon").assertDoesNotExist()

        reply = "It is just after nine in the evening there."
        state.value = VoiceModeState.Speaking
        waitForIdle()
        inCard("It is just after nine in the evening there.").assertDoesNotExist()
        onNodeWithTag(VoiceModeTags.CARD_BODY, useUnmergedTree = true).assertDoesNotExist()
        inCard("Speaking… — press to interrupt").assertDoesNotExist()
        onNodeWithTag(VoiceModeTags.CARD_INTERRUPT).assertContentDescriptionEquals("Stop speaking and listen")

        state.value = VoiceModeState.TurnFailed(VoiceErrorCode.TRANSCRIPTION_FAILED, retryable = true)
        waitForIdle()
        onNodeWithTag(VoiceModeTags.CARD_SPEAKER, useUnmergedTree = true).assert(hasText("You"))
        onNodeWithTag(VoiceModeTags.CARD_ACTION).assert(hasText("Retry"))

        state.value = VoiceModeState.Off
        waitForIdle()
        onNodeWithTag(VoiceModeTags.CARD).assertDoesNotExist()
    }

    @Test
    fun theTimerCountsTheTurnAndStartsAgainWhenTheSpeakerChanges() = runComposeUiTest {
        val feed = FakeVoiceCardFeed(clock = 1_000)
        mainClock.autoAdvance = false
        showCard(feed)
        frame()
        // The timer is read as one phrase ("0:06 on this turn"), not as its bare digits.
        val timer = { onNodeWithTag(VoiceModeTags.CARD_TIMER, useUnmergedTree = true) }
        timer().assertContentDescriptionEquals("0:00 on this turn")
        feed.clock = 7_400
        frame()
        timer().assertContentDescriptionEquals("0:06 on this turn")
        state.value = VoiceModeState.Speaking
        frame()
        timer().assertContentDescriptionEquals("0:00 on this turn")
        feed.clock = 102_400
        frame()
        timer().assertContentDescriptionEquals("1:35 on this turn")
    }

    @Test
    fun theSwitchesAndTheSpeedAreLabelledControlsThatSetTheFeed() = runComposeUiTest {
        val feed = FakeVoiceCardFeed()
        showCard(feed, width = 1200.dp)
        waitForIdle()
        // Both read the same way: "Microphone" and "Read aloud", with the state on or off; on is the active one.
        onNodeWithTag(VoiceModeTags.CARD_MIC)
            .assertContentDescriptionEquals("Microphone")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.On))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "On"))
            .performClick()
        waitForIdle()
        assertTrue(feed.micMuted.value, "the microphone is switched off")
        onNodeWithTag(VoiceModeTags.CARD_MIC)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.Off))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Off"))
        onNodeWithTag(VoiceModeTags.CARD_SPEAKER_MUTE)
            .assertContentDescriptionEquals("Read aloud")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.On))
            .performClick()
        waitForIdle()
        assertTrue(feed.speakerMuted.value, "read aloud is switched off")
        onNodeWithTag(VoiceModeTags.CARD_SPEAKER_MUTE)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.Off))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Off"))
        onNodeWithTag(VoiceModeTags.CARD_MIC).performClick()
        waitForIdle()
        assertFalse(feed.micMuted.value, "the microphone is switched back on")
        onNodeWithTag(VoiceModeTags.CARD_MIC)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.On))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "On"))

        onNodeWithTag(VoiceModeTags.CARD_SPEED)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "1×"))
            .performClick()
        waitForIdle()
        onNodeWithTag("${VoiceModeTags.CARD_SPEED}-1.25").performClick()
        waitForIdle()
        assertEquals(1.25f, feed.speedValue.value.value)
        onNodeWithTag(VoiceModeTags.CARD_SPEED).assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "1.25×"))
    }

    @Test
    fun foldingLeavesTheHeaderLineAndUnfoldingBringsTheBodyBack() = runComposeUiTest {
        state.value = VoiceModeState.Hearing
        words.value = VoiceText("Show my notes")
        showCard(FakeVoiceCardFeed(), width = 360.dp)
        waitForIdle()
        onNodeWithTag(VoiceModeTags.CARD_BODY, useUnmergedTree = true).assert(hasText("Show my notes"))
        onNodeWithTag(VoiceModeTags.CARD_COLLAPSE).assertContentDescriptionEquals("Fold the voice card").performClick()
        waitForIdle()
        onNodeWithTag(VoiceModeTags.CARD_BODY, useUnmergedTree = true).assertDoesNotExist()
        onNodeWithTag(VoiceModeTags.CARD_MIC).assertDoesNotExist()
        onNodeWithTag(VoiceModeTags.CARD_END).assertExists()
        onNodeWithTag(VoiceModeTags.CARD_SPEAKER, useUnmergedTree = true).assertExists()
        onNodeWithTag(VoiceModeTags.CARD_COLLAPSE).assertContentDescriptionEquals("Unfold the voice card").performClick()
        waitForIdle()
        onNodeWithTag(VoiceModeTags.CARD_BODY, useUnmergedTree = true).assert(hasText("Show my notes"))
    }

    @Test
    fun withoutControlsFromTheControllerTheirButtonsAreLeftOut() = runComposeUiTest {
        showCard(FakeVoiceCardFeed(controls = false))
        waitForIdle()
        onNodeWithTag(VoiceModeTags.CARD_MIC).assertDoesNotExist()
        onNodeWithTag(VoiceModeTags.CARD_SPEAKER_MUTE).assertDoesNotExist()
        onNodeWithTag(VoiceModeTags.CARD_SPEED).assertDoesNotExist()
        onNodeWithTag(VoiceModeTags.CARD_END).assertExists()
        onNodeWithTag(VoiceModeTags.CARD_COLLAPSE).assertExists()
    }

    private fun headerHolds(width: Dp, oneLine: Boolean) = runComposeUiTest {
        showCard(FakeVoiceCardFeed(), width = width)
        waitForIdle()
        val where = "at $width"
        val card = bounds(VoiceModeTags.CARD)
        val speaker = bounds(VoiceModeTags.CARD_SPEAKER)
        val mic = bounds(VoiceModeTags.CARD_MIC)
        val end = bounds(VoiceModeTags.CARD_END)
        listOf(VoiceModeTags.CARD_SPEAKER, VoiceModeTags.CARD_MIC, VoiceModeTags.CARD_SPEED, VoiceModeTags.CARD_END).forEach { tag ->
            val part = bounds(tag)
            assertTrue(part.left >= card.left && part.right <= card.right + 1.dp, "$tag stays inside the card $where")
        }
        val speed = bounds(VoiceModeTags.CARD_SPEED)
        // End and the speed pill draw as tall as the round controls; their semantics may report the
        // platform's minimum touch target around them, never more.
        listOf(end, speed).forEach { pill ->
            val fits = pill.height in mic.height..LettaControlTokens.minTouchTarget
            assertTrue(fits, "a pill ${pill.height} sized with the round controls $where")
        }
        assertTrue(abs((mic.width - mic.height).value) < 1f, "the round controls are round: ${mic.width} x ${mic.height} $where")
        val centre = { rect: DpRect -> (rect.top + rect.bottom) / 2 }
        assertTrue(abs((centre(speed) - centre(mic)).value) < 2f, "the speed pill shares the round controls' line $where")
        assertTrue(abs((centre(end) - centre(speaker)).value) < 2f, "End shares the speaker's line $where")
        val sameLine = abs((centre(mic) - centre(speaker)).value) < 2f
        assertEquals(oneLine, sameLine, "the controls share the speaker's line: $oneLine $where")
        if (!oneLine) assertTrue(mic.top >= speaker.bottom, "on two lines the controls sit under the speaker $where")
    }

    @Test
    fun theHeaderTakesTwoLinesAt360() = headerHolds(360.dp, oneLine = false)

    @Test
    fun theHeaderIsOneLineAt700() = headerHolds(700.dp, oneLine = true)

    @Test
    fun theHeaderIsOneLineAt760() = headerHolds(760.dp, oneLine = true)

    @Test
    fun theHeaderIsOneLineAt1200() = headerHolds(1200.dp, oneLine = true)
}

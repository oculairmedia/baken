@file:OptIn(ExperimentalTestApi::class)

package ca.oculair.baken.ui.chat.surface.composer

import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.captureToImage
import ca.oculair.baken.data.presence.RunPhase
import ca.oculair.baken.ui.chat.render.ChatUiState
import ca.oculair.baken.ui.theme.tokens.LocalLettaReducedMotion
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import ca.oculair.baken.data.storage.InMemorySecureSettingsStore
import ca.oculair.baken.data.transport.appserver.AppServerPermissionMode
import ca.oculair.baken.data.voice.VoiceErrorCode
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
import ca.oculair.baken.data.voice.session.VoiceSetupGap
import ca.oculair.baken.data.voice.session.VoiceSetupStore
import ca.oculair.baken.ui.ambient.AmbientMotionStatus
import ca.oculair.baken.ui.ambient.AmbientVoice
import ca.oculair.baken.ui.ambient.AmbientVoiceRole
import ca.oculair.baken.ui.ambient.LocalAmbientVoice
import ca.oculair.baken.ui.chat.session.ChatComposerUiState
import ca.oculair.baken.ui.chat.session.ChatPermissionModeUiState
import ca.oculair.baken.ui.chat.surface.RecordingChatActions
import ca.oculair.baken.ui.chat.surface.ambient.AmbientGlowPlacement
import ca.oculair.baken.ui.chat.surface.ambient.CHAT_AMBIENT_GLOW_TAG
import ca.oculair.baken.ui.chat.surface.ambient.ChatAmbient
import ca.oculair.baken.ui.chat.surface.ambient.ChatPanelAmbientGlow
import ca.oculair.baken.ui.chat.voice.LocalVoiceMode
import ca.oculair.baken.ui.chat.voice.VoiceModeHandle
import ca.oculair.baken.ui.chat.voice.VoiceModeTags
import ca.oculair.baken.ui.host.LettaHost
import ca.oculair.baken.ui.host.LettaInput
import ca.oculair.baken.ui.host.LocalLettaHost
import ca.oculair.baken.ui.theme.LocalReducedMotion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** An ear for a controller that is never started: these tests pin voice mode's state instead. */
private class UnusedOutlineEar : VoiceEar {
    override fun listen(): Flow<VoiceEarEvent> = emptyFlow()

    override fun commitTurn() = Unit
}

private class UnusedOutlineMouth : VoiceMouth {
    override val events: Flow<VoiceMouthEvent> = emptyFlow()

    override fun speak(segment: SpeechSegment) = Unit

    override fun flush() = Unit

    override suspend fun stop() = Unit
}

private object UnusedOutlineResponder : VoiceResponder {
    override fun respond(utterance: VoiceUtterance): VoiceReply = error("no turn is taken in these tests")
}

/**
 * Voice mode around the prompt, with no surface of its own: turning it on and walking its states
 * moves nothing (the card or bar, the conversation, Send, the voice button, the field, the line under
 * the card), the field's placeholder says what it is doing until the person types, the prompt's
 * outline shows whose turn it is (the person's colour while hearing, the agent's while thinking and
 * speaking) without taking a click from the field, the buttons or the last row, failures use the
 * composer's notice with Retry or Set up, and reduced motion holds the outline still. At the phone,
 * tablet and desktop widths in both input idioms.
 */
class VoiceOutlineUiTest {
    /** With the microphone switched off both bars say "Microphone off" in place of "Listening", and show no live waveform. */
    @Test
    fun theMicrophoneOffStatusReplacesListeningOnBothBars() {
        for ((width, style) in listOf(360.dp to LettaInput.Touch, 1200.dp to LettaInput.Pointer)) {
            runComposeUiTest {
                val page = Page()
                showPage(width, style, page)
                waitForIdle()
                page.state.value = VoiceModeState.Listening
                waitForIdle()
                val base = Baseline("at $width ($style)", barTag(style), fixedTags(style), touch = style == LettaInput.Touch)
                assertStatus("Listening", base)
                val switch = checkNotNull(checkNotNull(page.handle).cardFeed.microphoneMute)
                switch.set(true)
                waitForIdle()
                assertStatus("Microphone off", base)
                switch.set(false)
                waitForIdle()
                assertStatus("Listening", base)
                page.state.value = VoiceModeState.Off
            }
        }
    }

    @Test
    fun smallWorkingOutlineUsesQuietShader() = runComposeUiTest {
        setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalReducedMotion provides true, LocalLettaReducedMotion provides true) {
                    Box(
                        Modifier.size(64.dp).testTag("small-outline-probe").background(Color.Black)
                            .composerOutline(RoundedCornerShape(8.dp), ChatUiState(runPhase = RunPhase.WORKING)),
                    )
                }
            }
        }
        val pixels = onNodeWithTag("small-outline-probe").captureToImage().toPixelMap()
        var energy = 0f
        for (y in 0 until pixels.height) for (x in 0 until pixels.width) {
            val c = pixels[x, y]
            energy += c.red + c.green + c.blue
        }
        assertTrue(energy < 353f, "small working shader energy: $energy")
    }

    @Test
    fun workingOutlineHasQuietBorderEnergy() = runComposeUiTest {
        var phase by mutableStateOf(RunPhase.WORKING)
        setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalReducedMotion provides true, LocalLettaReducedMotion provides true) {
                    Box(
                        Modifier.size(width = 240.dp, height = 100.dp).testTag("outline-probe")
                            .background(Color.Black)
                            .composerOutline(RoundedCornerShape(12.dp), ChatUiState(runPhase = phase)),
                    )
                }
            }
        }
        fun energy(): Float {
            val pixels = onNodeWithTag("outline-probe").captureToImage().toPixelMap()
            var total = 0f
            for (y in 0 until pixels.height) for (x in 0 until pixels.width) {
                if (inBorderBand(x, y, pixels.width, pixels.height)) {
                    val c = pixels[x, y]
                    total += c.red + c.green + c.blue
                }
            }
            return total
        }
        val working = energy()
        runOnIdle { phase = RunPhase.REASONING }
        waitForIdle()
        val thinking = energy()
        println("composer border energy: working=$working thinking=$thinking")
        assertTrue(working < 453f, "working border energy: $working")
        assertTrue(thinking > 1f, "thinking border must rise above pixel noise: $thinking")
        assertTrue(thinking < working, "thinking=$thinking should be lighter than working=$working")
    }

    private fun inBorderBand(x: Int, y: Int, width: Int, height: Int): Boolean =
        x < 20 || x >= width - 20 || y < 20 || y >= height - 20

    /** The running voice states, with the status the voice card's header shows and the colour its glow shows. */
    private val running: List<Triple<VoiceModeState, String, VoiceGlowRole>> = listOf(
        Triple(VoiceModeState.Listening, "Listening", VoiceGlowRole.You),
        Triple(VoiceModeState.Hearing, "Hearing you", VoiceGlowRole.You),
        Triple(VoiceModeState.WaitingForReply, "Thinking…", VoiceGlowRole.Agent),
        Triple(VoiceModeState.Speaking, "Speaking", VoiceGlowRole.Agent),
    )

    @Composable
    private fun rememberPinnedHandle(state: MutableStateFlow<VoiceModeState>): VoiceModeHandle {
        val scope = rememberCoroutineScope()
        return remember {
            val store = VoiceSetupStore(InMemorySecureSettingsStore(), InMemorySecureSettingsStore())
            val engines = VoiceEngineFactory {
                VoiceEngineSet(VoiceEngines(UnusedOutlineEar(), UnusedOutlineResponder, UnusedOutlineMouth())) {}
            }
            val controller = VoiceModeController(
                VoiceChatSessions { null },
                store,
                engines,
                MicrophoneAccess.Granted,
                VoiceLoopRuntime(scope, Dispatchers.Default),
            )
            VoiceModeHandle(controller, state = state, microphoneLevel = MutableStateFlow(0.4f), playbackLevel = MutableStateFlow(0.7f))
        }
    }

    /** What one page shows and lets the test change. */
    private class Page {
        val state = MutableStateFlow<VoiceModeState>(VoiceModeState.Off)
        var text by mutableStateOf("")
        var lastRowClicks by mutableIntStateOf(0)
        var handle: VoiceModeHandle? = null
    }

    /** A page [width] wide: a conversation (its last row clickable) above the composer, as the chat page lays them out. */
    private fun ComposeUiTest.showPage(width: Dp, style: LettaInput, page: Page, reducedMotion: Boolean = false) = setContent {
        val handle = rememberPinnedHandle(page.state).also { page.handle = it }
        MaterialTheme {
            CompositionLocalProvider(
                LocalLettaHost provides LettaHost(input = style),
                LocalVoiceMode provides handle,
                LocalReducedMotion provides reducedMotion,
            ) {
                Column(Modifier.width(width).height(PageHeight)) {
                    Box(Modifier.fillMaxWidth().weight(1f).testTag(TIMELINE), contentAlignment = Alignment.BottomCenter) {
                        Box(Modifier.fillMaxWidth().height(LastRowHeight).clickable { page.lastRowClicks++ }.testTag(LAST_ROW))
                    }
                    ChatComposerPanel(
                        ComposerInputs(
                            composer = ChatComposerUiState(
                                text = page.text,
                                canSend = page.text.isNotEmpty(),
                                permissionMode = ChatPermissionModeUiState(selected = AppServerPermissionMode.Unrestricted),
                            ),
                            actions = RecordingChatActions(),
                        ),
                    )
                }
            }
        }
    }

    /** [tag]'s bounds, or [Absent] while it is not shown (Send with no draft): absent then must stay absent. */
    private fun ComposeUiTest.bounds(tag: String): DpRect {
        if (onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isEmpty()) return Absent
        return onNodeWithTag(tag, useUnmergedTree = true).getUnclippedBoundsInRoot()
    }

    private fun <T> ComposeUiTest.semantic(tag: String, key: SemanticsPropertyKey<T>): T =
        onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().config[key]

    private fun barTag(style: LettaInput) = if (style == LettaInput.Touch) ComposerTestTags.TOUCH_BAR else ComposerTestTags.CARD

    /** The composer's fixed parts for [style]: the bar or card, Send, the voice button, the field, and the card's under line. */
    private fun fixedTags(style: LettaInput): List<String> = buildList {
        add(barTag(style))
        add(ComposerTestTags.SEND_SLOT)
        add(VoiceModeTags.BUTTON)
        add(ComposerTestTags.INPUT)
        if (style == LettaInput.Pointer) add(ComposerTestTags.PERMISSION_MODE_LINE)
    }

    /** Where the composer's fixed parts and the conversation sit with voice mode off, with and without text. */
    private class Baseline(val where: String, val bar: String, val fixed: List<String>, val touch: Boolean = false) {
        lateinit var off: Map<String, DpRect>
        lateinit var typedOff: Map<String, DpRect>
        lateinit var timeline: DpRect
    }

    /** Walks voice mode on through every state at [width] in [style]: bounds, placeholder, outline, clicks, notices. */
    private fun arrangementHolds(width: Dp, style: LettaInput) = runComposeUiTest {
        val page = Page()
        showPage(width, style, page)
        waitForIdle()
        val base = measureBaseline(page, Baseline("at $width ($style)", barTag(style), fixedTags(style), touch = style == LettaInput.Touch))
        assertEquals(VoiceGlowRole.Idle, semantic(base.bar, VoiceOutlineRoleKey), "no outline while voice mode is off ${base.where}")
        runningStatesHold(page, base)
        clicksGetThrough(page, base)
        failuresUseTheNotice(page, base)
        page.state.value = VoiceModeState.Off
        waitForIdle()
        onNodeWithTag(VoiceModeTags.STRIP).assertDoesNotExist()
        assertFixed(base, base.off, "once voice mode is off")
    }

    private fun ComposeUiTest.measureBaseline(page: Page, base: Baseline): Baseline {
        base.off = base.fixed.associateWith { bounds(it) }
        base.timeline = bounds(TIMELINE)
        // Typed text changes Send's own look (enabled), so with text the baseline is voice mode off with text.
        page.text = "typed"
        waitForIdle()
        base.typedOff = base.fixed.associateWith { bounds(it) }
        page.text = ""
        waitForIdle()
        return base
    }

    /**
     * Where the running call sits: with a pointer the card extends from the prompt, tucked under it;
     * on touch the call strip lives inside the prompt bar, which keeps its bottom edge and full width.
     */
    private fun ComposeUiTest.assertCallGeometry(card: DpRect, base: Baseline, where: String) {
        val off = base.off.getValue(base.bar)
        if (!base.touch) {
            assertEquals(off, bounds(base.bar), "the prompt keeps its bounds $where")
            return assertTucked(card, off, where)
        }
        val bar = bounds(base.bar)
        assertTrue(bar.contains(card), "the call strip stays inside the prompt $where")
        assertEquals(off.bottom, bar.bottom, "the prompt keeps its bottom edge $where")
        assertEquals(off.left to off.right, bar.left to bar.right, "the prompt keeps its width $where")
    }

    /** The status a running state shows: printed in the pointer card's header, announced on the touch waveform. */
    private fun ComposeUiTest.assertStatus(status: String, base: Baseline) {
        val node = onNodeWithTag(VoiceModeTags.CARD_STATUS, useUnmergedTree = true)
        if (base.touch) node.assert(hasContentDescription(status)) else node.assert(hasText(status))
    }

    /** [card] extends from [bar]: it starts above it, its bottom tucked under the bar's top, a little narrower. */
    private fun assertTucked(card: DpRect, bar: DpRect, where: String) {
        assertTrue(card.top < bar.top && card.bottom > bar.top, "the card's bottom tucks under the prompt $where")
        assertTrue(card.left > bar.left && card.right < bar.right, "the card is inset from the prompt's sides $where")
    }

    private fun ComposeUiTest.assertFixed(base: Baseline, expected: Map<String, DpRect>, context: String) =
        base.fixed.forEach { tag -> assertEquals(expected.getValue(tag), bounds(tag), "$tag keeps its bounds $context ${base.where}") }

    /**
     * Every running state keeps the prompt's bounds and docks the voice card above it (the conversation
     * gives up the card's height, never its top). The card owns voice mode's controls and glow while it
     * shows: the prompt's voice button and voice outline step aside, the card's header says what voice
     * mode is doing whether or not text is typed, and its edge glows in the speaker's colour.
     */
    private fun ComposeUiTest.runningStatesHold(page: Page, base: Baseline) {
        val roles = mutableMapOf<VoiceModeState, VoiceGlowRole>()
        for ((shown, status, role) in running) {
            page.text = ""
            page.state.value = shown
            waitForIdle()
            assertEquals(Absent, bounds(VoiceModeTags.BUTTON), "the card holds the voice controls while $shown ${base.where}")
            val card = bounds(VoiceModeTags.CARD)
            assertEquals(base.timeline.top, bounds(TIMELINE).top, "the conversation keeps its top while $shown ${base.where}")
            assertTrue(bounds(TIMELINE).bottom <= card.top, "the card docks below the conversation while $shown ${base.where}")
            assertCallGeometry(card, base, "while $shown ${base.where}")
            onNodeWithTag(VoiceModeTags.STRIP).assertDoesNotExist()
            assertStatus(status, base)
            val where = "while $shown ${base.where}"
            assertEquals(role, semantic(VoiceModeTags.CARD, VoiceOutlineRoleKey), "the card's glow $where")
            assertEquals(VoiceGlowRole.Idle, semantic(base.bar, VoiceOutlineRoleKey), "no voice outline on the prompt $where")
            roles[shown] = role

            page.text = "typed"
            waitForIdle()
            assertStatus(status, base)
            assertEquals(role, semantic(VoiceModeTags.CARD, VoiceOutlineRoleKey), "the card's glow once text is typed $where")
            if (!base.touch) {
                assertEquals(base.typedOff.getValue(base.bar), bounds(base.bar), "the prompt keeps its bounds with text $where")
            }
        }
        val hearing = roles[VoiceModeState.Hearing]
        assertNotEquals(hearing, roles[VoiceModeState.WaitingForReply], "hearing and thinking differ in colour ${base.where}")
        assertNotEquals(hearing, roles[VoiceModeState.Speaking], "hearing and speaking differ in colour ${base.where}")
    }

    /** The card and its glow only draw: the last row and the field still take their clicks. */
    private fun ComposeUiTest.clicksGetThrough(page: Page, base: Baseline) {
        page.state.value = VoiceModeState.Hearing
        page.text = ""
        waitForIdle()
        onNodeWithTag(LAST_ROW).performClick()
        waitForIdle()
        assertEquals(1, page.lastRowClicks, "the last row takes its click ${base.where}")
        onNodeWithTag(ComposerTestTags.INPUT).performClick()
        waitForIdle()
        onNodeWithTag(ComposerTestTags.INPUT).assertIsFocused()
    }

    /**
     * A failed utterance (voice mode listens on) shows in the voice card with its action; voice mode
     * stopping uses the composer's notice slot. Either way the prompt and its controls stay where they were.
     */
    private fun ComposeUiTest.failuresUseTheNotice(page: Page, base: Baseline) {
        failures.forEach { (shown, action, role) ->
            page.state.value = shown
            waitForIdle()
            val where = "while $shown ${base.where}"
            val inCard = shown.active
            val slot = if (inCard) VoiceModeTags.CARD else VoiceModeTags.STRIP
            val actionTag = if (inCard) VoiceModeTags.CARD_ACTION else VoiceModeTags.STRIP_ACTION
            onNodeWithTag(slot, useUnmergedTree = true).assertExists()
            onNodeWithTag(actionTag, useUnmergedTree = true).assertExists()
            onNodeWithText(action, useUnmergedTree = true).assertExists()
            assertEquals(role, semantic(slot.takeIf { inCard } ?: base.bar, VoiceOutlineRoleKey), "the glow $where")
            if (!(base.touch && inCard)) assertEquals(base.off.getValue(base.bar), bounds(base.bar), "the prompt keeps its bounds $where")
            assertEquals(base.timeline.top, bounds(TIMELINE).top, "the conversation keeps its top $where")
            if (inCard) {
                assertCallGeometry(bounds(slot), base, where)
            } else {
                assertTrue(bounds(slot).bottom <= base.off.getValue(base.bar).top, "the notice sits above the prompt $where")
            }
        }
        onNodeWithTag(VoiceModeTags.STRIP_CLOSE, useUnmergedTree = true).performClick()
        waitForIdle()
    }

    /** The failure states, with the notice action and outline role each shows. */
    private val failures: List<Triple<VoiceModeState, String, VoiceGlowRole>> = listOf(
        Triple(VoiceModeState.TurnFailed(VoiceErrorCode.TRANSCRIPTION_FAILED, retryable = true), "Retry", VoiceGlowRole.Error),
        Triple(VoiceModeState.Error(VoiceErrorCode.ENGINE_FAILED), "Retry", VoiceGlowRole.Error),
        Triple(VoiceModeState.NeedsSetup(VoiceSetupGap.NO_ENDPOINT), "Set up", VoiceGlowRole.Idle),
    )

    @Test
    fun theTouchArrangementHoldsAt360() = arrangementHolds(360.dp, LettaInput.Touch)

    @Test
    fun theTouchArrangementHoldsAt700() = arrangementHolds(700.dp, LettaInput.Touch)

    @Test
    fun theTouchArrangementHoldsAt760() = arrangementHolds(760.dp, LettaInput.Touch)

    @Test
    fun theTouchArrangementHoldsAt1200() = arrangementHolds(1200.dp, LettaInput.Touch)

    @Test
    fun thePointerArrangementHoldsAt360() = arrangementHolds(360.dp, LettaInput.Pointer)

    @Test
    fun thePointerArrangementHoldsAt700() = arrangementHolds(700.dp, LettaInput.Pointer)

    @Test
    fun thePointerArrangementHoldsAt760() = arrangementHolds(760.dp, LettaInput.Pointer)

    @Test
    fun thePointerArrangementHoldsAt1200() = arrangementHolds(1200.dp, LettaInput.Pointer)

    @Test
    fun theOutlineMovesWithAVoiceAndHoldsStillUnderReducedMotion() {
        listOf(false to true, true to false).forEach { (reduced, moves) ->
            runComposeUiTest {
                val page = Page()
                showPage(1200.dp, LettaInput.Pointer, page, reducedMotion = reduced)
                page.state.value = VoiceModeState.Hearing
                waitForIdle()
                assertEquals(VoiceGlowRole.You, semantic(VoiceModeTags.CARD, VoiceOutlineRoleKey))
                assertEquals(moves, semantic(VoiceModeTags.CARD, VoiceOutlineAnimatedKey), "reduced motion $reduced")
                page.state.value = VoiceModeState.WaitingForReply
                waitForIdle()
                assertFalse(semantic(VoiceModeTags.CARD, VoiceOutlineAnimatedKey), "the thinking glow holds still")
                page.state.value = VoiceModeState.Speaking
                waitForIdle()
                assertEquals(VoiceGlowRole.Agent, semantic(VoiceModeTags.CARD, VoiceOutlineRoleKey))
                val speakingMoves = semantic(VoiceModeTags.CARD, VoiceOutlineAnimatedKey)
                assertEquals(moves, speakingMoves, "the spoken reply moves the outline, reduced motion $reduced")
            }
        }
    }

    @Test
    fun theThinkingGlowFollowsAVoiceOnlyWhileGivenOne() = runComposeUiTest {
        var voice by mutableStateOf<AmbientVoice?>(null)
        setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalAmbientVoice provides voice) {
                    ChatPanelAmbientGlow(ChatAmbient(AmbientMotionStatus.Idle), AmbientGlowPlacement.Halo, Modifier.size(GlowSize))
                }
            }
        }
        waitForIdle()
        onNodeWithTag(CHAT_AMBIENT_GLOW_TAG).assertDoesNotExist()
        voice = AmbientVoice(AmbientVoiceRole.You, youTintArgb = AMBER, level = { 0.5f })
        waitForIdle()
        onNodeWithTag(CHAT_AMBIENT_GLOW_TAG).assertExists()
        voice = null
        waitForIdle()
        onNodeWithTag(CHAT_AMBIENT_GLOW_TAG).assertDoesNotExist()
    }

    @Test
    fun eachStatePicksItsColourRole() {
        assertEquals(VoiceGlowRole.You, voiceGlowRole(VoiceModeState.Listening))
        assertEquals(VoiceGlowRole.You, voiceGlowRole(VoiceModeState.Hearing))
        assertEquals(VoiceGlowRole.Agent, voiceGlowRole(VoiceModeState.WaitingForReply))
        assertEquals(VoiceGlowRole.Agent, voiceGlowRole(VoiceModeState.Speaking))
        assertEquals(VoiceGlowRole.Error, voiceGlowRole(VoiceModeState.Error(VoiceErrorCode.ENGINE_FAILED)))
        assertEquals(VoiceGlowRole.Idle, voiceGlowRole(VoiceModeState.NeedsSetup(VoiceSetupGap.NO_ENDPOINT)))
        assertEquals(VoiceGlowRole.Idle, voiceGlowRole(VoiceModeState.Off))
    }

    private companion object {
        val PageHeight = 900.dp
        val Absent = DpRect(0.dp, 0.dp, 0.dp, 0.dp)
        val LastRowHeight = 40.dp
        val GlowSize = 200.dp
        val AMBER: Int = 0xFFE0A458.toInt()
        const val TIMELINE = "voice-outline-test-timeline"
        const val LAST_ROW = "voice-outline-test-last-row"
    }
}

@file:OptIn(ExperimentalTestApi::class)

package ca.oculair.baken.ui.chat.surface.composer

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.onNodeWithText
import ca.oculair.baken.data.voice.VoiceErrorCode
import ca.oculair.baken.ui.chat.voice.LocalTestInstaller
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import ca.oculair.baken.data.model.UiMessage
import ca.oculair.baken.data.storage.InMemorySecureSettingsStore
import ca.oculair.baken.data.transport.appserver.AppServerPermissionMode
import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.loop.VoiceEngines
import ca.oculair.baken.data.voice.loop.VoiceLoopRuntime
import ca.oculair.baken.data.voice.session.MicrophoneAccess
import ca.oculair.baken.data.voice.session.VoiceChatSessions
import ca.oculair.baken.data.voice.session.VoiceEngineFactory
import ca.oculair.baken.data.voice.session.VoiceEngineSet
import ca.oculair.baken.data.voice.session.VoiceModeController
import ca.oculair.baken.data.voice.session.VoiceModeState
import ca.oculair.baken.data.voice.session.VoiceSetupStore
import ca.oculair.baken.ui.ambient.AmbientMotionStatus
import ca.oculair.baken.ui.chat.render.ChatUiState
import ca.oculair.baken.ui.chat.session.ChatComposerUiState
import ca.oculair.baken.ui.chat.session.ChatPermissionModeUiState
import ca.oculair.baken.ui.chat.surface.RecordingChatActions
import ca.oculair.baken.ui.chat.surface.ambient.AmbientGlowPlacement
import ca.oculair.baken.ui.chat.surface.ambient.ChatAmbient
import ca.oculair.baken.ui.chat.surface.ambient.ChatPanelAmbientGlow
import ca.oculair.baken.ui.chat.voice.LocalVoiceMode
import ca.oculair.baken.ui.chat.voice.VoiceModeHandle
import ca.oculair.baken.data.voice.output.SpokenSegment
import ca.oculair.baken.ui.host.LettaHost
import ca.oculair.baken.ui.host.ProvideLettaHost
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.theme.SharedMaterialTheme
import ca.oculair.baken.ui.ambient.LocalAmbientVoice
import ca.oculair.baken.ui.chat.surface.rememberAmbientVoice
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test

/**
 * The voice card docked above the composer, with the composer's voice outline and the page's ambient
 * glow behind (dot texture on), at the review widths (360, 700, 760, 1200 dp) in Dark and Light,
 * written to build/voice-card-render/ for review: the person being heard (their words live), the
 * agent thinking (their last words held) and speaking (its reply lit up to the spoken edge, the rest
 * dim). Neutral demo text only; no audio.
 */
class VoiceModeCardRenderTest {
    private enum class Scene { Idle, Listening, Thinking, Speaking, Permission, Recognition, Engine, Language, Failed }

    private val expected = mapOf(
            Scene.Permission to "Microphone access is off",
            Scene.Recognition to "No speech recognition is available",
            Scene.Engine to "No voice engine is installed",
            Scene.Language to "No voice is installed for this language",
            Scene.Failed to "Your phone couldn’t speak the reply",
        )

    @Test
    fun speakingOnPhone() {
        render(Scene.Speaking, 360, dark = true)
    }

    @Test
    fun theCardRendersAtEveryReviewWidthInBothThemes() {
        for (dark in listOf(true, false)) {
            for (width in WIDTHS) {
                val scenes = if (width == 360) Scene.entries else Scene.entries.takeWhile { it <= Scene.Speaking }
                for (scene in scenes) render(scene, width, dark)
            }
        }
    }

    private fun render(scene: Scene, width: Int, dark: Boolean) =
        runDesktopComposeUiTest(width = width, height = if (scene > Scene.Speaking) 780 else HEIGHT) {
        // The agent's turn starts at 0 (the card shows from there); its pieces play from then on.
        val feed = FakeVoiceCardFeed(clock = 0)
        feed.spokenSegments.value = REPLY
        val state = MutableStateFlow(
            when (scene) {
                Scene.Idle -> VoiceModeState.Listening
                Scene.Listening -> VoiceModeState.Hearing
                Scene.Thinking -> VoiceModeState.WaitingForReply
                Scene.Speaking -> VoiceModeState.Speaking
                Scene.Permission -> VoiceModeState.NeedsMicPermission
                Scene.Recognition -> VoiceModeState.Error(VoiceErrorCode.DEVICE_RECOGNITION)
                Scene.Engine -> VoiceModeState.TurnFailed(VoiceErrorCode.DEVICE_ENGINE, false)
                Scene.Language -> VoiceModeState.TurnFailed(VoiceErrorCode.DEVICE_LANGUAGE, false)
                Scene.Failed -> VoiceModeState.TurnFailed(VoiceErrorCode.DEVICE_SPEAKING, false)
            },
        )
        val words = MutableStateFlow(VoiceText(HEARD).takeIf { scene == Scene.Listening || scene == Scene.Thinking })
        val touch = width < LettaDimens.Pane.wideBreakpoint.value
        mainClock.autoAdvance = false
        setContent {
            val scope = rememberCoroutineScope()
            val handle = remember {
                val engines = VoiceEngineFactory { VoiceEngineSet(VoiceEngines(CardQuietEngines, CardQuietEngines, CardQuietEngines)) {} }
                val store = VoiceSetupStore(InMemorySecureSettingsStore(), null)
                val controller = VoiceModeController(
                    VoiceChatSessions { null },
                    store,
                    engines,
                    MicrophoneAccess.Granted,
                    // Never driven (the state is the test's): no coroutines on other threads to outlive the scene.
                    VoiceLoopRuntime(scope, Dispatchers.Unconfined),
                )
                VoiceModeHandle(
                    controller,
                    state = state,
                    microphoneLevel = MutableStateFlow(LEVEL),
                    playbackLevel = MutableStateFlow(LEVEL),
                    partialTranscript = words,
                    cardFeed = feed,
                    pipelineStore = store,
                )
            }
            CompositionLocalProvider(LocalTestInstaller provides {}) { ScenePage(handle, touch, dark) }
        }
        feed.clock = SPOKEN_AT
        // Twice: string resources load off the frame clock, and their first frame may show the last scene's words.
        // A few frames each, no more: while the voice glows follow a level every frame redraws the whole
        // page (shader glow included), so a long run of frames made a scene take tens of seconds.
        repeat(2) {
            repeat(FRAMES) { mainClock.advanceTimeByFrame() }
            waitForIdle()
        }
        expected[scene]?.let { onNodeWithText(it, substring = true).assertExists() }
        if (scene == Scene.Language) onNodeWithText("Download voice").assertExists()
        val name = "${scene.name.lowercase()}-$width-${if (dark) "dark" else "light"}.png"
        val file = File("build/voice-card-render").apply { mkdirs() }.resolve(name)
        ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", file)
    }

    /** The page: the ambient glow behind, the composer (and so the voice card) at the bottom. */
    @Composable
    private fun ScenePage(handle: VoiceModeHandle, touch: Boolean, dark: Boolean) {
        SharedMaterialTheme(darkTheme = dark) {
            ProvideLettaHost(if (touch) LettaHost.Touch else LettaHost.Pointer) {
                CompositionLocalProvider(LocalVoiceMode provides handle, LocalAmbientVoice provides rememberAmbientVoice(handle)) {
                    Surface(Modifier.fillMaxSize()) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                            ChatPanelAmbientGlow(
                                ChatAmbient(AmbientMotionStatus.Idle),
                                AmbientGlowPlacement.AboveComposer { COMPOSER_HEIGHT.dp },
                                Modifier.fillMaxSize(),
                            )
                            ChatComposerPanel(
                                ComposerInputs(
                                    composer = ChatComposerUiState(
                                        text = "",
                                        permissionMode = ChatPermissionModeUiState(selected = AppServerPermissionMode.Unrestricted),
                                    ),
                                    actions = RecordingChatActions(),
                                    uiState = ChatUiState(agentName = AGENT, messages = persistentListOf(REPLY_MESSAGE)),
                                ),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }
        }
    }

    private companion object {
        val WIDTHS = listOf(360, 700, 760, 1200)
        const val HEIGHT = 520
        /** Enough for the card's clock to read the feed and what it shows to recompose and draw. */
        const val FRAMES = 3
        const val COMPOSER_HEIGHT = 140
        const val LEVEL = 0.6f
        const val AGENT = "Scout"
        const val HEARD = "Can you help me tidy the release notes before Friday"

        /** Half way through the second piece. */
        const val SPOKEN_AT = 3_000L
        val REPLY = listOf(
            SpokenSegment(0, VoiceText("I can help refactor code,"), startedAtMs = 0, audioDurationMs = 2_000, finishedAtMs = 2_000),
            SpokenSegment(1, VoiceText("draft pull requests,"), startedAtMs = 2_000, audioDurationMs = 2_000, finishedAtMs = null),
        )
        val REPLY_MESSAGE = UiMessage(
            id = "reply",
            role = "assistant",
            content = "I can help refactor code, draft pull requests, or summarize long documents. Which one first?",
            timestamp = "2026-11-18T09:00:00Z",
        )
    }
}

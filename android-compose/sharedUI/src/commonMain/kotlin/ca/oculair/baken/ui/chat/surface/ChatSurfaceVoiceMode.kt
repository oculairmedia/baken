package ca.oculair.baken.ui.chat.surface

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.graphics.toArgb
import ca.oculair.baken.data.media.MediaPlaybackCoordinator
import ca.oculair.baken.data.voice.live.call.HostLiveVoiceCalls
import ca.oculair.baken.ui.chat.voice.liveVoiceCodec
import ca.oculair.baken.data.voice.loop.VoiceLoopRuntime
import ca.oculair.baken.data.voice.pipeline.factory.HostTriageEngineFactory
import ca.oculair.baken.data.voice.pipeline.wake.WakeStandbyHolder
import ca.oculair.baken.data.voice.session.EndpointVoiceEngineFactory
import ca.oculair.baken.data.voice.session.VoiceChatSessions
import ca.oculair.baken.data.voice.session.VoiceModeController
import ca.oculair.baken.data.voice.session.VoiceModeState
import ca.oculair.baken.ui.ambient.AmbientVoice
import ca.oculair.baken.ui.ambient.AmbientVoiceRole
import ca.oculair.baken.ui.ambient.LocalAmbientVoice
import ca.oculair.baken.ui.chat.surface.composer.voiceAgentColor
import ca.oculair.baken.ui.chat.surface.composer.voiceYouColor
import ca.oculair.baken.ui.chat.session.LiveCallTelemetry
import ca.oculair.baken.ui.chat.session.VoiceModeTelemetry
import ca.oculair.baken.ui.chat.voice.LocalVoiceSetup
import ca.oculair.baken.ui.chat.voice.VoiceModeHandle
import ca.oculair.baken.ui.chat.voice.newSpeechHttpEngine
import ca.oculair.baken.ui.chat.voice.rememberMicrophoneAccess
import ca.oculair.baken.ui.chat.voice.rememberVoiceAudio
import ca.oculair.baken.ui.host.DismissWhenOwnerStops
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch

/**
 * The chat page's voice mode over [sessions], or null where voice mode is not offered (no sessions,
 * no setup, the web). One controller per [sessions]: it shuts down, releasing the microphone and the
 * speaker, when the page leaves the composition (a window closing included) or [sessions] changes,
 * and stops when the page's owner stops (Android: the app goes to the background).
 */
@Composable
internal fun rememberVoiceMode(sessions: VoiceChatSessions?): VoiceModeHandle? {
    val setup = LocalVoiceSetup.current
    if (sessions == null || setup == null) return null
    val audio = rememberVoiceAudio() ?: return null
    val microphone = rememberMicrophoneAccess()
    val scope = rememberCoroutineScope()
    val handle = remember(sessions, setup, audio, microphone, scope) {
        // With an enrolled voice only that voice interrupts replies; its model opens in the background.
        val speaker = setup.speaker?.also { it.warm(scope) }
        val gate = { speaker?.gate(setup.store.setup.value.tuning.speakerThreshold) }
        val calls = setup.hostLink?.let { link -> liveVoiceCodec?.let { HostLiveVoiceCalls(link, audio, it, LiveCallTelemetry, gate) } }
        val runtime = VoiceLoopRuntime(scope, Dispatchers.Default)
        // The pipeline behind the one voice loop follows the stored setting; the wake phrase is opt-in.
        val wake = WakeStandbyHolder(setup.wakeWords, audio, scope)
        val cascade = EndpointVoiceEngineFactory(
            audio, { newSpeechHttpEngine(null) }, wake = wake::standby, liveCalls = calls,
            bargeInGate = { tuning -> speaker?.gate(tuning.speakerThreshold) },
        )
        val engines = HostTriageEngineFactory(
            cascade, audio, setup.hostTurns ?: ca.oculair.baken.data.voice.pipeline.factory.HostTurnAccess { null },
            wake::standby, wake.takeIf { setup.wakeWords != null }, { wake.standby()?.wakeModel() },
        )
        val controller = VoiceModeController(
            sessions,
            setup.store,
            engines,
            microphone,
            runtime,
            telemetrySink = VoiceModeTelemetry,
            shared = setup.shared,
        )
        VoiceModeHandle(
            controller,
            canCall = { calls?.available == true && !setup.store.phoneSpeech.value },
            pipelineStore = setup.store.takeIf { setup.hostTurns != null && setup.localListening.available },
        )
    }
    // The page's scope is still active here (it is forgotten after this effect); the teardown is
    // bounded by the loop's release budget and must outlive the page, so it is not its child.
    DisposableEffect(handle) { onDispose { scope.launch(NonCancellable) { handle.controller.shutdown() } } }
    androidx.compose.runtime.LaunchedEffect(handle) { handle.inkTrace.observe(handle, VoiceModeTelemetry) }
    DismissWhenOwnerStops { handle.controller.stop() }
    return handle
}

/**
 * The page's one-at-a-time media coordinator, yielding to voice mode: whatever the timeline plays
 * pauses, and Play does nothing, while voice mode hears the person or speaks the reply; it also pauses
 * when the page's owner stops (the app goes to the background). Media may play while voice mode only
 * listens.
 */
@Composable
internal fun rememberPageMediaPlayback(handle: VoiceModeHandle?): MediaPlaybackCoordinator {
    val coordinator = remember { MediaPlaybackCoordinator() }
    DismissWhenOwnerStops { coordinator.pauseAll() }
    if (handle != null) {
        LaunchedEffect(handle, coordinator) {
            try {
                handle.state.collect { state -> coordinator.hold(state == VoiceModeState.Speaking || state == VoiceModeState.Hearing) }
            } finally {
                coordinator.hold(false)
            }
        }
    }
    return coordinator
}

/**
 * Voice mode's drive for the page's ambient glows ([LocalAmbientVoice]): the person's cool tint and
 * the microphone level while listening and hearing, the agent's warm tint and the playback level
 * while speaking, both over the faint dot texture; null otherwise, so the glows follow the run exactly as without voice mode (the thinking
 * animation while waiting for the reply included). It changes only when the role does; the glows
 * read the level at draw time.
 */
@Composable
internal fun rememberAmbientVoice(handle: VoiceModeHandle?): AmbientVoice? {
    if (handle == null) return null
    val state by handle.state.collectAsState()
    val you = voiceYouColor().toArgb()
    val agent = voiceAgentColor().toArgb()
    val role = when (state) {
        VoiceModeState.Listening, VoiceModeState.Hearing -> AmbientVoiceRole.You
        VoiceModeState.Speaking -> AmbientVoiceRole.Agent
        else -> return null
    }
    return remember(handle, role, you, agent) {
        val level: () -> Float = if (role == AmbientVoiceRole.You) {
            { handle.microphoneLevel.value }
        } else {
            { handle.playbackLevel.value }
        }
        AmbientVoice(role, you, level, agentTintArgb = agent, dotGrid = AmbientVoice.VOICE_DOT_GRID)
    }
}

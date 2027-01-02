package ca.oculair.baken.ui.chat.voice

import androidx.compose.runtime.Composable
import ca.oculair.baken.data.voice.audio.desktop.DesktopVoiceAudio
import ca.oculair.baken.data.voice.session.MicrophoneAccess
import ca.oculair.baken.data.voice.audio.port.VoiceAudio
import ca.oculair.baken.data.voice.plugin.desktopPlugins
import androidx.compose.runtime.remember

/** The default Java Sound microphone and speaker. */
@Composable
internal actual fun rememberVoiceAudio(store: ca.oculair.baken.data.voice.session.VoiceSetupStore?): VoiceAudio? {
    if (store == null) return DesktopVoiceAudio
    return remember(store) {
        DeferredSpeechAudio(DesktopVoiceAudio, store) { desktopPlugins(store) }
    }
}

/** The desktop has no recording permission to ask for (the OS prompts a packaged app itself). */
@Composable
internal actual fun rememberMicrophoneAccess(): MicrophoneAccess = MicrophoneAccess.Granted

internal val LocalTestInstaller = androidx.compose.runtime.staticCompositionLocalOf<(() -> Unit)?> { null }
internal val LocalTestVoiceNetwork = androidx.compose.runtime.staticCompositionLocalOf<Boolean?> { null }

@Composable
internal actual fun voiceInstaller(): (() -> Unit)? = LocalTestInstaller.current

@Composable
internal actual fun phoneNetwork(): Boolean? = LocalTestVoiceNetwork.current

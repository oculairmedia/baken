package ca.oculair.baken.ui.chat.voice

import ca.oculair.baken.data.voice.audio.opus.OpusCodec
import ca.oculair.baken.data.voice.audio.opus.LiveOpusCodec

import androidx.compose.runtime.Composable
import ca.oculair.baken.data.voice.audio.desktop.DesktopVoiceAudio
import ca.oculair.baken.data.voice.endpoint.SpeechHttpEngines
import ca.oculair.baken.data.voice.session.MicrophoneAccess
import ca.oculair.baken.data.voice.audio.port.VoiceAudio
import ca.oculair.baken.data.voice.plugin.desktopPlugins
import androidx.compose.runtime.remember
import io.ktor.client.engine.HttpClientEngine
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

internal actual val voiceModeSupported: Boolean = true

internal actual val speechEndpointIoDispatcher: CoroutineDispatcher = Dispatchers.IO

internal actual fun newSpeechHttpEngine(target: String?): HttpClientEngine = SpeechHttpEngines.create(target)

/** The default Java Sound microphone and speaker. */
@Composable
internal actual fun rememberVoiceAudio(): VoiceAudio? {
    val store = LocalVoiceSetup.current?.store ?: return DesktopVoiceAudio
    return remember(store) {
        val catalog = desktopPlugins(store)
        object : VoiceAudio by catalog.audio(DesktopVoiceAudio) {
            override fun localRecognizer() = catalog.listener(DesktopVoiceAudio.localRecognizer())
        }
    }
}

/** The desktop has no recording permission to ask for (the OS prompts a packaged app itself). */
@Composable
internal actual fun rememberMicrophoneAccess(): MicrophoneAccess = MicrophoneAccess.Granted

internal actual val liveVoiceCodec: OpusCodec? = LiveOpusCodec

internal val LocalTestInstaller = androidx.compose.runtime.staticCompositionLocalOf<(() -> Unit)?> { null }
internal val LocalTestVoiceNetwork = androidx.compose.runtime.staticCompositionLocalOf<Boolean?> { null }

@Composable
internal actual fun voiceInstaller(): (() -> Unit)? = LocalTestInstaller.current

@Composable
internal actual fun phoneNetwork(): Boolean? = LocalTestVoiceNetwork.current

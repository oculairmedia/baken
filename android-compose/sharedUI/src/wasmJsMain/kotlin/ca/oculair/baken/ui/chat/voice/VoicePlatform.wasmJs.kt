package ca.oculair.baken.ui.chat.voice

import ca.oculair.baken.data.voice.audio.opus.OpusCodec

import androidx.compose.runtime.Composable
import ca.oculair.baken.data.voice.session.MicrophoneAccess
import ca.oculair.baken.data.voice.audio.port.VoiceAudio
import io.ktor.client.engine.HttpClientEngine
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/** Voice mode is not offered on the web yet: no button, no Voice settings. */
internal actual val voiceModeSupported: Boolean = false

internal actual val speechEndpointIoDispatcher: CoroutineDispatcher = Dispatchers.Default

internal actual fun newSpeechHttpEngine(target: String?): HttpClientEngine =
    throw UnsupportedOperationException("Voice mode is not offered on the web")

@Composable
internal actual fun rememberVoiceAudio(store: ca.oculair.baken.data.voice.session.VoiceSetupStore?): VoiceAudio? = null

@Composable
internal actual fun rememberMicrophoneAccess(): MicrophoneAccess = MicrophoneAccess.Granted

internal actual val liveVoiceCodec: OpusCodec? = null

@Composable
internal actual fun voiceInstaller(): (() -> Unit)? = null

@Composable
internal actual fun phoneNetwork(): Boolean? = null

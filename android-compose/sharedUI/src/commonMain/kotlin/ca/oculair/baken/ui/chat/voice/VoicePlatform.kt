package ca.oculair.baken.ui.chat.voice

import ca.oculair.baken.data.voice.audio.opus.OpusCodec

import androidx.compose.runtime.Composable
import ca.oculair.baken.data.voice.session.MicrophoneAccess
import ca.oculair.baken.data.voice.audio.port.VoiceAudio
import io.ktor.client.engine.HttpClientEngine
import kotlinx.coroutines.CoroutineDispatcher

/** Whether this platform offers voice mode: Android and the desktop do, the web does not (yet). */
internal expect val voiceModeSupported: Boolean

/** The dispatcher for settings requests that may synchronously resolve the OS proxy. */
internal expect val speechEndpointIoDispatcher: CoroutineDispatcher

/** A fresh HTTP engine for the speech server; only called where [voiceModeSupported]. */
internal expect fun newSpeechHttpEngine(target: String?): HttpClientEngine

/** The platform's microphone and speaker for voice mode, or null where voice mode is not offered. */
@Composable
internal fun rememberVoiceAudio(): VoiceAudio? = rememberVoiceAudio(LocalVoiceSetup.current?.store)

@Composable
internal expect fun rememberVoiceAudio(store: ca.oculair.baken.data.voice.session.VoiceSetupStore?): VoiceAudio?

/**
 * The recording permission: on Android the `RECORD_AUDIO` runtime permission, asked for through the
 * Activity Result API on the first press; elsewhere always granted.
 */
@Composable
internal expect fun rememberMicrophoneAccess(): MicrophoneAccess

internal expect val liveVoiceCodec: OpusCodec?

@Composable
internal expect fun voiceInstaller(): (() -> Unit)?

@Composable
internal expect fun phoneNetwork(): Boolean?

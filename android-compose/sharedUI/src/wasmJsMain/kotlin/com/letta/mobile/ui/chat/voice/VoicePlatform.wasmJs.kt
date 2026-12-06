package com.letta.mobile.ui.chat.voice

import com.letta.mobile.data.voice.audio.opus.OpusCodec

import androidx.compose.runtime.Composable
import com.letta.mobile.data.voice.session.MicrophoneAccess
import com.letta.mobile.data.voice.audio.port.VoiceAudio
import io.ktor.client.engine.HttpClientEngine
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/** Voice mode is not offered on the web yet: no button, no Voice settings. */
internal actual val voiceModeSupported: Boolean = false

internal actual val speechEndpointIoDispatcher: CoroutineDispatcher = Dispatchers.Default

internal actual fun newSpeechHttpEngine(target: String?): HttpClientEngine =
    throw UnsupportedOperationException("Voice mode is not offered on the web")

@Composable
internal actual fun rememberVoiceAudio(): VoiceAudio? = null

@Composable
internal actual fun rememberMicrophoneAccess(): MicrophoneAccess = MicrophoneAccess.Granted

internal actual val liveVoiceCodec: OpusCodec? = null

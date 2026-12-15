package com.letta.mobile.ui.chat.voice

import com.letta.mobile.data.voice.audio.opus.OpusCodec
import com.letta.mobile.data.voice.audio.opus.LiveOpusCodec

import androidx.compose.runtime.Composable
import com.letta.mobile.data.voice.audio.desktop.DesktopVoiceAudio
import com.letta.mobile.data.voice.endpoint.SpeechHttpEngines
import com.letta.mobile.data.voice.session.MicrophoneAccess
import com.letta.mobile.data.voice.audio.port.VoiceAudio
import io.ktor.client.engine.HttpClientEngine
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

internal actual val voiceModeSupported: Boolean = true

internal actual val speechEndpointIoDispatcher: CoroutineDispatcher = Dispatchers.IO

internal actual fun newSpeechHttpEngine(target: String?): HttpClientEngine = SpeechHttpEngines.create(target)

/** The default Java Sound microphone and speaker. */
@Composable
internal actual fun rememberVoiceAudio(): VoiceAudio? = DesktopVoiceAudio

/** The desktop has no recording permission to ask for (the OS prompts a packaged app itself). */
@Composable
internal actual fun rememberMicrophoneAccess(): MicrophoneAccess = MicrophoneAccess.Granted

internal actual val liveVoiceCodec: OpusCodec? = LiveOpusCodec

package ca.oculair.baken.ui.chat.voice

import ca.oculair.baken.data.voice.audio.opus.LiveOpusCodec
import ca.oculair.baken.data.voice.audio.opus.OpusCodec
import ca.oculair.baken.data.voice.endpoint.SpeechHttpEngines
import io.ktor.client.engine.HttpClientEngine
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

internal actual val voiceModeSupported: Boolean = true

internal actual val speechEndpointIoDispatcher: CoroutineDispatcher = Dispatchers.IO

internal actual fun newSpeechHttpEngine(target: String?): HttpClientEngine = SpeechHttpEngines.create(target)

internal actual val liveVoiceCodec: OpusCodec? = LiveOpusCodec

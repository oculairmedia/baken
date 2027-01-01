package ca.oculair.baken.data.voice.plugin

import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.audio.PcmChunk
import ca.oculair.baken.data.voice.audio.port.DeviceSpeech
import ca.oculair.baken.data.voice.endpoint.SpeechSpeed
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.takeWhile

/** Each cold stream owns its native handle and releases it in finally. */
internal class PluginSpeech(private val render: (VoiceText) -> Flow<PcmChunk>) : DeviceSpeech {
    private val closed = MutableStateFlow(false)

    override fun stream(text: VoiceText, speed: SpeechSpeed) = flow {
        check(!closed.value)
        emitAll(render(text).takeWhile { !closed.value })
    }

    override fun close() { closed.value = true }
}

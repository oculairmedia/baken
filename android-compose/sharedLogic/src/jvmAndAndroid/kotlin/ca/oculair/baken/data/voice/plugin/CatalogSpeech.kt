package ca.oculair.baken.data.voice.plugin

import ca.oculair.baken.data.voice.plugin.runtime.SessionFallback
import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.audio.port.DeviceSpeech
import ca.oculair.baken.data.voice.audio.port.VoiceAudio
import ca.oculair.baken.data.voice.endpoint.SpeechSpeed
import ca.oculair.baken.data.voice.endpoint.StreamingSpeechSynthesizer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach

/**
 * Retry only before the first PCM. Once playback has begun the listener hears the prefix,
 * then a cut, not a replay: there is no reliable word boundary for the remaining audio.
 * Post one notice and use the route's original voice starting with the next sentence.
 */
internal class CatalogSpeech(
    private val selected: DeviceSpeech,
    private val fallback: () -> DeviceSpeech?,
    private val notice: () -> Unit,
) : DeviceSpeech {
    private val handover = SessionFallback(selected::close, notice)
    private val original = lazy(fallback)

    override fun stream(text: VoiceText, speed: SpeechSpeed) = flow {
        if (handover.active) return@flow emitAll(checkNotNull(original.value).stream(text, speed))
        var started = false
        emitAll(selected.stream(text, speed).onEach { started = true }.catch { failure ->
            handover.enter()
            if (!started) emitAll((original.value ?: throw failure).stream(text, speed))
        })
    }

    override fun close() {
        if (!handover.active) selected.close()
        if (original.isInitialized()) original.value?.close()
    }
}

/** Decorate the existing audio port, leaving the default path lazy. */
internal class CatalogAudio(private val base: VoiceAudio, private val catalog: SpeechPlugins) : VoiceAudio by base {
    override val deviceSpeech get() = base.deviceSpeech || catalog.hasSpeaker
    override fun selectedSpeech(owner: CoroutineScope, server: StreamingSpeechSynthesizer): DeviceSpeech? =
        if (!catalog.hasSpeaker) null else catalog.openSpeaker(owner) { object : DeviceSpeech, StreamingSpeechSynthesizer by server {
            override fun close() = Unit
        } }

    override fun openSpeech(owner: CoroutineScope) = catalog.openSpeaker(owner) { base.openSpeech(owner) }
}

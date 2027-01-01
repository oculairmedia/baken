package ca.oculair.baken.data.voice.plugin

import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.audio.AudioFrameFormat
import ca.oculair.baken.data.voice.local.LocalRecognition
import ca.oculair.baken.data.voice.local.LocalRecognitionError
import ca.oculair.baken.data.voice.local.LocalRecognitionEvent as Event
import ca.oculair.baken.data.voice.local.LocalRecognitionRequest
import ca.oculair.baken.data.voice.local.LocalRecognizerSession
import ca.oculair.baken.data.voice.local.LocalSpeechAvailability
import ca.oculair.baken.data.voice.local.LocalSpeechRecognizer
import ca.oculair.baken.data.voice.vad.EnergySpeechDetector
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.takeWhile

/** One decoder per turn. Reads return null when there is no new result. */
internal interface NativeTurn : AutoCloseable {
    fun push(samples: ShortArray)
    fun partial(): VoiceText?
    fun finalText(): VoiceText?
    fun finish()
}

internal class Frame(val samples: ShortArray, val outputActive: Boolean = false)

internal class PluginRecognizer(
    private val claims: Claims,
    private val frames: () -> Flow<Frame>,
    private val create: (LocalRecognitionRequest) -> NativeTurn,
) : LocalSpeechRecognizer {
    override fun availability(language: String?) = LocalSpeechAvailability.ON_DEVICE

    override fun open(request: LocalRecognitionRequest) = object : LocalRecognizerSession {
        private val closed = MutableStateFlow(false)
        override fun close() { closed.value = true }
        override fun recognize(): LocalRecognition = Recognition(closed, claims, frames) { create(request) }
    }
}

private class Recognition(
    private val closed: MutableStateFlow<Boolean>,
    private val claims: Claims,
    private val frames: () -> Flow<Frame>,
    private val create: () -> NativeTurn,
) : LocalRecognition {
    private val stopping = MutableStateFlow(false)
    override fun finish() { stopping.value = true }

    override val events = flow<Event> {
        if (closed.value) return@flow
        create().use { turn ->
            emit(Event.Ready)
            val gate = SpeechGate(claims.externalVad)
            var result: VoiceText? = null
            frames().takeWhile { !closed.value && !stopping.value && gate.accept(it, turn) }
                .takeWhile {
                    result = turn.finalText()
                    result == null
                }.collect {
                    if (claims.partials) turn.partial()?.let { emit(Event.Partial(it)) }
                }
            if (closed.value) return@flow
            emit(Event.EndOfSpeech)
            val text = result ?: turn.run { finish(); finalText() }
            if (!closed.value) emit(text?.let { Event.Final(it) } ?: Event.Failed(LocalRecognitionError.NO_MATCH))
        }
    }
}

private class SpeechGate(external: Boolean) {
    private val detector = if (external) EnergySpeechDetector(AudioFrameFormat()) else null
    private var silence = 0
    private var started = false

    fun accept(frame: Frame, turn: NativeTurn): Boolean {
        if (frame.outputActive) return true
        if (detector == null) {
            turn.push(frame.samples)
            return true
        }
        val voiced = detector.probability(frame.samples).value >= 0.5f
        started = started || voiced
        if (started) turn.push(frame.samples)
        silence = if (voiced) 0 else silence + frame.samples.size
        return !started || silence < 9600
    }
}

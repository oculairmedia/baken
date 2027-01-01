package ca.oculair.baken.data.voice.plugin

import ca.oculair.baken.data.voice.plugin.manifest.Claims
import ca.oculair.baken.data.voice.plugin.manifest.SpeechManifest

import ca.oculair.baken.data.voice.plugin.runtime.Frame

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
import ca.oculair.baken.data.voice.vad.SpeechDetector
import ca.oculair.baken.data.voice.vad.EndOfTurnPolicy
import ca.oculair.baken.data.voice.local.LanguageSupport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.time.TimeSource
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.onEach

/** One decoder per turn. Reads return null when there is no new result. */
internal interface NativeTurn : AutoCloseable {
    fun push(samples: ShortArray)
    fun partial(): VoiceText?
    fun finalText(): VoiceText?
    fun finish()
}


internal class PluginRecognizer(
    private val engine: SpeechManifest,
    private val frames: () -> Flow<Frame>,
    private val policy: EndOfTurnPolicy = EndOfTurnPolicy(),
    private val context: () -> List<String> = { emptyList() },
    private val detector: () -> SpeechDetector = { EnergySpeechDetector(AudioFrameFormat()) },
    private val clock: TimeSource = TimeSource.Monotonic,
    override val echoCancelled: Boolean = false,
    private val batch: (() -> BatchDecoder)? = null,
    private val create: (LocalRecognitionRequest, List<String>) -> NativeTurn,
) : LocalSpeechRecognizer, LanguageSupport {
    private val claims = engine.capabilities

    override fun supports(language: String?) = engine.speaks(language)

    override fun availability(language: String?) =
        if (supports(language)) LocalSpeechAvailability.ON_DEVICE else LocalSpeechAvailability.UNAVAILABLE

    override fun open(request: LocalRecognitionRequest): LocalRecognizerSession {
        val decoder = batch?.invoke()
        return PluginSession(decoder) { closed ->
            Recognition(closed, claims, frames, clock, ::newGate) {
                decoder?.let { BatchTurn(it, policy.trailingSilence, it.liveWords, clock) } ?: create(request, contextWords())
            }
        }
    }

    private fun contextWords(): List<String> = if (claims.contextWords) context() else emptyList()

    private fun newGate(): SpeechGate {
        val needsDetector = claims.externalVad || !claims.endOfTurn
        return SpeechGate(policy, if (needsDetector) detector() else null, echoCancelled)
    }
}

/** Closing one session interrupts its turns without affecting other sessions on the same engine. */
private class PluginSession(
    private val decoder: BatchDecoder?,
    private val newTurn: (StateFlow<Boolean>) -> LocalRecognition,
) : LocalRecognizerSession {
    private val closed = MutableStateFlow(false)

    override fun close() {
        if (closed.compareAndSet(false, true)) decoder?.close()
    }
    override fun recognize(): LocalRecognition = newTurn(closed)
}

private class Recognition(
    private val closed: StateFlow<Boolean>,
    private val claims: Claims,
    private val frames: () -> Flow<Frame>,
    private val clock: TimeSource,
    private val newGate: () -> SpeechGate,
    private val create: () -> NativeTurn,
) : LocalRecognition {
    private val stopping = MutableStateFlow(false)
    override fun finish() { stopping.value = true }

    override val events = flow<Event> { collectTurn() }.catch { error ->
        if (error is CancellationException || error !is Exception) throw error
        if (!closed.value) emit(Event.Failed(LocalRecognitionError.SERVICE))
    }

    private suspend fun FlowCollector<Event>.collectTurn() {
        if (closed.value) return
        val result = create().use { turn ->
            newGate().use { gate ->
                val ready = decode(turn, gate) { emit(it) }
                finishTurn(turn, gate, ready)
            }
        }
        if (!closed.value) emit(result ?: Event.Failed(LocalRecognitionError.NO_MATCH))
    }

    private suspend fun FlowCollector<Event>.finishTurn(turn: NativeTurn, gate: SpeechGate, ready: VoiceText?): Event.Final? {
        if (closed.value) return null
        val mark = clock.markNow()
        emit(Event.EndOfSpeech)
        if (closed.value) return null
        val text = ready ?: flushTurn(turn, gate) ?: return null
        return Event.Final(text).apply {
            flush = mark.elapsedNow()
            decision = gate.decision
            report = gate.report
        }
    }

    private suspend fun flushTurn(turn: NativeTurn, gate: SpeechGate): VoiceText? {
        if (!gate.started) return null
        if (turn is BatchTurn) return turn.awaitText()
        turn.finish()
        return turn.finalText()
    }

    private fun accepting() = !closed.value && !stopping.value

    private class Delivery(val frame: Frame) {
        val consumed = CompletableDeferred<Unit>()
    }

    private fun input(): Flow<Delivery> = channelFlow<Delivery> {
        val source = launch {
            frames().collect {
                val next = Delivery(it)
                send(next)
                next.consumed.await()
            }
        }
        val cancel = launch { closed.first { it }; source.cancel() }
        val flush = launch { stopping.first { it }; source.cancel() }
        try {
            source.join()
        } finally {
            cancel.cancel()
            flush.cancel()
        }
    }.buffer(0)

    private suspend fun decode(turn: NativeTurn, gate: SpeechGate, publish: suspend (Event) -> Unit): VoiceText? {
        var result: VoiceText? = null
        var first = true
        input().onEach {
            if (first) publish(Event.Ready)
            first = false
        }.takeWhile { accepting() && gate.accept(it.frame, turn) }
            .takeWhile {
                if (gate.started) result = turn.finalText()
                result == null
            }.collect {
                val previews = claims.partials || turn is BatchTurn
                if (gate.started && previews) turn.partial()?.let { publish(Event.Partial(it)) }
                it.consumed.complete(Unit)
            }
        return result
    }
}

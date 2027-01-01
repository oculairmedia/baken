package ca.oculair.baken.data.voice.local.nucleus

import ca.oculair.baken.data.voice.local.LocalRecognition
import ca.oculair.baken.data.voice.local.LocalRecognitionEvent
import ca.oculair.baken.data.voice.local.LocalRecognitionRequest
import ca.oculair.baken.data.voice.local.LocalRecognizerSession
import ca.oculair.baken.data.voice.local.LocalSpeechAvailability
import ca.oculair.baken.data.voice.local.LocalSpeechRecognizer
import dev.nucleusframework.speech.SpeechEvent
import dev.nucleusframework.speech.SpeechException
import dev.nucleusframework.speech.SpeechRecognitionOptions
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow

/**
 * The [LocalSpeechRecognizer] port over Nucleus speech recognition: Android's `SpeechRecognizer`,
 * Windows SAPI dictation and macOS `SFSpeechRecognizer`, through one engine ([SpeechEngine]).
 * Linux has no recogniser, so it is [LocalSpeechAvailability.UNAVAILABLE] there and voice mode
 * listens on the speech server.
 *
 * Nucleus keeps listening across utterances until it is stopped; the port recognises one utterance
 * per [LocalRecognition], so a recognition ends at its first final transcript and cancels the
 * Nucleus session ([RecognitionEvents] maps the rest). The platform runs one session at a time: a
 * second start fails as [ca.oculair.baken.data.voice.local.LocalRecognitionError.BUSY], which the
 * ear retries. On Android the session belongs to the resumed activity: pausing it ends the
 * recognition with what was heard so far, and starting with no activity in front fails (the ear
 * retries, then hands over to the server ear). Listener calls arrive on a platform thread (the main
 * thread on Android and macOS, a SAPI worker on Windows); they only feed a channel.
 *
 * [onDevice] says whether the recogniser runs on the device itself rather than as the platform's
 * service; it only labels availability, since Nucleus already falls back to the service when the
 * on-device recogniser lacks the language.
 */
internal class NucleusLocalSpeechRecognizer internal constructor(
    private val engine: SpeechEngine,
    private val onDevice: () -> Boolean,
) : LocalSpeechRecognizer {
    /** Over the platform's recogniser; [onDevice] tells an on-device recogniser from the platform's service. */
    constructor(onDevice: () -> Boolean) : this(NucleusSpeechEngine, onDevice)

    override fun availability(language: String?): LocalSpeechAvailability = when {
        !engine.isSupported -> LocalSpeechAvailability.UNAVAILABLE
        onDevice() -> LocalSpeechAvailability.ON_DEVICE
        else -> LocalSpeechAvailability.PLATFORM_SERVICE
    }

    override fun open(request: LocalRecognitionRequest): LocalRecognizerSession = NucleusRecognizerSession(
        engine,
        SpeechRecognitionOptions(locale = request.language?.trim()?.takeIf { it.isNotEmpty() }, preferOnDevice = request.preferOnDevice),
    )
}

/**
 * Recognitions one after another with the same options. [close] cancels the one running (its flow
 * completes without a result) and makes any later one end at once.
 */
private class NucleusRecognizerSession(
    private val engine: SpeechEngine,
    private val options: SpeechRecognitionOptions,
) : LocalRecognizerSession {
    /** A started recognition: its engine session, and how to end its flow. */
    private class Running(val engine: SpeechEngineSession, val end: () -> Unit)

    @Volatile
    private var closed = false

    @Volatile
    private var running: Running? = null

    override fun recognize(): LocalRecognition = NucleusRecognition(this)

    /**
     * Starts the engine for one recognition whose flow [end] completes; null once closed. Throws
     * [SpeechException] when it cannot start.
     */
    fun start(listener: (SpeechEvent) -> Unit, end: () -> Unit): SpeechEngineSession? {
        if (closed) return null
        val started = engine.start(options, listener)
        running = Running(started, end)
        if (closed) stop()
        return started
    }

    /** [session]'s recognition is over. */
    fun ended(session: SpeechEngineSession) {
        if (running?.engine === session) running = null
    }

    override fun close() {
        closed = true
        stop()
    }

    private fun stop() {
        running?.let {
            // Close the callback channel before cancel can synchronously report Stopped.
            it.end()
            it.engine.cancel()
        }
    }
}

/**
 * One utterance: collecting starts a Nucleus session, the first final transcript (or the session's
 * end) completes the flow, and the session is cancelled whenever collection stops, so no later
 * event of it reaches anyone. Every event is kept: one utterance's events are few and end with its
 * result, which must never be dropped.
 */
private class NucleusRecognition(private val owner: NucleusRecognizerSession) : LocalRecognition {
    @Volatile
    private var finishing = false

    @Volatile
    private var session: SpeechEngineSession? = null

    override val events: Flow<LocalRecognitionEvent> = callbackFlow {
        val mapper = RecognitionEvents()
        val started = try {
            owner.start(
                listener = { event ->
                    mapper.map(event, finishing).forEach { trySend(it) }
                    if (mapper.ended) close()
                },
                end = { close() },
            )
        } catch (failure: SpeechException) {
            trySend(LocalRecognitionEvent.Failed(errorOf(failure.kind)))
            null
        }
        session = started
        if (started == null) close() else if (finishing) started.stop()
        awaitClose {
            started?.let {
                it.cancel()
                owner.ended(it)
            }
        }
    }
        // overflow: one utterance's events are few and end with its result, which must never be dropped.
        .buffer(Channel.UNLIMITED)

    override fun finish() {
        finishing = true
        session?.stop()
    }
}

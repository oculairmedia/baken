package ca.oculair.baken.data.voice.local.nucleus

import ca.oculair.baken.data.voice.AudioLevel
import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.local.LocalRecognitionError
import ca.oculair.baken.data.voice.local.LocalRecognitionEvent
import dev.nucleusframework.speech.SpeechErrorKind
import dev.nucleusframework.speech.SpeechEvent
import dev.nucleusframework.speech.SpeechRecognition
import dev.nucleusframework.speech.SpeechRecognitionOptions

/**
 * The speech engine [NucleusLocalSpeechRecognizer] drives: Nucleus' process-wide recogniser in
 * production ([NucleusSpeechEngine]), a scripted one in the contract tests.
 */
internal interface SpeechEngine {
    /** Whether this platform has a recogniser at all; cheap and permission-free. */
    val isSupported: Boolean

    /**
     * Starts the platform's one session; [listener] hears its events on a platform thread.
     * Throws [dev.nucleusframework.speech.SpeechException] when it cannot start (busy, unsupported,
     * no foreground activity on Android).
     */
    fun start(options: SpeechRecognitionOptions, listener: (SpeechEvent) -> Unit): SpeechEngineSession
}

/** A started engine session. */
internal interface SpeechEngineSession {
    /** Closes the microphone; the last words still arrive, then the session's end. */
    fun stop()

    /** Ends the session at once; no event follows. Idempotent. */
    fun cancel()
}

/** Nucleus' own recogniser. */
internal object NucleusSpeechEngine : SpeechEngine {
    override val isSupported: Boolean get() = SpeechRecognition.isSupported

    override fun start(options: SpeechRecognitionOptions, listener: (SpeechEvent) -> Unit): SpeechEngineSession {
        val session = SpeechRecognition.start(options, listener)
        return object : SpeechEngineSession {
            override fun stop() = session.stop()

            override fun cancel() = session.cancel()
        }
    }
}

/**
 * One recognition's Nucleus events as port events. Nucleus reports `Started`, transcripts and
 * levels, then one terminal event (`Stopped` or `Error`), and goes on to the next utterance after a
 * final transcript; the port's recognition is one utterance, so the first final transcript ends it
 * ([ended]). A session that stops without a final transcript ends with the words heard so far when
 * the person asked it to finish (or words were heard), as silence once it had started, and as a
 * failure before that. Calls come from one platform thread at a time.
 */
internal class RecognitionEvents {
    private var started = false
    private var heard = VoiceText.Empty

    /** Whether the recognition is over: no later event belongs to it. */
    var ended: Boolean = false
        private set

    /** The port events [event] stands for; [finishing] when the person asked for the result. */
    fun map(event: SpeechEvent, finishing: Boolean): List<LocalRecognitionEvent> = when {
        ended -> emptyList()
        event == SpeechEvent.Started -> listOf(LocalRecognitionEvent.Ready).also { started = true }
        event is SpeechEvent.AudioLevel -> listOf(LocalRecognitionEvent.Level(AudioLevel.clamped(event.level)))
        event is SpeechEvent.Transcript -> transcript(event)
        event is SpeechEvent.Error -> end(LocalRecognitionEvent.Failed(errorOf(event.kind)))
        else -> end(stopped(finishing))
    }

    private fun transcript(event: SpeechEvent.Transcript): List<LocalRecognitionEvent> =
        if (event.isFinal) {
            end(LocalRecognitionEvent.EndOfSpeech, LocalRecognitionEvent.Final(VoiceText(event.text.trim())))
        } else {
            partial(event.text)
        }

    private fun partial(text: String): List<LocalRecognitionEvent> {
        if (text.isBlank()) return emptyList()
        heard = VoiceText(text.trim())
        return listOf(LocalRecognitionEvent.Partial(heard))
    }

    private fun stopped(finishing: Boolean): LocalRecognitionEvent = when {
        finishing || !heard.isBlank -> LocalRecognitionEvent.Final(heard).also { it.fromStop = true }
        started -> LocalRecognitionEvent.Failed(LocalRecognitionError.NO_MATCH)
        else -> LocalRecognitionEvent.Failed(LocalRecognitionError.OTHER)
    }

    private fun end(vararg events: LocalRecognitionEvent): List<LocalRecognitionEvent> {
        ended = true
        return events.toList()
    }
}

/**
 * A Nucleus failure in the port's terms. "Unavailable" (no recogniser or audio input) is a service
 * failure: the ear retries, then hands over.
 */
internal fun errorOf(kind: SpeechErrorKind): LocalRecognitionError = when (kind) {
    SpeechErrorKind.PermissionDenied -> LocalRecognitionError.PERMISSION
    SpeechErrorKind.Unavailable -> LocalRecognitionError.SERVICE
    SpeechErrorKind.Language -> LocalRecognitionError.LANGUAGE_UNSUPPORTED
    SpeechErrorKind.Audio -> LocalRecognitionError.AUDIO
    SpeechErrorKind.Busy -> LocalRecognitionError.BUSY
    SpeechErrorKind.Other -> LocalRecognitionError.OTHER
}

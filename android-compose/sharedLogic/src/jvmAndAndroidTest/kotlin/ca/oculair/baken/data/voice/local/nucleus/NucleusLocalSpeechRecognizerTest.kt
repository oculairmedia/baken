package ca.oculair.baken.data.voice.local.nucleus

import ca.oculair.baken.data.voice.AudioLevel
import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.local.LocalRecognitionError
import ca.oculair.baken.data.voice.local.LocalRecognitionEvent
import ca.oculair.baken.data.voice.local.LocalRecognitionRequest
import ca.oculair.baken.data.voice.local.LocalSpeechAvailability
import ca.oculair.baken.data.voice.local.LocalSpeechRecognizer
import ca.oculair.baken.data.voice.local.LocalSpeechRecognizerContract
import dev.nucleusframework.speech.SpeechErrorKind
import dev.nucleusframework.speech.SpeechEvent
import dev.nucleusframework.speech.SpeechException
import dev.nucleusframework.speech.SpeechRecognitionOptions
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The Nucleus binding against the port's contract, over a scripted engine that behaves like
 * Nucleus' process-wide recogniser (one session at a time, listening across utterances until
 * stopped, a cancelled session reports nothing more), plus its mapping of Nucleus' events.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NucleusLocalSpeechRecognizerTest : LocalSpeechRecognizerContract() {
    private val engine = ScriptedSpeechEngine()

    override fun subject(): Subject = object : Subject {
        override val recognizer: LocalSpeechRecognizer = NucleusLocalSpeechRecognizer(engine) { true }
        override val listening: Boolean get() = engine.active != null

        override fun ready() = engine.emit(SpeechEvent.Started)

        override fun partial(text: String) = engine.emit(SpeechEvent.Transcript(text, isFinal = false))

        override fun final(text: String) = engine.emit(SpeechEvent.Transcript(text, isFinal = true))

        override fun silence() = engine.emit(SpeechEvent.Stopped)
    }

    override fun unsupported(): LocalSpeechRecognizer = NucleusLocalSpeechRecognizer(ScriptedSpeechEngine(supported = false)) { true }

    private fun recognizer(onDevice: Boolean = true) = NucleusLocalSpeechRecognizer(engine) { onDevice }

    @Test
    fun availabilityTellsOnDeviceFromThePlatformService() {
        assertEquals(LocalSpeechAvailability.ON_DEVICE, recognizer(onDevice = true).availability("en-US"))
        assertEquals(LocalSpeechAvailability.PLATFORM_SERVICE, recognizer(onDevice = false).availability(null))
    }

    @Test
    fun theRequestBecomesNucleusOptions() = runTest {
        val session = recognizer().open(LocalRecognitionRequest(language = " fr-CA ", preferOnDevice = false))
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { session.recognize().events.collect {} }
        val blank = recognizer().open(LocalRecognitionRequest(language = " "))
        engine.emit(SpeechEvent.Stopped)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { blank.recognize().events.collect {} }

        assertEquals(
            listOf(SpeechRecognitionOptions("fr-CA", preferOnDevice = false), SpeechRecognitionOptions(null, preferOnDevice = true)),
            engine.starts,
            "a blank language is the system's speech language",
        )
    }

    @Test
    fun levelsAndBlankPartialsMapOntoThePort() {
        val events = RecognitionEvents()
        val seen = listOf(
            SpeechEvent.Started,
            SpeechEvent.AudioLevel(0f),
            SpeechEvent.AudioLevel(2f),
            SpeechEvent.Transcript("  ", isFinal = false),
            SpeechEvent.Transcript(" hello ", isFinal = false),
            SpeechEvent.Transcript("hello there", isFinal = true),
            SpeechEvent.Transcript("next utterance", isFinal = false),
        ).flatMap { events.map(it, finishing = false) }

        assertEquals(
            listOf(
                LocalRecognitionEvent.Ready,
                LocalRecognitionEvent.Level(AudioLevel.Silent),
                LocalRecognitionEvent.Level(AudioLevel.clamped(1f)),
                LocalRecognitionEvent.Partial(VoiceText("hello")),
                LocalRecognitionEvent.EndOfSpeech,
                LocalRecognitionEvent.Final(VoiceText("hello there")),
            ),
            seen,
            "a blank partial reports nothing, and nothing after the first final belongs to the recognition",
        )
    }

    @Test
    fun cancellationCannotPromoteAPartialEvenWhenCancelCallsBack() = runTest {
        engine.stopOnCancel = true
        val session = recognizer().open(LocalRecognitionRequest())
        val results = mutableListOf<LocalRecognitionEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { session.recognize().events.toList(results) }
        engine.emit(SpeechEvent.Transcript("draft", isFinal = false))
        session.close()
        assertEquals(listOf<LocalRecognitionEvent>(LocalRecognitionEvent.Partial(VoiceText("draft"))), results)
    }

    @Test
    fun aStopEndsWithTheWordsHeardElseSilenceElseAFailure() {
        fun endOf(vararg before: SpeechEvent, finishing: Boolean = false): LocalRecognitionEvent {
            val events = RecognitionEvents()
            before.forEach { events.map(it, finishing) }
            return events.map(SpeechEvent.Stopped, finishing).single()
        }

        assertEquals(
            LocalRecognitionEvent.Final(VoiceText("half a")),
            endOf(SpeechEvent.Started, SpeechEvent.Transcript("half a", isFinal = false)),
            "an Android activity pause ends the utterance with what was heard",
        )
        assertEquals(LocalRecognitionEvent.Final(VoiceText.Empty), endOf(SpeechEvent.Started, finishing = true))
        assertEquals(LocalRecognitionEvent.Failed(LocalRecognitionError.NO_MATCH), endOf(SpeechEvent.Started))
        assertEquals(LocalRecognitionEvent.Failed(LocalRecognitionError.OTHER), endOf())
    }

    @Test
    fun errorKindsMapOntoThePort() {
        val expected = mapOf(
            SpeechErrorKind.PermissionDenied to LocalRecognitionError.PERMISSION,
            SpeechErrorKind.Unavailable to LocalRecognitionError.SERVICE,
            SpeechErrorKind.Language to LocalRecognitionError.LANGUAGE_UNSUPPORTED,
            SpeechErrorKind.Audio to LocalRecognitionError.AUDIO,
            SpeechErrorKind.Busy to LocalRecognitionError.BUSY,
            SpeechErrorKind.Other to LocalRecognitionError.OTHER,
        )
        assertEquals(SpeechErrorKind.entries.toSet(), expected.keys, "every Nucleus kind is mapped")
        expected.forEach { (kind, error) ->
            assertEquals(
                listOf<LocalRecognitionEvent>(LocalRecognitionEvent.Failed(error)),
                RecognitionEvents().map(SpeechEvent.Error(kind, "m"), false),
            )
        }
    }

    @Test
    fun aSecondSessionWhileOneRunsFailsAsBusy() = runTest {
        val first = recognizer().open(LocalRecognitionRequest())
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { first.recognize().events.collect {} }

        val second = recognizer().open(LocalRecognitionRequest()).recognize().events.toList()

        assertEquals(listOf<LocalRecognitionEvent>(LocalRecognitionEvent.Failed(LocalRecognitionError.BUSY)), second)
    }

    @Test
    fun aStartFailureEndsTheRecognitionWithItsKind() = runTest {
        engine.failure = SpeechException(SpeechErrorKind.Other, "Speech input needs an active application window.")

        val events = recognizer().open(LocalRecognitionRequest()).recognize().events.toList()

        assertEquals(listOf<LocalRecognitionEvent>(LocalRecognitionEvent.Failed(LocalRecognitionError.OTHER)), events)
    }

    @Test
    fun aClosedSessionStartsNothing() = runTest {
        val session = recognizer().open(LocalRecognitionRequest())
        session.close()

        val events = session.recognize().events.toList()

        assertTrue(events.isEmpty())
        assertTrue(engine.starts.isEmpty())
    }
}

/**
 * Nucleus' recogniser as the binding sees it: one session at a time (a second start throws Busy),
 * a terminal event or a cancel ends the session, a stop delivers the session's end, and a cancelled
 * session reports nothing more.
 */
internal class ScriptedSpeechEngine(private val supported: Boolean = true) : SpeechEngine {
    val starts = mutableListOf<SpeechRecognitionOptions>()
    var stopOnCancel = false
    var failure: SpeechException? = null
    var active: Session? = null
        private set

    override val isSupported: Boolean get() = supported

    override fun start(options: SpeechRecognitionOptions, listener: (SpeechEvent) -> Unit): SpeechEngineSession {
        failure?.let { throw it }
        if (active != null) throw SpeechException(SpeechErrorKind.Busy, "Another speech recording is already active.")
        starts += options
        return Session(listener).also { active = it }
    }

    /** Sends [event] to the running session, if any. */
    fun emit(event: SpeechEvent) {
        active?.deliver(event)
    }

    inner class Session(private val listener: (SpeechEvent) -> Unit) : SpeechEngineSession {
        fun deliver(event: SpeechEvent) {
            if (active !== this) return
            if (event == SpeechEvent.Stopped || event is SpeechEvent.Error) active = null
            listener(event)
        }

        override fun stop() = deliver(SpeechEvent.Stopped)

        override fun cancel() {
            if (stopOnCancel) stop()
            if (active === this) active = null
        }
    }
}

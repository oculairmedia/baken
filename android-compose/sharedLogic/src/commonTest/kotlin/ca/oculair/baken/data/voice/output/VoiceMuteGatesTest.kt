package ca.oculair.baken.data.voice.output

import ca.oculair.baken.data.voice.AudioLevel
import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.VoiceUtterance
import ca.oculair.baken.data.voice.engine.SpeechSegment
import ca.oculair.baken.data.voice.engine.SpeechSegmentId
import ca.oculair.baken.data.voice.engine.VoiceEar
import ca.oculair.baken.data.voice.engine.VoiceEarEvent
import ca.oculair.baken.data.voice.engine.VoiceMouth
import ca.oculair.baken.data.voice.engine.VoiceMouthEvent
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The two switches at the seams they are enforced at: the microphone off stops the ear (nothing is
 * collected, so the capture and the recogniser are released) without sending anything, and read
 * aloud off stops the mouth from generating anything, retiring each sentence exactly once in order.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class VoiceMuteGatesTest {
    private val muted = MutableStateFlow(false)

    /** An ear that counts its openings and lets the test push what it hears. */
    private class CountingEar : VoiceEar {
        val heard = MutableSharedFlow<VoiceEarEvent>(extraBufferCapacity = 32)
        var opens = 0
        var closes = 0
        var outputHints = 0

        override fun listen(): Flow<VoiceEarEvent> = flow {
            opens++
            try {
                emitAll(heard)
            } finally {
                closes++
            }
        }

        override fun commitTurn() = Unit

        override fun setOutputActive(active: Boolean) {
            outputHints++
        }
    }

    @Test
    fun theEarIsNotCollectedWhileTheMicrophoneIsOff() = runBlocking {
        val ear = CountingEar()
        val gate = ListeningGate(ear, muted) {}
        val received = mutableListOf<VoiceEarEvent>()
        val collecting = launch(start = CoroutineStart.UNDISPATCHED) { gate.listen().collect { received += it } }
        // The flow's own work (and its switch collector) runs once the collector suspends.
        withTimeout(5_000) { while (ear.opens == 0) yield() }
        assertEquals(1, ear.opens, "open while the microphone is on")
        muted.value = true
        withTimeout(5_000) { while (ear.closes == 0) yield() }
        assertEquals(1, ear.closes, "the switch alone releases the recognition pipeline")
        withTimeout(5_000) { while (received.isEmpty()) yield() }
        assertEquals(listOf<VoiceEarEvent>(VoiceEarEvent.InputLevel(AudioLevel.Silent)), received, "nothing is heard, and nothing is sent")
        muted.value = false
        withTimeout(5_000) { while (ear.opens < 2) yield() }
        assertEquals(2, ear.opens, "it opens again when the switch goes back on")
        collecting.cancel()
    }

    @Test
    fun turningTheMicrophoneOffMidTurnSendsNoWordsAndEndsTheTurn() = runBlocking {
        val ear = CountingEar()
        val gate = ListeningGate(ear, muted) {}
        val received = mutableListOf<VoiceEarEvent>()
        val collecting = launch(start = CoroutineStart.UNDISPATCHED) { gate.listen().collect { received += it } }
        withTimeout(5_000) { while (ear.opens == 0) yield() }
        ear.emit(VoiceEarEvent.SpeechStarted)
        ear.emit(VoiceEarEvent.PartialTranscript(VoiceText("half a sentence")))
        withTimeout(5_000) { while (received.count { it is VoiceEarEvent.PartialTranscript } == 0) yield() }
        received.clear()
        muted.value = true
        withTimeout(5_000) { while (received.none { it is VoiceEarEvent.EndOfTurn }) yield() }
        // One empty end of turn closes the turn the ear had open; none of the words said are sent.
        val ends = received.filterIsInstance<VoiceEarEvent.EndOfTurn>()
        assertEquals(1, ends.size, "the open turn ends at once")
        assertTrue(ends.single().utterance.isEmpty, "with no words")
        assertTrue(received.none { it is VoiceEarEvent.PartialTranscript }, "no words reach the loop")
        // The ear saying more now is never collected, so nothing more arrives.
        ear.emit(VoiceEarEvent.EndOfTurn(VoiceUtterance(VoiceText("half a sentence"))))
        yield()
        assertEquals(1, received.count { it is VoiceEarEvent.EndOfTurn })
        collecting.cancel()
    }

    private suspend fun CountingEar.emit(event: VoiceEarEvent) {
        heard.emit(event)
    }

    /** A mouth that counts what it was asked to say and lets the test report its segments' ends. */
    private class CountingMouth : VoiceMouth {
        val emitted = MutableSharedFlow<VoiceMouthEvent>(replay = 32)
        val spoken = mutableListOf<SpeechSegmentId>()
        var flushes = 0
        var stops = 0

        override val events: Flow<VoiceMouthEvent> = emitted

        override fun speak(segment: SpeechSegment) {
            spoken += segment.id
        }

        override fun flush() {
            flushes++
        }

        override suspend fun stop() {
            stops++
        }
    }

    @Test
    fun readAloudOffGeneratesNothingAndStillRetiresTheSentence() = runBlocking {
        val inner = CountingMouth()
        val gate = SpokenSilence(inner, muted)
        val received = mutableListOf<VoiceMouthEvent>()
        val collecting = launch(start = CoroutineStart.UNDISPATCHED) { gate.events.collect { received += it } }
        yield()
        muted.value = true
        gate.speak(SpeechSegment(SpeechSegmentId(1), VoiceText("typing first.")))
        gate.flush()
        yield()
        assertEquals(emptyList(), inner.spoken, "no synthesis is requested")
        assertEquals(0, inner.flushes, "the mouth is never told to synthesise")
        withTimeout(5_000) { while (received.isEmpty()) yield() }
        assertEquals(listOf<VoiceMouthEvent>(VoiceMouthEvent.Finished(SpeechSegmentId(1))), received, "the loop's segment is retired once")
        muted.value = false
        gate.speak(SpeechSegment(SpeechSegmentId(2), VoiceText("read aloud again.")))
        yield()
        assertEquals(listOf(SpeechSegmentId(2)), inner.spoken, "the next sentence plays after switching on")
        collecting.cancel()
    }

    @Test
    fun turningReadAloudOffStopsTheSentenceOnceAndDropsItsLateEvents() = runBlocking {
        val inner = CountingMouth()
        val gate = SpokenSilence(inner, muted)
        val received = mutableListOf<VoiceMouthEvent>()
        val collecting = launch(start = CoroutineStart.UNDISPATCHED) { gate.events.collect { received += it } }
        gate.speak(SpeechSegment(SpeechSegmentId(1), VoiceText("first.")))
        gate.speak(SpeechSegment(SpeechSegmentId(2), VoiceText("second.")))
        inner.emitted.emit(VoiceMouthEvent.Started(SpeechSegmentId(1)))
        yield()
        muted.value = true
        yield()
        assertEquals(1, inner.stops, "the mouth is stopped at once")
        assertEquals(
            listOf(
                VoiceMouthEvent.Started(SpeechSegmentId(1)),
                VoiceMouthEvent.Finished(SpeechSegmentId(1)),
                VoiceMouthEvent.Finished(SpeechSegmentId(2)),
            ),
            received,
            "the sentence playing and the one queued are each retired once, in order",
        )
        inner.emitted.emit(VoiceMouthEvent.Finished(SpeechSegmentId(1)))
        inner.emitted.emit(VoiceMouthEvent.Finished(SpeechSegmentId(2)))
        yield()
        assertEquals(3, received.size, "the stopped sentences' own events never arrive twice")
        collecting.cancel()
    }

    @Test
    fun aStoppedMouthReportsNothingForWhatItDropped() = runBlocking {
        val inner = CountingMouth()
        val gate = SpokenSilence(inner, muted)
        val received = mutableListOf<VoiceMouthEvent>()
        val collecting = launch(start = CoroutineStart.UNDISPATCHED) { gate.events.collect { received += it } }
        gate.speak(SpeechSegment(SpeechSegmentId(1), VoiceText("first.")))
        gate.stop()
        yield()
        assertEquals(1, inner.stops)
        assertEquals(emptyList(), received, "a segment stop dropped reports nothing, as a mouth's own does")
        inner.emitted.emit(VoiceMouthEvent.Finished(SpeechSegmentId(1)))
        yield()
        assertEquals(emptyList(), received)
        collecting.cancel()
    }
}

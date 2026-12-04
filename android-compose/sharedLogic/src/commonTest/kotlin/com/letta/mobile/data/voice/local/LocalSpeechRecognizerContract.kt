package com.letta.mobile.data.voice.local

import com.letta.mobile.data.voice.VoiceText
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * What every [LocalSpeechRecognizer] binding owes the [LocalVoiceEar], whatever recogniser it drives:
 * one utterance per recognition, ending in exactly one final result or failure; [LocalRecognition.finish]
 * delivers the words heard so far; and the recogniser stops listening when the collection is
 * cancelled or the session closed. A binding's test extends this with a [Subject] that makes its
 * recogniser hear things.
 */
@OptIn(ExperimentalCoroutinesApi::class)
abstract class LocalSpeechRecognizerContract {
    /** A binding under test, with a recogniser the test drives. */
    protected interface Subject {
        /** The binding. */
        val recognizer: LocalSpeechRecognizer

        /** Whether the recogniser underneath is listening now. */
        val listening: Boolean

        /** The recogniser started listening. */
        fun ready()

        /** The recogniser heard [text] so far. */
        fun partial(text: String)

        /** The recogniser settled on [text] for the utterance. */
        fun final(text: String)

        /** The recogniser stopped on its own having heard nothing. */
        fun silence()
    }

    /** A fresh binding over an available recogniser. */
    protected abstract fun subject(): Subject

    /** A binding whose platform has no recogniser. */
    protected abstract fun unsupported(): LocalSpeechRecognizer

    private class Collected(val events: MutableList<LocalRecognitionEvent>, val job: Job)

    private fun TestScope.collect(recognition: LocalRecognition): Collected {
        val events = mutableListOf<LocalRecognitionEvent>()
        val job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { recognition.events.collect { events += it } }
        return Collected(events, job)
    }

    @Test
    fun anUtteranceIsReadyPartialsThenOneFinalAndTheFlowCompletes() = runTest {
        val subject = subject()
        val heard = collect(subject.recognizer.open(LocalRecognitionRequest()).recognize())
        subject.ready()
        subject.partial("hel")
        subject.partial("hello")
        subject.final("hello there")

        assertEquals(LocalRecognitionEvent.Ready, heard.events.first())
        assertEquals(
            listOf("hel", "hello"),
            heard.events.filterIsInstance<LocalRecognitionEvent.Partial>().map { it.text.value },
        )
        assertEquals(LocalRecognitionEvent.Final(VoiceText("hello there")), heard.events.last())
        assertEquals(1, heard.events.count { it is LocalRecognitionEvent.Final || it is LocalRecognitionEvent.Failed })
        assertTrue(heard.job.isCompleted, "the flow completes after its final result")
        assertFalse(subject.listening, "the recogniser stops after the utterance")
    }

    @Test
    fun finishDeliversTheWordsSoFarAsTheFinalResult() = runTest {
        val subject = subject()
        val recognition = subject.recognizer.open(LocalRecognitionRequest()).recognize()
        val heard = collect(recognition)
        subject.ready()
        subject.partial("turn the lights")
        recognition.finish()

        assertEquals(LocalRecognitionEvent.Final(VoiceText("turn the lights")), heard.events.last())
        assertTrue(heard.job.isCompleted)
        assertFalse(subject.listening)
    }

    @Test
    fun silenceEndsWithoutAResult() = runTest {
        val subject = subject()
        val heard = collect(subject.recognizer.open(LocalRecognitionRequest()).recognize())
        subject.ready()
        subject.silence()

        val last = heard.events.last()
        assertTrue(last is LocalRecognitionEvent.Failed, "silence is a failure, not an empty utterance: $last")
        assertTrue(kindOf(last.error) == FailureKind.SILENCE, "the ear listens again at once: ${last.error}")
        assertTrue(heard.job.isCompleted)
    }

    @Test
    fun cancellingTheCollectionStopsListening() = runTest {
        val subject = subject()
        val heard = collect(subject.recognizer.open(LocalRecognitionRequest()).recognize())
        subject.ready()
        subject.partial("never mind")
        assertTrue(subject.listening)

        heard.job.cancel()

        assertFalse(subject.listening)
        subject.final("late words")
        assertTrue(heard.events.none { it is LocalRecognitionEvent.Final }, "nothing arrives after cancelling")
    }

    @Test
    fun closingTheSessionStopsItsRecognition() = runTest {
        val subject = subject()
        val session = subject.recognizer.open(LocalRecognitionRequest())
        val heard = collect(session.recognize())
        subject.ready()

        session.close()

        assertFalse(subject.listening)
        assertTrue(heard.job.isCompleted, "the running recognition ends")
        assertTrue(heard.events.none { it is LocalRecognitionEvent.Final })
        session.close()
    }

    @Test
    fun recognitionsFollowOneAnotherOnOneSession() = runTest {
        val subject = subject()
        val session = subject.recognizer.open(LocalRecognitionRequest())
        val first = collect(session.recognize())
        subject.ready()
        subject.final("one")
        val second = collect(session.recognize())
        subject.ready()
        subject.final("two")

        assertEquals(LocalRecognitionEvent.Final(VoiceText("one")), first.events.last())
        assertEquals(LocalRecognitionEvent.Final(VoiceText("two")), second.events.last())
    }

    @Test
    fun aPlatformWithoutARecogniserReportsItUnavailable() {
        assertEquals(LocalSpeechAvailability.UNAVAILABLE, unsupported().availability(null))
        assertTrue(subject().recognizer.availability(null).available)
    }
}

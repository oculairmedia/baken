package ca.oculair.baken.debug.scriptedmic

import ca.oculair.baken.data.voice.audio.AudioFrame
import ca.oculair.baken.data.voice.audio.AudioFrameFormat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.TelemetryRecorder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ScriptedMicrophoneSourceTest {
    private val format = AudioFrameFormat(sampleRateHz = 24_000, channels = 1, frameSamples = 4)
    private val clip = PcmClip(24_000, shortArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10))
    private val lines = mutableListOf<String>()

    private fun source(clip: PcmClip = this.clip, format: AudioFrameFormat = this.format) =
        ScriptedMicrophoneSource("demo", clip, format, echoCancelled = true) { lines += it }

    private fun List<AudioFrame>.flat(): List<Int> = flatMap { frame -> frame.samples.map { it.toInt() } }

    @Test
    fun framesMatchTheClipSampleForSampleThenSilence() = runTest {
        val frames = source().frames().take(6).toList()

        assertEquals(listOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 0, 0) + List(12) { 0 }, frames.flat())
        assertEquals(List(6) { 4 }, frames.map { it.samples.size })
        assertEquals(listOf(0L, 4L, 8L, 12L, 16L, 20L), frames.map { it.start.value })
    }

    @Test
    fun silenceKeepsComingForAsLongAsItIsCollected() = runTest {
        val frames = source().frames().take(500).toList()

        assertEquals(500, frames.size)
        assertTrue(frames.drop(3).all { frame -> frame.samples.all { it.toInt() == 0 } })
    }

    @Test
    fun framesArriveInRealTime() = runTest {
        // 2,400 samples at 24 kHz is 100 ms of audio per frame.
        val slow = AudioFrameFormat(sampleRateHz = 24_000, channels = 1, frameSamples = 2_400)
        val seen = mutableListOf<Long>()
        val job = launch { source(format = slow).frames().collect { seen += currentTime } }
        advanceTimeBy(350)
        runCurrent()
        job.cancel()

        assertEquals(listOf(100L, 200L, 300L), seen)
    }

    @Test
    fun cancellingReleasesAtOnceAndACollectionStartsTheClipOver() = runTest {
        val first = mutableListOf<AudioFrame>()
        val job = launch { source().frames().collect { first += it } }
        advanceTimeBy(1)
        runCurrent()
        advanceTimeBy(1)
        job.cancel()
        job.join()
        val seenBeforeCancel = first.size
        advanceTimeBy(10_000)
        runCurrent()

        assertTrue(job.isCancelled && job.isCompleted)
        assertEquals("nothing is produced after the cancel", seenBeforeCancel, first.size)
        assertEquals(listOf(1, 2, 3, 4), source().frames().take(1).toList().flat())
    }

    @Test
    fun reportsWhichClipPlayedOnceAndWhenItEnded() = runTest {
        source().frames().take(6).toList()

        assertEquals(
            listOf("clip.played name=demo sampleRateHz=24000 samples=10", "clip.ended name=demo"),
            lines,
        )
    }

    @Test
    fun aClipInAnotherRateIsConvertedToTheFormatAsked() = runTest {
        val slow = PcmClip(12_000, shortArrayOf(0, 100, 200, 300))
        val frames = source(slow).frames().take(3).toList()

        // 12 kHz to 24 kHz doubles the samples and keeps the ramp: linear interpolation between the neighbours.
        assertEquals(listOf(0, 50, 100, 150, 200, 250, 300, 300, 0, 0, 0, 0), frames.flat())
    }

    @Test
    fun convertsToStereoByRepeatingEachSample() {
        val stereo = AudioFrameFormat(sampleRateHz = 24_000, channels = 2, frameSamples = 2)

        assertEquals(listOf(7, 7, -3, -3), PcmConversion.to(PcmClip(24_000, shortArrayOf(7, -3)), stereo).map { it.toInt() })
    }

    @Test
    fun theSameRateIsPassedThroughUnchanged() {
        val converted = PcmConversion.to(clip, format)

        assertEquals(clip.samples.toList(), converted.toList())
        assertFalse("a copy, so the clip cannot be altered through a frame", converted === clip.samples)
    }

    private val interrupt = PcmClip(24_000, shortArrayOf(21, 22, 23, 24, 25, 26))

    /** A reply that becomes audible when [audible] completes. */
    private fun triggered(audible: CompletableDeferred<Unit>) =
        ScriptedMicrophoneSource("demo", clip, format, echoCancelled = true, interrupt = interrupt, replyAudible = { audible.await() }) {
            lines += it
        }

    @Test
    fun theSecondClipWaitsForTheReplyAndSilenceFillsTheWait() = runTest {
        val audible = CompletableDeferred<Unit>()
        val seen = mutableListOf<AudioFrame>()
        val job = launch { triggered(audible).frames().collect { seen += it } }
        advanceTimeBy(1_000)
        runCurrent()
        val before = seen.toList().flat()

        assertEquals(listOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 0, 0), before.take(12))
        assertTrue("silence, never the second clip, until the reply is audible", before.drop(12).all { it == 0 })
        assertFalse(lines.any { it.startsWith("trigger.fired") || it.startsWith("clip.interrupt") })

        audible.complete(Unit)
        advanceTimeBy(1_000)
        runCurrent()
        job.cancel()
        val after = seen.toList().flat().drop(before.size)

        assertEquals("the second clip starts at its first sample on the next frame", listOf(21, 22, 23, 24, 25, 26, 0, 0), after.take(8))
        assertTrue("then silence again, the clip is played once", after.drop(8).all { it == 0 })
        assertTrue(lines.contains("trigger.fired name=demo reason=live.firstRendered"))
        assertTrue(lines.any { it.startsWith("clip.interrupt.played name=demo") })
        assertTrue(lines.contains("clip.interrupt.ended name=demo"))
    }

    @Test
    fun aReplyHeardDuringTheFirstClipWaitsForItsEnd() = runTest {
        val audible = CompletableDeferred<Unit>()
        val seen = mutableListOf<AudioFrame>()
        val job = launch { triggered(audible).frames().collect { seen += it } }
        advanceTimeBy(2)
        runCurrent()
        audible.complete(Unit) // the first clip is 10 samples = 3 frames of 4: still playing
        advanceTimeBy(1_000)
        runCurrent()
        job.cancel()

        assertEquals(listOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 0, 0, 21, 22, 23, 24, 25, 26, 0, 0), seen.toList().flat().take(20))
    }

    @Test
    fun cancellingTheCallStopsWaitingForTheReply() = runTest {
        val audible = CompletableDeferred<Unit>()
        var cancelled = false
        val waiting = ReplyAudible {
            try {
                audible.await()
            } catch (e: CancellationException) {
                cancelled = true
                throw e
            }
        }
        val source = ScriptedMicrophoneSource("demo", clip, format, true, interrupt, waiting) { }
        val job = launch { source.frames().collect { } }
        advanceTimeBy(100)
        runCurrent()

        job.cancel()
        job.join()

        assertTrue("the wait ended with the call", cancelled)
    }

    @Test
    fun aClipWithoutASecondClipNeverWaitsForTheReply() = runTest {
        var asked = false
        val job = launch {
            ScriptedMicrophoneSource("demo", clip, format, true, null, { asked = true }) { }.frames().collect { }
        }
        advanceTimeBy(100)
        runCurrent()
        job.cancel()

        assertFalse(asked)
    }

    private fun withTelemetry(block: (TelemetryRecorder) -> Unit) {
        val recorder = TelemetryRecorder()
        val installed = Telemetry.installRecorder(recorder)
        try {
            block(recorder)
        } finally {
            installed.close()
        }
    }

    private fun event(tag: String, name: String, at: Long) = Telemetry.Event(at, tag, name, null, emptyMap(), Telemetry.Level.INFO)

    @Test
    fun theAnswerIsAudibleOnlyOnAFirstRenderThatFollowsTheEndOfTheFirstSpeech() {
        val early = listOf(event("VoiceMode", "live.firstRendered", 10), event("VoiceMode", "live.speechStopped", 20))
        val answered = early + event("VoiceMode", "live.firstRendered", 30)

        assertFalse("a filler spoken over the person's words is not the answer", TelemetryReplyAudible.answerRendered(early, since = 0))
        assertTrue(TelemetryReplyAudible.answerRendered(answered, since = 0))
        val stoppedOnly = listOf(event("VoiceMode", "live.speechStopped", 20))
        val otherTag = listOf(event("Other", "live.speechStopped", 1), event("Other", "live.firstRendered", 2))
        assertFalse("speech that stopped is not yet an answer", TelemetryReplyAudible.answerRendered(stoppedOnly, since = 0))
        assertFalse("another tag's marks are not the call's", TelemetryReplyAudible.answerRendered(otherTag, since = 0))
        assertFalse("an earlier call's marks", TelemetryReplyAudible.answerRendered(answered, since = 25))
    }

    @Test
    fun awaitReturnsWhenTheTelemetryShowsTheAnswerBeingPlayed() = runTest {
        withTelemetry {
            Telemetry.event("VoiceMode", "live.firstRendered")
            var heard = false
            val job = launch(UnconfinedTestDispatcher(testScheduler)) { TelemetryReplyAudible { 0 }.await(); heard = true }
            runCurrent()
            assertFalse("a lone first render (a filler before the speech stopped)", heard)

            Telemetry.event("VoiceMode", "live.speechStopped")
            runCurrent()
            assertFalse(heard)

            Telemetry.event("VoiceMode", "live.firstRendered")
            runCurrent()
            assertTrue(heard)
            job.cancel()
        }
    }
}

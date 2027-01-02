package ca.oculair.baken.data.voice.audio

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** A timestamped microphone whose physical stream outlives individual recognition attempts. */
@OptIn(ExperimentalCoroutinesApi::class)
class CaptureSessionTest {
    private class Mic : AudioFrameSource {
        override val format = AudioFrameFormat()
        val input = Channel<Int>(Channel.UNLIMITED)
        var opens = 0
        var active = false
        override fun frames() = flow {
            opens++
            active = true
            try {
                for (i in input) emit(AudioFrame(ShortArray(512) { i.toShort() }, SamplePosition(i * 512L)))
            } finally {
                active = false
            }
        }
    }

    @Test
    fun unmuteAfterNormalEnd() = runTest {
        val muted = MutableStateFlow(false)
        val mic = object : AudioFrameSource {
            override val format = AudioFrameFormat()
            var opens = 0
            override fun frames() = flow {
                emit(AudioFrame(ShortArray(512) { (opens + 1).toShort() }, SamplePosition(0)))
                opens++
            }
        }
        val session = CaptureSession(mic, muted) {}
        session.start(backgroundScope)
        runCurrent()
        muted.value = true
        runCurrent()
        muted.value = false
        runCurrent()
        assertEquals(2, session.frames().first().samples.first().toInt())
        session.stop()
    }

    @Test
    fun loadingAndHandoverKeepUnconsumedFrames() = runTest {
        val mic = Mic()
        val session = CaptureSession(mic, MutableStateFlow(false)) {}
        session.start(backgroundScope)
        repeat(54) { mic.input.send(it) }
        runCurrent()
        assertEquals(0L, session.frames().first().start.value)
        repeat(10) { mic.input.send(54 + it) }
        val next = session.frames().take(63).toList()
        assertEquals((1..63).map { it * 512L }, next.map { it.start.value })
        assertEquals(1, mic.opens)
        session.stop()
        runCurrent()
        assertEquals(false, mic.active)
    }

    @Test
    fun muteDuringLoadingPurgesHistory() = runTest {
        val mic = Mic()
        val muted = MutableStateFlow(false)
        val session = CaptureSession(mic, muted) {}
        session.start(backgroundScope)
        mic.input.send(1)
        runCurrent()
        muted.value = true
        runCurrent()
        assertEquals(false, mic.active)
        muted.value = false
        mic.input.send(2)
        assertEquals(1024L, session.frames().first().start.value)
        session.stop()
    }

    @Test
    fun overflowDropsOldestAndPlaybackIsStampedAtCapture() = runTest {
        val mic = Mic()
        var dropped = 0
        val session = CaptureSession(mic, MutableStateFlow(false)) { dropped++ }
        session.start(backgroundScope)
        session.playing.value = true
        repeat(190) { mic.input.send(it) }
        runCurrent()
        session.playing.value = false
        val first = session.frames().first()
        assertEquals(true, first.outputAtCapture)
        assertEquals(2, dropped)
        assertEquals(1024L, first.start.value)
        session.stop()
    }

    @Test
    fun halfDuplexKeepsEarlierSpeechButDropsReplyAndTail() = runTest {
        val mic = Mic()
        val session = CaptureSession(mic, MutableStateFlow(false), halfDuplex = true) {}
        session.start(backgroundScope)
        mic.input.send(1)
        runCurrent()
        session.playing.value = true
        repeat(200) { mic.input.send(2) }
        runCurrent()
        session.playing.value = false
        repeat(12) { mic.input.send(3) }
        mic.input.send(4)
        assertEquals(listOf(512L, 2048L), session.frames().take(2).toList().map { it.start.value })
        session.stop()
    }

    @Test
    fun microphoneFailureReachesConsumer() = runTest {
        val mic = Mic()
        val session = CaptureSession(mic, MutableStateFlow(false)) {}
        session.start(backgroundScope)
        val failure = IllegalStateException("permission denied")
        mic.input.close(failure)
        runCurrent()
        // Coroutines may hand over a copy with the consumer's stack trace, so compare what it says.
        val seen = runCatching { session.frames().first() }.exceptionOrNull()
        assertEquals(failure::class to failure.message, seen?.let { it::class to it.message })
        session.stop()
    }

    @Test
    fun platformHandoverAwaitsMicrophoneRelease() = runTest {
        val mic = Mic()
        val session = CaptureSession(mic, MutableStateFlow(false)) {}
        session.start(backgroundScope)
        mic.input.send(1)
        runCurrent()
        assertEquals(true, mic.active)
        session.releaseMicrophone()
        assertEquals(false, mic.active)
    }

    @Test
    fun quickMuteInvalidatesQueuedSpeech() = runTest {
        val mic = Mic()
        val muted = MutableStateFlow(false)
        val epoch = MutableStateFlow(0L)
        val session = CaptureSession(mic, muted, generation = epoch) {}
        session.start(backgroundScope)
        mic.input.send(1)
        runCurrent()
        epoch.value++
        muted.value = true
        muted.value = false
        mic.input.send(2)
        assertEquals(1024L, session.frames().first().start.value)
        session.stop()
    }

    @Test
    fun theMicrophoneSwitchClosesTheCaptureAndSaysSo() = runTest {
        val mic = Mic()
        val muted = MutableStateFlow(false)
        val session = CaptureSession(mic, muted) {}
        session.start(backgroundScope)
        mic.input.send(1)
        runCurrent()
        assertEquals(1, mic.opens, "the capture is open while the microphone is on")
        muted.value = true
        runCurrent()
        assertEquals(false, mic.active, "the microphone switch releases the microphone")
        // What the listener does when it stops being collected: nothing is left to release, and nothing fails twice.
        session.stop()
        assertEquals(1, mic.opens, "no second opening and no second stop")
    }

    @Test
    fun switchingBackOnReopensTheCaptureOnce() = runTest {
        val mic = Mic()
        val muted = MutableStateFlow(false)
        val session = CaptureSession(mic, muted) {}
        session.start(backgroundScope)
        muted.value = true
        runCurrent()
        muted.value = false
        runCurrent()
        assertEquals(1, mic.opens, "nothing is read while off, so switching on is the first opening")
        assertEquals(true, mic.active, "the capture is open again")
        session.stop()
    }
}

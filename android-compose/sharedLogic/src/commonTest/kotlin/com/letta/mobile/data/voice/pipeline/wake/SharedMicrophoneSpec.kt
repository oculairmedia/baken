package com.letta.mobile.data.voice.pipeline.wake

import com.letta.mobile.data.voice.pipeline.SeenEvents
import com.letta.mobile.data.voice.audio.AudioFrame
import com.letta.mobile.data.voice.audio.AudioFrameFormat
import com.letta.mobile.data.voice.audio.AudioFrameSource
import com.letta.mobile.data.voice.audio.SamplePosition
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.int
import io.kotest.property.checkAll
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.seconds

/** A microphone the test feeds frame by frame; it records how often the device was opened and released. */
private class TestMicrophone(override val format: AudioFrameFormat = FORMAT) : AudioFrameSource {
    // overflow: test-only; consumed by the one capture.
    private val feed = Channel<AudioFrame>(Channel.UNLIMITED)
    var opens = 0
        private set
    var open = false
        private set

    /** The device is open while a capture collects it; reopening over an open device is a failure. */
    var overlapped = false
        private set

    override fun frames(): Flow<AudioFrame> = flow {
        if (open) overlapped = true
        opens++
        open = true
        try {
            for (frame in feed) emit(frame)
        } finally {
            open = false
        }
    }

    /** One frame whose samples are all [value], starting at sample [start]. */
    fun push(start: Long, value: Short) {
        feed.trySend(AudioFrame(ShortArray(format.samplesPerFrame) { value }, SamplePosition(start)))
    }

    companion object {
        val FORMAT = AudioFrameFormat(sampleRateHz = 16_000, channels = 1, frameSamples = 160)
    }
}

private suspend fun waitFor(what: () -> Boolean) = withTimeout(5_000) { while (!what()) delay(2) }

/**
 * The shared microphone is what keeps the words said right after the wake phrase: the device stays open
 * while the listener lets go and the ear starts, and the ear is handed the audio from the hit's position on.
 */
class SharedMicrophoneSpec : FunSpec({
    val frame = TestMicrophone.FORMAT.frameSamples

    test("the listener and the ear read the same capture, and the device is opened once") {
        val mic = TestMicrophone()
        val scope = CoroutineScope(Dispatchers.Default)
        val shared = SharedMicrophone(mic, scope)
        val heard = SeenEvents<Short>()
        val listening = scope.launch { shared.listenerSource.frames().collect { heard.add(it.samples[0]) } }
        waitFor { mic.open }
        mic.push(0, 1)
        mic.push(frame.toLong(), 2)
        waitFor { heard.snapshot().size == 2 }
        mic.opens shouldBe 1
        listening.cancel()
        scope.coroutineContext[Job]?.cancel()
    }

    test("the ear's frames start at the hit, in order, rebased to zero") {
        val mic = TestMicrophone()
        val scope = CoroutineScope(Dispatchers.Default)
        val shared = SharedMicrophone(mic, scope)
        val listener = scope.launch { shared.listenerSource.frames().collect { } }
        waitFor { mic.open }
        (0 until 5).forEach { mic.push(it.toLong() * frame, (it + 1).toShort()) }
        delay(50)
        shared.hold()
        listener.cancel()
        val collected = SeenEvents<AudioFrame>()
        val ear = scope.launch { shared.earSource { SamplePosition(3L * frame) }.frames().take(3).collect { collected.add(it) } }
        mic.push(5L * frame, 6)
        withTimeout(5_000) { ear.join() }
        collected.snapshot().map { it.samples[0].toInt() } shouldContainExactly listOf(4, 5, 6)
        collected.snapshot().map { it.start.value } shouldContainExactly listOf(0L, frame.toLong(), 2L * frame)
        scope.coroutineContext[Job]?.cancel()
    }

    test("a hit in the middle of a frame trims that frame, so not a sample before it is heard") {
        val mic = TestMicrophone()
        val scope = CoroutineScope(Dispatchers.Default)
        val shared = SharedMicrophone(mic, scope)
        val listener = scope.launch { shared.listenerSource.frames().collect { } }
        waitFor { mic.open }
        mic.push(0, 1)
        mic.push(frame.toLong(), 2)
        delay(50)
        shared.hold()
        listener.cancel()
        val first = scope.launch {
            val frames = shared.earSource { SamplePosition(frame.toLong() + 40) }.frames().first()
            frames.samples.size shouldBe frame - 40
            frames.samples.all { it == 2.toShort() } shouldBe true
        }
        withTimeout(5_000) { first.join() }
        scope.coroutineContext[Job]?.cancel()
    }

    test("an ear with no hit starts at the live edge") {
        val mic = TestMicrophone()
        val scope = CoroutineScope(Dispatchers.Default)
        val shared = SharedMicrophone(mic, scope)
        val listener = scope.launch { shared.listenerSource.frames().collect { } }
        waitFor { mic.open }
        mic.push(0, 1)
        delay(50)
        shared.hold()
        listener.cancel()
        val first = scope.launch { shared.earSource { null }.frames().first().samples[0] shouldBe 2.toShort() }
        delay(50)
        mic.push(frame.toLong(), 2)
        withTimeout(5_000) { first.join() }
        scope.coroutineContext[Job]?.cancel()
    }

    test("the device stays open across the handoff and closes when nobody needs it, never overlapping") {
        val mic = TestMicrophone()
        val scope = CoroutineScope(Dispatchers.Default)
        val shared = SharedMicrophone(mic, scope)
        val listener = scope.launch { shared.listenerSource.frames().collect { } }
        waitFor { mic.open }
        shared.hold()
        listener.cancel()
        delay(50)
        mic.open shouldBe true
        mic.opens shouldBe 1
        shared.unhold()
        waitFor { !mic.open }
        val again = scope.launch { shared.listenerSource.frames().collect { } }
        waitFor { mic.open }
        mic.opens shouldBe 2
        mic.overlapped shouldBe false
        again.cancel()
        scope.coroutineContext[Job]?.cancel()
    }

    test("the retained audio is bounded, whatever is captured") {
        checkAll(PropTestConfig(iterations = RUNS), Arb.int(1..FRAMES)) { count ->
            val mic = TestMicrophone()
            val scope = CoroutineScope(Dispatchers.Default)
            val shared = SharedMicrophone(mic, scope, retain = 1.seconds)
            val listener = scope.launch { shared.listenerSource.frames().collect { } }
            waitFor { mic.open }
            (0 until count).forEach { mic.push(it.toLong() * frame, 1) }
            delay(20)
            shared.hold()
            listener.cancel()
            val replayed = SeenEvents<AudioFrame>()
            val ear = scope.launch { shared.earSource { SamplePosition(0) }.frames().collect { replayed.add(it) } }
            delay(20)
            val seconds = replayed.snapshot().sumOf { it.samples.size }.toDouble() / TestMicrophone.FORMAT.sampleRateHz
            (seconds <= 1.0 + frame.toDouble() / TestMicrophone.FORMAT.sampleRateHz) shouldBe true
            ear.cancel()
            scope.coroutineContext[Job]?.cancel()
        }
    }
})

private const val RUNS = 20
private const val FRAMES = 200

package com.letta.mobile.data.voice.speaker

import com.letta.mobile.data.voice.audio.AudioFrame
import com.letta.mobile.data.voice.audio.AudioFrameFormat
import com.letta.mobile.data.voice.audio.AudioFrameSource
import com.letta.mobile.data.voice.audio.SamplePosition
import com.letta.mobile.data.voice.endpoint.SpeechTranscript
import com.letta.mobile.data.voice.engine.VoiceEarEvent
import com.letta.mobile.data.voice.session.VoiceTuning
import com.letta.mobile.data.voice.session.turnPolicy
import com.letta.mobile.data.voice.vad.ear.SpeechTranscriber
import com.letta.mobile.data.voice.vad.ear.VadEarConfig
import com.letta.mobile.data.voice.vad.ear.VadVoiceEar
import com.letta.mobile.data.voice.VoiceText
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlin.system.measureNanoTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The barge-in gate on real speech: LibriSpeech voices (see `voice/speaker/README.md`) through the real
 * voice-activity ear (built-in energy detector, the echo-cancelled policy) and the pinned CAM++ model on ONNX
 * Runtime, over an app reply that is playing. Enrolled from four 3 s utterances of one voice.
 */
class SpeakerBargeInRealAudioTest {
    private val verifier = RealSpeakerAudio.verifier
    private val template: SpeakerTemplate by lazy { enroll() }
    private val threshold = SpeakerGate.DEFAULT_THRESHOLD

    private fun enroll(): SpeakerTemplate = runBlocking {
        val enrollment = SpeakerEnrollment(verifier)
        (1..4).forEach { assertTrue(enrollment.add(RealSpeakerAudio.clip("enroll_a_$it")) is EnrollmentStep.Accepted, "enroll_a_$it") }
        checkNotNull(enrollment.finish())
    }

    /** Whether speech [clip] over a playing reply interrupts it (the ear reports SpeechStarted). */
    private fun bargesIn(clip: ShortArray, gated: Boolean = true, at: Float = threshold): Boolean = runBlocking {
        val gate = if (gated) SpeakerGate({ verifier }, template, at) else null
        val config = VadEarConfig(policy = VoiceTuning().turnPolicy(echoCancelled = true), bargeInGate = gate)
        val ear = VadVoiceEar(ClipSource(clip), NoTranscriber, config)
        ear.setOutputActive(true)
        val events = ear.listen().takeWhile { it !is VoiceEarEvent.Failed }.toList()
        VoiceEarEvent.SpeechStarted in events
    }

    private fun rate(clips: List<String>, echo: Boolean = false, at: Float = threshold): Double {
        val reply = RealSpeakerAudio.clip("reply_1")
        val hits = clips.count { name ->
            val speech = RealSpeakerAudio.clip(name)
            bargesIn(if (echo) RealSpeakerAudio.withEcho(speech, reply, ECHO_DB) else speech, at = at)
        }
        return hits.toDouble() / clips.size
    }

    @Test
    fun theEnrolledVoiceBargesIn() {
        val accepted = rate(RealSpeakerAudio.enrolled)
        println("speaker gate: enrolled voice barge-in rate ${pct(accepted)} (false reject ${pct(1 - accepted)})")
        assertEquals(1.0, accepted, "the enrolled person interrupts the reply")
    }

    @Test
    fun anotherVoiceDoesNotBargeIn() {
        val other = rate(RealSpeakerAudio.otherVoice)
        println("speaker gate: false accept, other voice ${pct(other)}")
        assertEquals(0.0, other, "another person's voice does not interrupt")
    }

    @Test
    fun theThresholdIsTheKnobForAVoiceMuchLikeThePersons() {
        // 8230 is the test-clean voice closest to the enrolled one (its own enrollment scores 0.42 against it): at the
        // default threshold it gets through often. A stricter tuning refuses it and still lets the person through.
        val atDefault = rate(RealSpeakerAudio.closestOther)
        val strict = rate(RealSpeakerAudio.closestOther, at = STRICT)
        val personStrict = rate(RealSpeakerAudio.enrolled, at = STRICT)
        println(
            "speaker gate: closest other voice false accept ${pct(atDefault)} at $threshold, ${pct(strict)} at $STRICT " +
                "(enrolled voice barge-in ${pct(personStrict)} at $STRICT)",
        )
        assertEquals(0.0, strict)
        assertEquals(1.0, personStrict)
    }

    @Test
    fun tvLikeSpeechAndNoiseDoNotBargeIn() {
        val tv = rate(RealSpeakerAudio.tv)
        val noise = rate(RealSpeakerAudio.noise)
        println("speaker gate: false accept, TV-like speech ${pct(tv)}, noise ${pct(noise)}")
        assertEquals(0.0, tv)
        assertEquals(0.0, noise)
    }

    @Test
    fun theEnrolledVoiceOverResidualEchoStillBargesIn() {
        val accepted = rate(RealSpeakerAudio.enrolled, echo = true)
        println("speaker gate: enrolled voice over the reply's echo at $ECHO_DB dB, barge-in rate ${pct(accepted)}")
        assertEquals(1.0, accepted, "echo the canceller left behind does not lock the person out")
    }

    @Test
    fun withoutEnrollmentTheTvStillInterruptsAsBefore() {
        // The control: #2878's behaviour. The same TV-like clips do interrupt without a gate.
        val ungated = RealSpeakerAudio.tv.count { bargesIn(RealSpeakerAudio.clip(it), gated = false) }
        assertTrue(ungated > 0, "the fixtures do trigger voice-activity barge-in, so the gate is what stops them")
    }

    @Test
    fun oneSecondWindowIsJudgedQuickly() = runBlocking {
        val window = RealSpeakerAudio.clip("a_1").copyOf(SpeakerFeatures.SAMPLE_RATE_HZ)
        repeat(3) { verifier.embed(window.copyOf()) }
        val times = List(20) { measureNanoTime { verifier.embed(window.copyOf()) } / 1_000_000.0 }.sorted()
        println("speaker gate: JVM inference per 1 s window p50 ${"%.1f".format(times[10])} ms, p95 ${"%.1f".format(times[18])} ms")
        assertTrue(times[10] < 250.0, "a barge-in is judged without a noticeable wait")
    }

    private fun pct(rate: Double) = "%.0f%%".format(rate * 100)

    private companion object {
        /** The reply leaking past echo cancellation, relative to the person's speech. */
        const val ECHO_DB = -15.0

        /** A stricter speaker threshold a person in a household of similar voices might choose. */
        const val STRICT = 0.40f
    }
}

/** Plays [clip] in 32 ms frames after 320 ms of room silence, then a second of silence, then ends. */
private class ClipSource(private val clip: ShortArray) : AudioFrameSource {
    override val format: AudioFrameFormat = AudioFrameFormat()

    override fun frames(): Flow<AudioFrame> = flow {
        val audio = ShortArray(SILENCE) + clip + ShortArray(TAIL)
        var position = 0
        while (position < audio.size) {
            val end = minOf(position + FRAME, audio.size)
            emit(AudioFrame(audio.copyOfRange(position, end), SamplePosition(position.toLong())))
            position = end
        }
    }

    private companion object {
        const val FRAME = 512
        const val SILENCE = 5_120
        const val TAIL = 16_000
    }
}

private object NoTranscriber : SpeechTranscriber {
    override suspend fun transcribe(
        audio: com.letta.mobile.data.voice.audio.AudioClip,
        purpose: com.letta.mobile.data.voice.endpoint.TranscriptionPurpose,
    ): SpeechTranscript = SpeechTranscript(VoiceText("heard"))
}
